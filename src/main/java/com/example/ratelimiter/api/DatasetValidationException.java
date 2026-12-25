package com.example.ratelimiter.api;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public class DatasetValidationException extends ResponseStatusException {
    private final DatasetValidationResult result;

    public DatasetValidationException(DatasetValidationResult result) {
        super(HttpStatus.BAD_REQUEST, "Dataset validation failed.");
        this.result = result;
    }

    public DatasetValidationResult getResult() {
        return result;
    }
}
