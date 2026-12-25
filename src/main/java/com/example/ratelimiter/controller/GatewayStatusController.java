package com.example.ratelimiter.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ratelimiter.gateway.ApiGatewayFilter;
import com.example.ratelimiter.gateway.GatewayProperties;
import com.example.ratelimiter.gateway.GatewayStatusDto;

/** Exposes gateway configuration so the dashboard can render the correct endpoint. */
@RestController
@RequestMapping("/api/gateway")
public class GatewayStatusController {

    private final GatewayProperties properties;

    public GatewayStatusController(GatewayProperties properties) {
        this.properties = properties;
    }

    @GetMapping("/status")
    public GatewayStatusDto status() {
        return new GatewayStatusDto(
                properties.isEnabled(),
                ApiGatewayFilter.PREFIX,
                properties.isRequireClientApiKey(),
                properties.getMaxRequestBodyBytes(),
                properties.isForwardClientHeaders());
    }
}
