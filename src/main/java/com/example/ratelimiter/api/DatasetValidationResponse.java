package com.example.ratelimiter.api;

public record DatasetValidationResponse(
        boolean valid,
        String fileName,
        String fileType,
        int recordCount,
        java.util.List<DatasetValidationError> errors) { }
