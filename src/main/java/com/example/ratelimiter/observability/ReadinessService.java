package com.example.ratelimiter.observability;

import java.time.Instant;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.example.ratelimiter.adaptive.MlServiceProperties;
import com.example.ratelimiter.adaptive.client.AnomalyServiceClient;
import com.example.ratelimiter.adaptive.client.MlHealthDto;
import com.example.ratelimiter.config.RateLimitProperties;
import com.example.ratelimiter.ratelimit.store.CounterStore;
import com.example.ratelimiter.ratelimit.store.RedisCounterStore;

/**
 * Evaluates only the dependencies required by the selected deployment mode.
 * Redis is mandatory in {@code redis} store mode; ML is mandatory when adaptive
 * mode is enabled. No ML inference is triggered here: the ML check is a plain
 * GET to its /health endpoint.
 */
@Service
public class ReadinessService {

    public static final String READY = "READY";
    public static final String NOT_READY = "NOT_READY";

    private final RateLimitProperties rateLimitProperties;
    private final MlServiceProperties mlServiceProperties;
    private final ObjectProvider<CounterStore> counterStoreProvider;
    private final ObjectProvider<AnomalyServiceClient> anomalyServiceClientProvider;
    private final boolean adaptiveEnabled;

    public ReadinessService(RateLimitProperties rateLimitProperties,
            MlServiceProperties mlServiceProperties,
            ObjectProvider<CounterStore> counterStoreProvider,
            ObjectProvider<AnomalyServiceClient> anomalyServiceClientProvider,
            @Value("${adaptive.enabled:false}") boolean adaptiveEnabled) {
        this.rateLimitProperties = rateLimitProperties;
        this.mlServiceProperties = mlServiceProperties;
        this.counterStoreProvider = counterStoreProvider;
        this.anomalyServiceClientProvider = anomalyServiceClientProvider;
        this.adaptiveEnabled = adaptiveEnabled;
    }

    public ReadinessDto check() {
        ReadinessDto.Component application = ReadinessDto.Component.available(
                "application", "Application context is running.");
        ReadinessDto.Component redis = checkRedis();
        ReadinessDto.Component ml = checkMl();

        boolean ready = isSatisfied(redis) && isSatisfied(ml);
        return new ReadinessDto(
                ready ? READY : NOT_READY,
                Instant.now(),
                rateLimitProperties.getStore().name(),
                adaptiveEnabled,
                application,
                redis,
                ml);
    }

    private boolean isSatisfied(ReadinessDto.Component component) {
        return !component.required() || component.available();
    }

    private ReadinessDto.Component checkRedis() {
        boolean required = rateLimitProperties.getStore() == RateLimitProperties.StoreType.REDIS;
        if (!required) {
            return ReadinessDto.Component.notRequired("redis",
                    "Rate-limit store is MEMORY; Redis is not required.");
        }
        CounterStore store = counterStoreProvider.getIfAvailable();
        if (!(store instanceof RedisCounterStore redisStore)) {
            return ReadinessDto.Component.unavailable("redis",
                    "Redis store is configured but no RedisCounterStore bean is active.");
        }
        boolean available = redisStore.ping();
        return available
                ? ReadinessDto.Component.available("redis", "Redis PING returned PONG.")
                : ReadinessDto.Component.unavailable("redis",
                        "Redis PING failed: " + redisStore.getLastFailureDetail());
    }

    private ReadinessDto.Component checkMl() {
        boolean required = adaptiveEnabled && mlServiceProperties.isEnabled();
        if (!required) {
            return ReadinessDto.Component.notRequired("ml",
                    "Adaptive mode or ML integration is disabled; ML is not required.");
        }
        AnomalyServiceClient client = anomalyServiceClientProvider.getIfAvailable();
        if (client == null) {
            return ReadinessDto.Component.unavailable("ml", "No ML service client bean is available.");
        }
        try {
            MlHealthDto health = client.health();
            if (health == null || health.getStatus() == null || health.getStatus().isBlank()) {
                return ReadinessDto.Component.unavailable("ml", "ML service returned an invalid health response.");
            }
            if (!health.isModelReady()) {
                return ReadinessDto.Component.unavailable("ml",
                        "ML service is reachable but its model is not ready.");
            }
            return ReadinessDto.Component.available("ml",
                    "ML /health returned '" + health.getStatus() + "' with model ready.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return ReadinessDto.Component.unavailable("ml", "ML health check was interrupted.");
        } catch (Exception ex) {
            return ReadinessDto.Component.unavailable("ml",
                    "ML health check failed (" + ex.getClass().getSimpleName() + ").");
        }
    }
}
