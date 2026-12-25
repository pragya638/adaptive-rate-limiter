package com.example.ratelimiter.demo;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.example.ratelimiter.api.ApiTargetDto;
import com.example.ratelimiter.api.ApiTargetRequest;
import com.example.ratelimiter.api.ApiTargetService;
import com.example.ratelimiter.api.TargetLimitRequest;

/**
 * Seeds three registered demo targets (E-commerce, Banking, Analytics) that all
 * point at the local loopback demo upstream ({@code http://127.0.0.1:9090/ping}).
 *
 * <p>The local stub is the narrow {@code app.outbound.allow-local-stub} exception
 * already supported by {@code SsrfGuard}; this seeder does not weaken SSRF
 * protection. It only runs when {@code demo.seed-targets=true} (set by the demo
 * run script), and it never overwrites existing targets.
 */
@Component
@ConditionalOnProperty(prefix = "demo", name = "seed-targets", havingValue = "true")
public class DemoTargetSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoTargetSeeder.class);

    private static final List<String> DEMO_TARGETS = List.of(
            "E-commerce Storefront",
            "Banking Operations",
            "Analytics Ingestion");

    private final ApiTargetService targetService;
    private final String demoUpstreamUrl;

    public DemoTargetSeeder(ApiTargetService targetService,
            @org.springframework.beans.factory.annotation.Value(
                    "${demo.upstream-url:http://127.0.0.1:9090/ping}") String demoUpstreamUrl) {
        this.targetService = targetService;
        this.demoUpstreamUrl = demoUpstreamUrl;
    }

    @Override
    public void run(ApplicationArguments args) {
        Set<String> existing = targetService.list().stream()
                .map(ApiTargetDto::name)
                .collect(Collectors.toSet());
        for (String name : DEMO_TARGETS) {
            if (existing.contains(name)) {
                log.info("Demo target '{}' already registered; leaving it unchanged", name);
                continue;
            }
            try {
                ApiTargetRequest request = new ApiTargetRequest(
                        name,
                        "GET",
                        demoUpstreamUrl,
                        Map.of(),
                        Map.of(),
                        null,
                        new TargetLimitRequest("FIXED_WINDOW", 10, 10, 10));
                ApiTargetDto created = targetService.create(request);
                log.info("Seeded demo target '{}' (id={}) -> {}", name, created.id(), demoUpstreamUrl);
            } catch (RuntimeException ex) {
                log.warn("Could not seed demo target '{}' ({}). Register it manually if needed.",
                        name, ex.getMessage());
            }
        }
    }
}
