package com.example.ratelimiter.testonly;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ratelimiter.adaptive.AdaptiveLimitAdvisor;
import com.example.ratelimiter.adaptive.integration.AdaptiveEvaluationScheduler;
import com.example.ratelimiter.adaptive.store.AdaptiveStatusOutboxStore;
import com.example.ratelimiter.adaptive.store.AdaptiveStatusSnapshot;
import com.example.ratelimiter.adaptive.store.AdaptiveStatusStore;
import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.example.ratelimiter.monitoring.CompletedWindowStore;

/**
 * Test-only coordination observability. It exposes only non-secret counters and
 * identities for independent-process assertions; the leader token itself is
 * never returned.
 */
@RestController
@Profile("test-faults")
@ConditionalOnProperty(name = "test-fault-injection.enabled", havingValue = "true")
@RequestMapping(path = "/test/coordination", produces = MediaType.APPLICATION_JSON_VALUE)
public class TestCoordinationController {

    private final StringRedisTemplate redisTemplate;
    private final RedisRateLimitProperties properties;
    private final ObjectProvider<AdaptiveEvaluationScheduler> schedulerProvider;
    private final ObjectProvider<AdaptiveLimitAdvisor> advisorProvider;
    private final ObjectProvider<AdaptiveStatusStore> statusStoreProvider;
    private final ObjectProvider<AdaptiveStatusOutboxStore> outboxStoreProvider;
    private final ObjectProvider<CompletedWindowStore> queueProvider;

    public TestCoordinationController(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties,
            ObjectProvider<AdaptiveEvaluationScheduler> schedulerProvider,
            ObjectProvider<AdaptiveLimitAdvisor> advisorProvider,
            ObjectProvider<AdaptiveStatusStore> statusStoreProvider,
            ObjectProvider<AdaptiveStatusOutboxStore> outboxStoreProvider,
            ObjectProvider<CompletedWindowStore> queueProvider) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.schedulerProvider = schedulerProvider;
        this.advisorProvider = advisorProvider;
        this.statusStoreProvider = statusStoreProvider;
        this.outboxStoreProvider = outboxStoreProvider;
        this.queueProvider = queueProvider;
    }

    @GetMapping
    public Map<String, Object> coordination() {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            String prefix = properties.getKeyPrefix();
            String token = redisTemplate.opsForValue().get(prefix + ":adaptive:lock");
            String epoch = redisTemplate.opsForValue().get(prefix + ":adaptive:epoch");
            AdaptiveEvaluationScheduler scheduler = schedulerProvider.getIfAvailable();
            AdaptiveLimitAdvisor advisor = advisorProvider.getIfAvailable();
            CompletedWindowStore queue = queueProvider.getIfAvailable();
            AdaptiveStatusOutboxStore outbox = outboxStoreProvider.getIfAvailable();
            AdaptiveStatusStore statusStore = statusStoreProvider.getIfAvailable();

            result.put("evaluatorInstanceId", scheduler == null ? null : scheduler.getEvaluatorInstanceId());
            result.put("lockHeld", token != null);
            result.put("lockFence", fence(token));
            result.put("epoch", parseLong(epoch));
            result.put("queueSize", queue == null ? null : queue.size());
            result.put("outboxPending", outbox == null ? null : outbox.pendingCountOrNull());
            result.put("lastProcessedWindowSequence",
                    advisor == null ? null : advisor.getLastProcessedWindowSequence());

            Optional<AdaptiveStatusSnapshot> shared = statusStore == null
                    ? Optional.empty() : statusStore.get();
            result.put("sharedStatusSequence", shared.map(AdaptiveStatusSnapshot::windowSequence).orElse(null));
            result.put("sharedStatusFence", shared.map(AdaptiveStatusSnapshot::leaderFence).orElse(null));
            result.put("sharedStatusEvaluatorInstanceId",
                    shared.map(AdaptiveStatusSnapshot::evaluatorInstanceId).orElse(null));
            result.put("sharedStatusCurrentLimit", shared.map(AdaptiveStatusSnapshot::currentLimit).orElse(null));
            result.put("sharedStatusDecisionAction", shared
                    .map(AdaptiveStatusSnapshot::lastDecision)
                    .map(AdaptiveStatusSnapshot.DecisionSnapshot::action)
                    .orElse(null));
            result.put("statusSource", statusStore == null ? "NONE" : statusStore.read().source().name());
        } catch (RuntimeException ex) {
            result.put("error", ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
        return result;
    }

    private static Long fence(String token) {
        if (token == null) {
            return null;
        }
        int separator = token.indexOf(':');
        if (separator <= 0) {
            return null;
        }
        try {
            return Long.parseLong(token.substring(0, separator));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Long parseLong(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
