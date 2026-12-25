package com.example.ratelimiter.api;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/**
 * Returns a small, consistent error payload for API-registry requests so the
 * frontend can show validation details instead of a generic status message.
 */
@RestControllerAdvice(assignableTypes = {ApiTargetController.class, TargetRecommendationController.class,
        TrafficRunController.class})
public class ApiExceptionHandler {

    @ExceptionHandler(InvalidTargetException.class)
    public ResponseEntity<Map<String, String>> handleInvalidTarget(InvalidTargetException ex) {
        return error(HttpStatus.BAD_REQUEST, ex.getMessage());
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handleResponseStatus(ResponseStatusException ex) {
        String reason = ex.getReason();
        if (reason == null || reason.isBlank()) {
            reason = ex.getStatusCode().toString();
        }
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("message", reason));
    }

    private ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("message", message));
    }
}
