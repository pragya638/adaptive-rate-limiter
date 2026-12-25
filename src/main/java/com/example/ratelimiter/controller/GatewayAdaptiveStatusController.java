package com.example.ratelimiter.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ratelimiter.gateway.adaptive.GatewayAdaptiveLimiter;
import com.example.ratelimiter.gateway.adaptive.GatewayAdaptiveStatusDto;

/**
 * Exposes the observed gateway trend and the active shared limit for audit.
 */
@RestController
@RequestMapping("/api/gateway/adaptive")
public class GatewayAdaptiveStatusController {

    private final GatewayAdaptiveLimiter adaptiveLimiter;

    public GatewayAdaptiveStatusController(GatewayAdaptiveLimiter adaptiveLimiter) {
        this.adaptiveLimiter = adaptiveLimiter;
    }

    @GetMapping
    public GatewayAdaptiveStatusDto status() {
        return adaptiveLimiter.status();
    }
}
