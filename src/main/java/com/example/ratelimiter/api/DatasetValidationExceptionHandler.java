package com.example.ratelimiter.api;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = TrafficRunController.class)
public class DatasetValidationExceptionHandler {

    @ExceptionHandler(DatasetValidationException.class)
    public ResponseEntity<Map<String, Object>> handle(DatasetValidationException ex) {
        DatasetValidationResult result = ex.getResult();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", HttpStatus.BAD_REQUEST.value());
        body.put("error", "Bad Request");
        body.put("message", "Dataset validation failed.");
        body.put("fileName", result.fileName());
        body.put("fileType", result.fileType());
        body.put("recordCount", result.recordCount());
        body.put("errors", result.errors());
        return ResponseEntity.badRequest().body(body);
    }
}
