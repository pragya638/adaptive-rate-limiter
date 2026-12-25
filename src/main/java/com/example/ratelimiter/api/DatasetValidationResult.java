package com.example.ratelimiter.api;

import java.util.List;

public record DatasetValidationResult(
        boolean valid,
        String fileName,
        String fileType,
        int recordCount,
        List<DatasetValidationError> errors,
        List<DatasetRecord> records) {

    public static DatasetValidationResult invalid(String fileName, String fileType, List<DatasetValidationError> errors) {
        return new DatasetValidationResult(false, fileName, fileType, 0, errors, List.of());
    }

    public static DatasetValidationResult valid(String fileName, String fileType, List<DatasetRecord> records) {
        return new DatasetValidationResult(true, fileName, fileType, records.size(), List.of(), records);
    }
}
