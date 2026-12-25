package com.example.ratelimiter.api;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

@Service
public class ApiTargetService {

    private static final int MAX_NAME_LENGTH = 200;
    private static final int MAX_URL_LENGTH = 2048;
    private static final TypeReference<LinkedHashMap<String, String>> STRING_MAP = new TypeReference<>() {
    };

    private final ApiTargetRepository repository;
    private final TrafficRunRepository trafficRunRepository;
    private final TrafficRunSampleRepository trafficRunSampleRepository;
    private final SecretCipher cipher;
    private final SsrfGuard ssrfGuard;
    private final OutboundHttpClient httpClient;
    private final TargetRateLimiter targetRateLimiter;
    private final ObjectMapper objectMapper;

    public ApiTargetService(
            ApiTargetRepository repository,
            TrafficRunRepository trafficRunRepository,
            TrafficRunSampleRepository trafficRunSampleRepository,
            SecretCipher cipher,
            SsrfGuard ssrfGuard,
            OutboundHttpClient httpClient,
            TargetRateLimiter targetRateLimiter,
            ObjectMapper objectMapper) {
        this.repository = repository;
        this.trafficRunRepository = trafficRunRepository;
        this.trafficRunSampleRepository = trafficRunSampleRepository;
        this.cipher = cipher;
        this.ssrfGuard = ssrfGuard;
        this.httpClient = httpClient;
        this.targetRateLimiter = targetRateLimiter;
        this.objectMapper = objectMapper;
    }

    @Transactional(readOnly = true)
    public List<ApiTargetDto> list() {
        return repository.findAllByOrderByCreatedAtDesc().stream().map(this::toDto).toList();
    }

    @Transactional(readOnly = true)
    public ApiTargetDto get(Long id) {
        return toDto(requireTarget(id));
    }

    @Transactional
    public ApiTargetDto create(ApiTargetRequest request) {
        ApiTarget target = new ApiTarget();
        apply(target, request, Map.of());
        Instant now = Instant.now();
        target.setCreatedAt(now);
        target.setUpdatedAt(now);
        return toDto(repository.save(target));
    }

    @Transactional
    public ApiTargetDto update(Long id, ApiTargetRequest request) {
        ApiTarget target = requireTarget(id);
        apply(target, request, decryptHeaders(target));
        target.setUpdatedAt(Instant.now());
        return toDto(repository.save(target));
    }

    @Transactional
    public void delete(Long id) {
        if (!repository.existsById(id)) {
            throw notFound(id);
        }
        for (TrafficRunEntity run : trafficRunRepository.findByTargetIdOrderByStartedAtDesc(id)) {
            trafficRunSampleRepository.deleteByRunId(run.getId());
        }
        trafficRunRepository.deleteByTargetId(id);
        repository.deleteById(id);
        targetRateLimiter.reset(id);
    }

    @Transactional
    public ApiTargetDto applyLimit(Long id, TargetLimitConfig limit) {
        ApiTarget target = requireTarget(id);
        target.setLimitAlgorithm(limit.algorithm());
        target.setLimitMaxRequests(limit.maxRequests());
        target.setLimitWindowSeconds(limit.windowSeconds());
        target.setLimitBurstCapacity(limit.burstCapacity());
        target.setUpdatedAt(Instant.now());
        return toDto(repository.save(target));
    }

    @Transactional(readOnly = true)
    public TargetExecutionPlan executionPlan(Long id) {
        ApiTarget target = requireTarget(id);
        return new TargetExecutionPlan(
                target.getId(),
                target.getName(),
                target.getMethod(),
                target.getUrl(),
                decryptHeaders(target),
                readQueryParams(target.getQueryParamsJson()),
                target.getBody(),
                configuredLimit(target));
    }

    @Transactional(readOnly = true)
    public ApiTestResultDto test(Long id) {
        ApiTarget target = requireTarget(id);
        HttpExecutionResult result = httpClient.execute(
                target.getMethod(),
                target.getUrl(),
                decryptHeaders(target),
                readQueryParams(target.getQueryParamsJson()),
                target.getBody());
        return ApiTestResultDto.from(result);
    }

    public ApiTestResultDto testAdhoc(ApiTestRequest request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required.");
        }
        TargetMethod method = TargetMethod.parse(request.method());
        validateUrl(request.url());
        HttpExecutionResult result = httpClient.execute(
                method,
                request.url(),
                sanitizeHeaders(request.headers()),
                sanitizeQueryParams(request.queryParams()),
                request.body());
        return ApiTestResultDto.from(result);
    }

    private void apply(ApiTarget target, ApiTargetRequest request, Map<String, String> existingHeaders) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request body is required.");
        }
        String name = request.name() == null ? "" : request.name().trim();
        if (name.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Name is required.");
        }
        if (name.length() > MAX_NAME_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Name must be at most " + MAX_NAME_LENGTH + " characters.");
        }
        validateUrl(request.url());
        TargetMethod method = TargetMethod.parse(request.method());

        target.setName(name);
        target.setMethod(method);
        target.setUrl(request.url().trim());
        target.setQueryParamsJson(writeQueryParams(sanitizeQueryParams(request.queryParams())));
        target.setBody(request.body());
        target.setEncryptedHeaders(encryptHeaders(mergeHeaders(existingHeaders, request.headers())));

        TargetLimitConfig limit = resolveLimit(target, request.limit());
        target.setLimitAlgorithm(limit.algorithm());
        target.setLimitMaxRequests(limit.maxRequests());
        target.setLimitWindowSeconds(limit.windowSeconds());
        target.setLimitBurstCapacity(limit.burstCapacity());
    }

    private TargetLimitConfig resolveLimit(ApiTarget target, TargetLimitRequest incoming) {
        TargetLimitConfig current = configuredLimit(target);
        if (incoming == null) {
            return current;
        }
        String algorithm = incoming.algorithm() == null || incoming.algorithm().isBlank()
                ? current.algorithm().name()
                : incoming.algorithm();
        int maxRequests = incoming.maxRequests() == null
                ? current.maxRequests()
                : incoming.maxRequests();
        int windowSeconds = incoming.windowSeconds() == null
                ? current.windowSeconds()
                : incoming.windowSeconds();
        int burstCapacity = incoming.burstCapacity() == null
                ? current.burstCapacity()
                : incoming.burstCapacity();
        try {
            return new TargetLimitConfig(
                    TargetLimitAlgorithm.parse(algorithm),
                    maxRequests,
                    windowSeconds,
                    burstCapacity);
        } catch (InvalidTargetException | IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    private TargetLimitConfig configuredLimit(ApiTarget target) {
        TargetLimitConfig defaults = TargetLimitConfig.defaults();
        try {
            return new TargetLimitConfig(
                    target.getLimitAlgorithm() == null
                            ? defaults.algorithm()
                            : target.getLimitAlgorithm(),
                    target.getLimitMaxRequests() == null
                            ? defaults.maxRequests()
                            : target.getLimitMaxRequests(),
                    target.getLimitWindowSeconds() == null
                            ? defaults.windowSeconds()
                            : target.getLimitWindowSeconds(),
                    target.getLimitBurstCapacity() == null
                            ? defaults.burstCapacity()
                            : target.getLimitBurstCapacity());
        } catch (IllegalArgumentException ex) {
            return defaults;
        }
    }

    private void validateUrl(String url) {
        if (url != null && url.trim().length() > MAX_URL_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "URL must be at most " + MAX_URL_LENGTH + " characters.");
        }
        try {
            ssrfGuard.validate(url);
        } catch (InvalidTargetException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    private Map<String, String> mergeHeaders(Map<String, String> existing, Map<String, String> incoming) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (incoming == null) {
            return merged;
        }
        for (Map.Entry<String, String> header : incoming.entrySet()) {
            String name = header.getKey();
            if (name == null || name.isBlank()) {
                continue;
            }
            String value = header.getValue();
            if (value == null || value.isBlank() || ApiTargetRequest.MASKED_SECRET.equals(value)) {
                if (existing.containsKey(name)) {
                    merged.put(name, existing.get(name));
                }
                continue;
            }
            merged.put(name, value);
        }
        return merged;
    }

    private Map<String, String> sanitizeHeaders(Map<String, String> headers) {
        if (headers == null) {
            return Map.of();
        }
        Map<String, String> sanitized = new LinkedHashMap<>();
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if (header.getKey() != null && !header.getKey().isBlank() && header.getValue() != null) {
                sanitized.put(header.getKey().trim(), header.getValue());
            }
        }
        return sanitized;
    }

    private Map<String, String> sanitizeQueryParams(Map<String, String> queryParams) {
        if (queryParams == null) {
            return Map.of();
        }
        Map<String, String> sanitized = new LinkedHashMap<>();
        for (Map.Entry<String, String> param : queryParams.entrySet()) {
            if (param.getKey() != null && !param.getKey().isBlank() && param.getValue() != null) {
                sanitized.put(param.getKey().trim(), param.getValue());
            }
        }
        return sanitized;
    }

    private String encryptHeaders(Map<String, String> headers) {
        if (headers.isEmpty()) {
            return null;
        }
        try {
            return cipher.encrypt(objectMapper.writeValueAsString(headers));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Unable to serialize headers", ex);
        }
    }

    private Map<String, String> decryptHeaders(ApiTarget target) {
        String encrypted = target.getEncryptedHeaders();
        if (encrypted == null || encrypted.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, String> decoded = objectMapper.readValue(cipher.decrypt(encrypted), STRING_MAP);
            return decoded == null ? new LinkedHashMap<>() : decoded;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Unable to read stored headers", ex);
        }
    }

    private String writeQueryParams(Map<String, String> queryParams) {
        if (queryParams.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(queryParams);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Unable to serialize query parameters", ex);
        }
    }

    private Map<String, String> readQueryParams(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, String> decoded = objectMapper.readValue(json, STRING_MAP);
            return decoded == null ? new LinkedHashMap<>() : decoded;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Unable to read stored query parameters", ex);
        }
    }

    private ApiTarget requireTarget(Long id) {
        return repository.findById(id).orElseThrow(() -> notFound(id));
    }

    private ResponseStatusException notFound(Long id) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "API target " + id + " was not found.");
    }

    private ApiTargetDto toDto(ApiTarget target) {
        Map<String, String> maskedHeaders = new LinkedHashMap<>();
        for (String name : decryptHeaders(target).keySet()) {
            maskedHeaders.put(name, ApiTargetRequest.MASKED_SECRET);
        }
        return new ApiTargetDto(
                target.getId(),
                target.getName(),
                target.getMethod().name(),
                target.getUrl(),
                maskedHeaders,
                readQueryParams(target.getQueryParamsJson()),
                target.getBody(),
                TargetLimitDto.from(configuredLimit(target)),
                target.getCreatedAt(),
                target.getUpdatedAt());
    }
}
