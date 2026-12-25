package com.example.ratelimiter.api;

import java.util.List;

public record DatasetValidationError(int recordNumber, String field, String message) { }
