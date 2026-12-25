package com.example.ratelimiter.api;

import java.util.List;
import java.util.Map;

public record DatasetRecord(
        int recordNumber,
        String method,
        String path,
        Map<String, String> queryParams,
        Map<String, String> headers,
        String body,
        Long offsetMs) {
    public DatasetRecord {
        queryParams = queryParams == null ? Map.of() : Map.copyOf(queryParams);
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }
}
