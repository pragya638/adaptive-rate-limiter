package com.example.ratelimiter.api;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import org.springframework.stereotype.Component;

@Component
public class PinnedHttpClient {

    private static final Set<String> EXCLUDED_HEADERS = Set.of(
            "accept-encoding",
            "connection",
            "content-length",
            "expect",
            "host",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade");
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_LINE_BYTES = 8 * 1024;
    private static final byte[] HEADER_TERMINATOR = {'\r', '\n', '\r', '\n'};

    public PinnedResponse send(
            SsrfGuard.ResolvedTarget target,
            TargetMethod method,
            Map<String, String> headers,
            byte[] body,
            Duration connectTimeout,
            Duration requestTimeout,
            int maxResponseBytes) throws IOException {
        IOException lastFailure = null;
        for (InetAddress address : target.addresses()) {
            Socket rawSocket = new Socket();
            boolean connected = false;
            try {
                rawSocket.connect(
                        new InetSocketAddress(address, port(target)),
                        timeoutMillis(connectTimeout));
                connected = true;
                return sendOnce(
                        rawSocket, target, method, headers, body,
                        requestTimeout, maxResponseBytes);
            } catch (IOException ex) {
                if (connected) {
                    throw ex;
                }
                lastFailure = ex;
            } finally {
                try {
                    rawSocket.close();
                } catch (IOException ignored) {
                }
            }
        }
        throw lastFailure != null
                ? lastFailure
                : new IOException("Target host has no resolved addresses.");
    }

    private PinnedResponse sendOnce(
            Socket rawSocket,
            SsrfGuard.ResolvedTarget target,
            TargetMethod method,
            Map<String, String> headers,
            byte[] body,
            Duration requestTimeout,
            int maxResponseBytes) throws IOException {
        rawSocket.setSoTimeout(timeoutMillis(requestTimeout));
        String host = literalHost(target);
        int port = port(target);
        Socket socket = rawSocket;
        if ("https".equalsIgnoreCase(target.uri().getScheme())) {
            SSLSocket sslSocket = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                    .createSocket(rawSocket, host, port, true);
            SSLParameters parameters = sslSocket.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            sslSocket.setSSLParameters(parameters);
            sslSocket.startHandshake();
            socket = sslSocket;
        }

        long start = System.nanoTime();
        try (Socket activeSocket = socket) {
            writeRequest(activeSocket.getOutputStream(), target, method, headers, body);
            return readResponse(
                    activeSocket.getInputStream(),
                    maxResponseBytes,
                    (System.nanoTime() - start) / 1_000_000L);
        }
    }

    private static void writeRequest(
            OutputStream output,
            SsrfGuard.ResolvedTarget target,
            TargetMethod method,
            Map<String, String> headers,
            byte[] body) throws IOException {
        StringBuilder request = new StringBuilder();
        String path = target.uri().getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        if (target.uri().getRawQuery() != null) {
            path += "?" + target.uri().getRawQuery();
        }
        request.append(method.name()).append(' ').append(path).append(" HTTP/1.1\r\n");
        request.append("Host: ").append(hostHeader(target)).append("\r\n");
        request.append("Connection: close\r\n");
        if (headers != null) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                String name = header.getKey();
                String value = header.getValue();
                if (name == null || name.isBlank() || value == null) {
                    continue;
                }
                if (EXCLUDED_HEADERS.contains(name.toLowerCase(Locale.ROOT))
                        || containsControlCharacters(name)
                        || containsControlCharacters(value)) {
                    continue;
                }
                request.append(name).append(": ").append(value).append("\r\n");
            }
        }
        byte[] payload = body == null ? new byte[0] : body;
        if (payload.length > 0) {
            request.append("Content-Length: ").append(payload.length).append("\r\n");
        }
        request.append("\r\n");
        output.write(request.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (payload.length > 0) {
            output.write(payload);
        }
        output.flush();
    }

    private static PinnedResponse readResponse(
            InputStream input,
            int maxResponseBytes,
            long elapsedMs) throws IOException {
        byte[] headerBytes = readHeaderBytes(input);
        String headerText = new String(headerBytes, StandardCharsets.ISO_8859_1);
        String[] lines = headerText.split("\r\n", -1);
        if (lines.length == 0) {
            throw new IOException("Upstream response had no status line.");
        }
        String[] statusParts = lines[0].split(" ", 3);
        if (statusParts.length < 2) {
            throw new IOException("Upstream response had an invalid status line.");
        }
        int status;
        try {
            status = Integer.parseInt(statusParts[1]);
        } catch (NumberFormatException ex) {
            throw new IOException("Upstream response had an invalid status code.", ex);
        }

        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                continue;
            }
            int separator = line.indexOf(':');
            if (separator <= 0) {
                continue;
            }
            String name = line.substring(0, separator).trim();
            String value = line.substring(separator + 1).trim();
            headers.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
        }

        BodyResult result = readBody(input, headers, Math.max(1024, maxResponseBytes));
        return new PinnedResponse(
                status,
                Map.copyOf(headers),
                result.body(),
                result.truncated(),
                elapsedMs);
    }

    private static byte[] readHeaderBytes(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int matched = 0;
        while (true) {
            int value = input.read();
            if (value == -1) {
                throw new EOFException("Upstream closed the connection before response headers.");
            }
            output.write(value);
            if (output.size() > MAX_HEADER_BYTES) {
                throw new IOException("Upstream response headers exceeded the allowed size.");
            }
            if (value == HEADER_TERMINATOR[matched]) {
                matched++;
                if (matched == HEADER_TERMINATOR.length) {
                    return output.toByteArray();
                }
            } else {
                matched = value == '\r' ? 1 : 0;
            }
        }
    }

    private static BodyResult readBody(
            InputStream input,
            Map<String, List<String>> headers,
            int maxResponseBytes) throws IOException {
        String transferEncoding = firstHeader(headers, "transfer-encoding");
        if (transferEncoding != null
                && transferEncoding.toLowerCase(Locale.ROOT).contains("chunked")) {
            return readChunkedBody(input, maxResponseBytes);
        }
        String contentLength = firstHeader(headers, "content-length");
        if (contentLength != null) {
            try {
                long length = Long.parseLong(contentLength.trim());
                int toRead = (int) Math.min(Math.max(length, 0), maxResponseBytes);
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                readExactly(input, output, toRead);
                return new BodyResult(output.toByteArray(), length > maxResponseBytes);
            } catch (NumberFormatException ex) {
                throw new IOException("Upstream response had an invalid Content-Length.", ex);
            }
        }
        return readUntilClose(input, maxResponseBytes);
    }

    private static BodyResult readChunkedBody(InputStream input, int maxResponseBytes) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(input);
            int separator = sizeLine.indexOf(';');
            String sizeText = separator < 0 ? sizeLine : sizeLine.substring(0, separator);
            int size;
            try {
                size = Integer.parseInt(sizeText.trim(), 16);
            } catch (NumberFormatException ex) {
                throw new IOException("Upstream response had an invalid chunk size.", ex);
            }
            if (size == 0) {
                drainTrailers(input);
                return new BodyResult(output.toByteArray(), false);
            }
            int remaining = maxResponseBytes - output.size();
            int toRead = Math.min(size, Math.max(remaining, 0));
            readExactly(input, output, toRead);
            if (toRead < size) {
                return new BodyResult(output.toByteArray(), true);
            }
            readLine(input);
        }
    }

    private static BodyResult readUntilClose(InputStream input, int maxResponseBytes) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (true) {
            int read = input.read(buffer);
            if (read == -1) {
                return new BodyResult(output.toByteArray(), false);
            }
            int writable = Math.min(read, Math.max(maxResponseBytes - output.size(), 0));
            if (writable > 0) {
                output.write(buffer, 0, writable);
            }
            if (writable < read) {
                return new BodyResult(output.toByteArray(), true);
            }
        }
    }

    private static void readExactly(InputStream input, ByteArrayOutputStream output, int length) throws IOException {
        byte[] buffer = new byte[8192];
        int remaining = length;
        while (remaining > 0) {
            int read = input.read(buffer, 0, Math.min(buffer.length, remaining));
            if (read == -1) {
                throw new EOFException("Upstream closed the connection before the body completed.");
            }
            output.write(buffer, 0, read);
            remaining -= read;
        }
    }

    private static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int previous = -1;
        while (true) {
            int value = input.read();
            if (value == -1) {
                throw new EOFException("Upstream closed the connection before a line completed.");
            }
            if (output.size() > MAX_LINE_BYTES) {
                throw new IOException("Upstream response line exceeded the allowed size.");
            }
            if (previous == '\r' && value == '\n') {
                return new String(output.toByteArray(), 0, output.size() - 2, StandardCharsets.ISO_8859_1);
            }
            output.write(value);
            previous = value;
        }
    }

    private static void drainTrailers(InputStream input) throws IOException {
        for (int count = 0; count < 100; count++) {
            String line = readLine(input);
            if (line.isEmpty()) {
                return;
            }
        }
        throw new IOException("Upstream response had too many trailers.");
    }

    private static String firstHeader(Map<String, List<String>> headers, String name) {
        List<String> values = headers.get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static boolean containsControlCharacters(String value) {
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character == '\r' || character == '\n' || character == '\0') {
                return true;
            }
        }
        return false;
    }

    private static int port(SsrfGuard.ResolvedTarget target) {
        if (target.uri().getPort() != -1) {
            return target.uri().getPort();
        }
        return "https".equalsIgnoreCase(target.uri().getScheme()) ? 443 : 80;
    }

    private static String literalHost(SsrfGuard.ResolvedTarget target) {
        String host = target.uri().getHost();
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static String hostHeader(SsrfGuard.ResolvedTarget target) {
        String host = target.uri().getHost();
        int port = port(target);
        boolean defaultPort = port == 80 && "http".equalsIgnoreCase(target.uri().getScheme())
                || port == 443 && "https".equalsIgnoreCase(target.uri().getScheme());
        return defaultPort ? host : host + ":" + port;
    }

    private static int timeoutMillis(Duration duration) {
        long millis = duration.toMillis();
        if (millis <= 0) {
            return 1;
        }
        return (int) Math.min(millis, Integer.MAX_VALUE);
    }

    private record BodyResult(byte[] body, boolean truncated) {
    }

    public record PinnedResponse(
            int status,
            Map<String, List<String>> headers,
            byte[] body,
            boolean truncated,
            long latencyMs) {
    }
}
