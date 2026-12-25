package com.example.ratelimiter.api;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * A user-configured target API endpoint.
 *
 * <p>Header values are stored encrypted in {@link #encryptedHeaders} and are
 * never exposed to the frontend or written to logs. Query parameters and the
 * request body are configuration, not credentials.
 */
@Entity
@Table(name = "api_targets")
public class ApiTarget {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 200)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private TargetMethod method;

    @Column(nullable = false, length = 2048)
    private String url;

    @Column(columnDefinition = "TEXT")
    private String encryptedHeaders;

    @Column(columnDefinition = "TEXT")
    private String queryParamsJson;

    @Column(columnDefinition = "TEXT")
    private String body;

    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private TargetLimitAlgorithm limitAlgorithm;

    private Integer limitMaxRequests;

    private Integer limitWindowSeconds;

    private Integer limitBurstCapacity;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    protected ApiTarget() {
    }

    public ApiTarget(String name, TargetMethod method, String url) {
        this.name = name;
        this.method = method;
        this.url = url;
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public TargetMethod getMethod() {
        return method;
    }

    public void setMethod(TargetMethod method) {
        this.method = method;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getEncryptedHeaders() {
        return encryptedHeaders;
    }

    public void setEncryptedHeaders(String encryptedHeaders) {
        this.encryptedHeaders = encryptedHeaders;
    }

    public String getQueryParamsJson() {
        return queryParamsJson;
    }

    public void setQueryParamsJson(String queryParamsJson) {
        this.queryParamsJson = queryParamsJson;
    }

    public String getBody() {
        return body;
    }

    public void setBody(String body) {
        this.body = body;
    }

    public TargetLimitAlgorithm getLimitAlgorithm() {
        return limitAlgorithm;
    }

    public void setLimitAlgorithm(TargetLimitAlgorithm limitAlgorithm) {
        this.limitAlgorithm = limitAlgorithm;
    }

    public Integer getLimitMaxRequests() {
        return limitMaxRequests;
    }

    public void setLimitMaxRequests(Integer limitMaxRequests) {
        this.limitMaxRequests = limitMaxRequests;
    }

    public Integer getLimitWindowSeconds() {
        return limitWindowSeconds;
    }

    public void setLimitWindowSeconds(Integer limitWindowSeconds) {
        this.limitWindowSeconds = limitWindowSeconds;
    }

    public Integer getLimitBurstCapacity() {
        return limitBurstCapacity;
    }

    public void setLimitBurstCapacity(Integer limitBurstCapacity) {
        this.limitBurstCapacity = limitBurstCapacity;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
