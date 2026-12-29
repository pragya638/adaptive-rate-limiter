package com.example.ratelimiter.gateway.adaptive;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes the persisted gateway adaptive decision log, newest first.
 */
@RestController
@RequestMapping("/api/gateway/decisions")
public class GatewayDecisionLogController {

    private final GatewayDecisionLogStore store;

    public GatewayDecisionLogController(GatewayDecisionLogStore store) {
        this.store = store;
    }

    @GetMapping
    public List<GatewayDecisionLogEntry> decisions(
            @RequestParam(required = false) Long targetId,
            @RequestParam(defaultValue = "50") int limit) {
        return store.recent(targetId, limit);
    }
}
