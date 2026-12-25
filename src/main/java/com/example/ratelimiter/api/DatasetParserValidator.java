package com.example.ratelimiter.api;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

@Component
public class DatasetParserValidator {

    static final long MAX_FILE_BYTES = 1_000_000;
    static final int MAX_RECORDS = 200;
    static final int MAX_BODY_BYTES = 16 * 1024;
    static final int MAX_HEADER_COUNT = 20;
    static final int MAX_HEADER_VALUE_LENGTH = 1024;
    static final long MAX_OFFSET_MS = 300_000;

    private static final Set<String> ALLOWED_METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    private static final Set<String> SAFE_HEADERS = Set.of(
            "accept", "content-type", "accept-language", "user-agent", "x-request-id", "x-correlation-id");
    private static final Set<String> FORBIDDEN_HEADERS = Set.of(
            "authorization", "cookie", "x-api-key", "x-client-id", "host", "forwarded",
            "x-forwarded-for", "x-forwarded-host", "x-forwarded-proto", "x-real-ip");

    private final ObjectMapper objectMapper;

    public DatasetParserValidator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public DatasetValidationResult parseAndValidate(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw badRequest("A CSV or JSON dataset file is required.");
        }
        String name = file.getOriginalFilename() == null ? "dataset" : file.getOriginalFilename().trim();
        String lower = name.toLowerCase(Locale.ROOT);
        String type = lower.endsWith(".csv") ? "CSV" : lower.endsWith(".json") ? "JSON" : null;
        if (type == null) {
            throw badRequest("Only .csv or .json dataset files are supported.");
        }
        if (file.getSize() > MAX_FILE_BYTES) {
            throw badRequest("Dataset file exceeds maximum size of " + MAX_FILE_BYTES + " bytes.");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException ex) {
            throw badRequest("Dataset file could not be read.");
        }
        if (bytes.length > MAX_FILE_BYTES) {
            throw badRequest("Dataset file exceeds maximum size of " + MAX_FILE_BYTES + " bytes.");
        }
        List<DatasetValidationError> errors = new ArrayList<>();
        List<DatasetRecord> records = "CSV".equals(type) ? parseCsv(bytes, errors) : parseJson(bytes, errors);
        if (records.size() > MAX_RECORDS) {
            errors.add(new DatasetValidationError(0, "file", "Dataset exceeds maximum record count of " + MAX_RECORDS + "."));
        }
        if (!errors.isEmpty()) {
            return DatasetValidationResult.invalid(name, type, errors);
        }
        return DatasetValidationResult.valid(name, type, records);
    }

    private List<DatasetRecord> parseCsv(byte[] bytes, List<DatasetValidationError> errors) {
        List<String[]> rows = readCsvRows(bytes, errors);
        if (rows.isEmpty()) {
            if (errors.isEmpty()) errors.add(new DatasetValidationError(0, "file", "CSV file must include a header row and at least one record."));
            return List.of();
        }
        String[] header = rows.get(0);
        Map<String, Integer> idx = new LinkedHashMap<>();
        for (int i = 0; i < header.length; i++) {
            String col = header[i] == null ? "" : header[i].trim().toLowerCase(Locale.ROOT);
            if (!col.isEmpty()) idx.put(col, i);
        }
        for (String required : List.of("method", "path")) {
            if (!idx.containsKey(required)) errors.add(new DatasetValidationError(1, required, "CSV header must include '" + required + "'."));
        }
        if (!errors.isEmpty()) return List.of();
        List<DatasetRecord> records = new ArrayList<>();
        for (int r = 1; r < rows.size(); r++) {
            String[] row = rows.get(r);
            if (isBlankRow(row)) continue;
            int recordNumber = r; // header is row 1 in file terms for user
            String method = get(row, idx, "method");
            String path = get(row, idx, "path");
            String queryRaw = get(row, idx, "queryparams");
            String headersRaw = get(row, idx, "headers");
            String body = get(row, idx, "body");
            String offsetRaw = get(row, idx, "offsetms");
            records.add(validateRecord(recordNumber, method, path, queryRaw, headersRaw, body, offsetRaw, errors));
        }
        if (records.isEmpty() && errors.isEmpty()) errors.add(new DatasetValidationError(0, "file", "CSV dataset must contain at least one record."));
        return records.stream().filter(r -> r != null).toList();
    }

    private List<String[]> readCsvRows(byte[] bytes, List<DatasetValidationError> errors) {
        List<String[]> rows = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new java.io.ByteArrayInputStream(bytes), StandardCharsets.UTF_8))) {
            String line;
            List<String> current = new ArrayList<>();
            StringBuilder field = new StringBuilder();
            boolean inQuotes = false;
            boolean sawAny = false;
            int lineNo = 0;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                sawAny = true;
                if (lineNo > MAX_RECORDS + 5 && rows.size() > MAX_RECORDS + 1) {
                    errors.add(new DatasetValidationError(0, "file", "Dataset exceeds maximum record count of " + MAX_RECORDS + "."));
                    return rows;
                }
                for (int i = 0; i < line.length(); i++) {
                    char c = line.charAt(i);
                    if (inQuotes) {
                        if (c == '"') {
                            if (i + 1 < line.length() && line.charAt(i + 1) == '"') { field.append('"'); i++; }
                            else inQuotes = false;
                        } else {
                            field.append(c);
                        }
                    } else {
                        if (c == '"' && field.length() == 0) inQuotes = true;
                        else if (c == ',') { current.add(field.toString()); field.setLength(0); }
                        else field.append(c);
                    }
                }
                if (inQuotes) {
                    field.append('\n');
                    continue;
                }
                current.add(field.toString());
                rows.add(current.toArray(new String[0]));
                current = new ArrayList<>();
                field.setLength(0);
            }
            if (!sawAny) return List.of();
            if (inQuotes) {
                errors.add(new DatasetValidationError(0, "file", "CSV file has an unterminated quoted field."));
                return List.of();
            }
            if (!current.isEmpty() || field.length() > 0) {
                current.add(field.toString());
                rows.add(current.toArray(new String[0]));
            }
            return rows;
        } catch (IOException ex) {
            errors.add(new DatasetValidationError(0, "file", "CSV file could not be parsed."));
            return List.of();
        }
    }

    private List<DatasetRecord> parseJson(byte[] bytes, List<DatasetValidationError> errors) {
        JsonNode root;
        try {
            root = objectMapper.readTree(bytes);
        } catch (IOException ex) {
            errors.add(new DatasetValidationError(0, "file", "JSON dataset is malformed: " + sanitizeParseError(ex)));
            return List.of();
        }
        JsonNode arr = root;
        if (root.isObject() && root.has("records")) arr = root.get("records");
        if (arr == null || !arr.isArray()) {
            errors.add(new DatasetValidationError(0, "file", "JSON dataset must be an array of records or an object with a 'records' array."));
            return List.of();
        }
        if (arr.size() == 0) {
            errors.add(new DatasetValidationError(0, "file", "JSON dataset must contain at least one record."));
            return List.of();
        }
        List<DatasetRecord> records = new ArrayList<>();
        for (int i = 0; i < arr.size(); i++) {
            int recordNumber = i + 1;
            JsonNode node = arr.get(i);
            if (!node.isObject()) {
                errors.add(new DatasetValidationError(recordNumber, "record", "Record must be a JSON object."));
                continue;
            }
            String method = text(node, "method");
            String path = text(node, "path");
            String body = node.hasNonNull("body") ? (node.get("body").isTextual() ? node.get("body").asText() : node.get("body").toString()) : null;
            String offsetRaw = node.has("offsetMs") && !node.get("offsetMs").isNull() ? node.get("offsetMs").asText() : null;
            String queryRaw = node.has("queryParams") ? node.get("queryParams").toString() : null;
            String headersRaw = node.has("headers") ? node.get("headers").toString() : null;
            DatasetRecord rec = validateRecord(recordNumber, method, path, queryRaw, headersRaw, body, offsetRaw, errors);
            if (rec != null) records.add(rec);
        }
        return records;
    }

    private DatasetRecord validateRecord(int recordNumber, String methodRaw, String pathRaw, String queryRaw, String headersRaw,
            String body, String offsetRaw, List<DatasetValidationError> errors) {
        boolean ok = true;
        String method = methodRaw == null ? "" : methodRaw.trim().toUpperCase(Locale.ROOT);
        if (method.isEmpty()) { errors.add(new DatasetValidationError(recordNumber, "method", "method is required.")); ok = false; }
        else if (!ALLOWED_METHODS.contains(method)) { errors.add(new DatasetValidationError(recordNumber, "method", "Unsupported HTTP method '" + methodRaw + "'.")); ok = false; }

        String path = normalizePath(pathRaw, recordNumber, errors);
        if (path == null) ok = false;

        Map<String, String> queryParams = parseStringMap(queryRaw, "queryParams", recordNumber, errors);
        if (queryRaw != null && !queryRaw.isBlank() && queryParams == null) ok = false;
        if (queryParams == null) queryParams = Map.of();

        Map<String, String> headers = parseHeaders(headersRaw, recordNumber, errors);
        if (headersRaw != null && !headersRaw.isBlank() && headers == null) ok = false;
        if (headers == null) headers = Map.of();

        String normalizedBody = body;
        if (normalizedBody != null && normalizedBody.isBlank()) normalizedBody = null;
        if (normalizedBody != null) {
            byte[] bodyBytes = normalizedBody.getBytes(StandardCharsets.UTF_8);
            if (bodyBytes.length > MAX_BODY_BYTES) {
                errors.add(new DatasetValidationError(recordNumber, "body", "body exceeds maximum size of " + MAX_BODY_BYTES + " bytes."));
                ok = false;
            }
        }
        Long offsetMs = null;
        if (offsetRaw != null && !offsetRaw.isBlank()) {
            try {
                offsetMs = Long.parseLong(offsetRaw.trim());
                if (offsetMs < 0 || offsetMs > MAX_OFFSET_MS) {
                    errors.add(new DatasetValidationError(recordNumber, "offsetMs", "offsetMs must be between 0 and " + MAX_OFFSET_MS + "."));
                    ok = false;
                }
            } catch (NumberFormatException ex) {
                errors.add(new DatasetValidationError(recordNumber, "offsetMs", "offsetMs must be a whole number of milliseconds."));
                ok = false;
            }
        }

        if (!ok) return null;
        return new DatasetRecord(recordNumber, method, path, queryParams, headers, normalizedBody, offsetMs);
    }

    private String normalizePath(String raw, int recordNumber, List<DatasetValidationError> errors) {
        if (raw == null || raw.isBlank()) {
            errors.add(new DatasetValidationError(recordNumber, "path", "path is required."));
            return null;
        }
        String p = raw.trim();
        if (p.contains("://") || p.startsWith("//")) {
            errors.add(new DatasetValidationError(recordNumber, "path", "path must be a relative path, not a full URL."));
            return null;
        }
        if (!p.startsWith("/")) p = "/" + p;
        if (p.contains("?") || p.contains("#")) {
            errors.add(new DatasetValidationError(recordNumber, "path", "path must not include a query string or fragment; use queryParams."));
            return null;
        }
        if (p.contains("..") || p.contains("\\") || p.contains("\0") || p.contains("\n") || p.contains("\r")) {
            errors.add(new DatasetValidationError(recordNumber, "path", "path contains invalid characters or traversal segments."));
            return null;
        }
        return p;
    }

    private Map<String, String> parseStringMap(String raw, String field, int recordNumber, List<DatasetValidationError> errors) {
        if (raw == null || raw.isBlank()) return Map.of();
        String v = raw.trim();
        if (v.startsWith("{")) {
            try {
                JsonNode node = objectMapper.readTree(v);
                if (!node.isObject()) {
                    errors.add(new DatasetValidationError(recordNumber, field, field + " must be a JSON object of string values."));
                    return null;
                }
                Map<String, String> out = new LinkedHashMap<>();
                node.fields().forEachRemaining(e -> {
                    if (e.getKey() == null || e.getKey().isBlank() || !e.getValue().isTextual()) {
                        errors.add(new DatasetValidationError(recordNumber, field, field + " keys must be non-empty and values must be strings."));
                    } else {
                        out.put(e.getKey().trim(), e.getValue().asText());
                    }
                });
                return out;
            } catch (IOException ex) {
                errors.add(new DatasetValidationError(recordNumber, field, field + " is not valid JSON."));
                return null;
            }
        }
        // simple k=v&k2=v2 form
        Map<String, String> out = new LinkedHashMap<>();
        for (String part : v.split("&")) {
            if (part.isBlank()) continue;
            int eq = part.indexOf('=');
            String k = eq >= 0 ? part.substring(0, eq).trim() : part.trim();
            String val = eq >= 0 ? part.substring(eq + 1) : "";
            if (k.isEmpty()) { errors.add(new DatasetValidationError(recordNumber, field, field + " contains an empty key.")); return null; }
            out.put(k, val);
        }
        return out;
    }

    private Map<String, String> parseHeaders(String raw, int recordNumber, List<DatasetValidationError> errors) {
        Map<String, String> parsed = parseStringMap(raw, "headers", recordNumber, errors);
        if (parsed == null) return null;
        if (parsed.size() > MAX_HEADER_COUNT) {
            errors.add(new DatasetValidationError(recordNumber, "headers", "headers exceeds maximum count of " + MAX_HEADER_COUNT + "."));
            return null;
        }
        Map<String, String> safe = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : parsed.entrySet()) {
            String name = e.getKey() == null ? "" : e.getKey().trim();
            String lower = name.toLowerCase(Locale.ROOT);
            if (name.isEmpty()) { errors.add(new DatasetValidationError(recordNumber, "headers", "header name must not be empty.")); return null; }
            if (FORBIDDEN_HEADERS.contains(lower) || lower.startsWith("x-forwarded-")) {
                errors.add(new DatasetValidationError(recordNumber, "headers", "Header '" + name + "' is not allowed in dataset replay."));
                return null;
            }
            if (!SAFE_HEADERS.contains(lower)) {
                errors.add(new DatasetValidationError(recordNumber, "headers", "Header '" + name + "' is not in the allowed dataset header list."));
                return null;
            }
            if (e.getValue() == null || e.getValue().length() > MAX_HEADER_VALUE_LENGTH || containsControlChars(e.getValue())) {
                errors.add(new DatasetValidationError(recordNumber, "headers", "Header '" + name + "' has an invalid value."));
                return null;
            }
            safe.put(name, e.getValue());
        }
        return safe;
    }

    private static boolean containsControlChars(String v) {
        for (int i = 0; i < v.length(); i++) { char c = v.charAt(i); if (c == '\r' || c == '\n' || c == '\0') return true; }
        return false;
    }

    private static boolean isBlankRow(String[] row) {
        for (String s : row) { if (s != null && !s.trim().isEmpty()) return false; }
        return true;
    }

    private static String get(String[] row, Map<String, Integer> idx, String key) {
        Integer i = idx.get(key);
        if (i == null || i >= row.length) return null;
        return row[i];
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) return null;
        return v.isTextual() ? v.asText() : v.toString();
    }

    private static String sanitizeParseError(IOException ex) {
        String msg = ex.getMessage();
        if (msg == null) return "invalid content";
        msg = msg.replaceAll("[\\r\\n]+", " ");
        return msg.length() > 120 ? msg.substring(0, 120) : msg;
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
