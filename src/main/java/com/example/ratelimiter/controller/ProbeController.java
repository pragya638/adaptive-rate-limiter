package com.example.ratelimiter.controller;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ratelimiter.observability.ReadinessDto;
import com.example.ratelimiter.observability.ReadinessService;

/**
 * Deployment probes. These paths are outside /api/** so the rate-limit filter
 * never consumes a request slot or records metrics for orchestrator probes.
 */
@RestController
public class ProbeController {

    private final ReadinessService readinessService;

    public ProbeController(ReadinessService readinessService) {
        this.readinessService = readinessService;
    }

    @GetMapping(path = "/livez", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> live() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("service", "adaptive-rate-limiter");
        body.put("timestamp", Instant.now().toString());
        return body;
    }

    @GetMapping(path = "/readyz", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReadinessDto> ready() {
        ReadinessDto result = readinessService.check();
        return ReadinessService.READY.equals(result.status())
                ? ResponseEntity.ok(result)
                : ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(result);
    }
}
