package com.example.ratelimiter.adaptive.lock;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import com.example.ratelimiter.adaptive.AdaptiveIntegrationProperties;
import com.example.ratelimiter.config.RedisRateLimitProperties;

/**
 * Redis leader lock with a monotonic fencing token and lease renewal.
 *
 * <p>Acquisition atomically checks that the lock is free, increments an epoch
 * key, and writes a token containing that epoch. Every shared-limit write
 * made on this thread carries the epoch; the store rejects writes whose epoch
 * is no longer current, so a former leader whose lease expired cannot overwrite
 * a newer limit.
 */
public class RedisAdaptiveEvaluationLock implements AdaptiveEvaluationLock {

    private static final Logger log = LoggerFactory.getLogger(RedisAdaptiveEvaluationLock.class);

    private static final String ACQUIRE_SCRIPT = """
            if redis.call('EXISTS', KEYS[1]) == 1 then return nil end
            local epoch = redis.call('INCR', KEYS[2])
            local token = tostring(epoch) .. ':' .. ARGV[1]
            redis.call('SET', KEYS[1], token, 'PX', ARGV[2])
            return token
            """;

    private static final String RELEASE_SCRIPT = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            else
              return 0
            end
            """;

    private static final String RENEW_SCRIPT = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            else
              return 0
            end
            """;

    private static final DefaultRedisScript<String> ACQUIRE =
            new DefaultRedisScript<>(ACQUIRE_SCRIPT, String.class);
    private static final DefaultRedisScript<Long> RELEASE =
            new DefaultRedisScript<>(RELEASE_SCRIPT, Long.class);
    private static final DefaultRedisScript<Long> RENEW =
            new DefaultRedisScript<>(RENEW_SCRIPT, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisRateLimitProperties properties;
    private final long ttlMillis;
    private final AtomicReference<String> currentToken = new AtomicReference<>();
    private final AtomicLong lastFailureLogAt = new AtomicLong();

    public RedisAdaptiveEvaluationLock(StringRedisTemplate redisTemplate,
                                       RedisRateLimitProperties properties,
                                       AdaptiveIntegrationProperties integrationProperties) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.properties = Objects.requireNonNull(properties, "properties");
        Objects.requireNonNull(integrationProperties, "integrationProperties");
        long ttlSeconds = integrationProperties.getEvaluationLockTtlSeconds();
        if (ttlSeconds < 1) {
            throw new IllegalArgumentException("adaptive.evaluation-lock-ttl-seconds must be at least 1");
        }
        this.ttlMillis = Duration.ofSeconds(ttlSeconds).toMillis();
    }

    @Override
    public boolean tryAcquire() {
        String uuid = UUID.randomUUID().toString();
        try {
            String token = redisTemplate.execute(ACQUIRE, List.of(lockKey(), epochKey()),
                    uuid, Long.toString(ttlMillis));
            if (token == null) {
                return false;
            }
            currentToken.set(token);
            FencingContext.set(fenceFrom(token));
            return true;
        } catch (RuntimeException ex) {
            logFailure(ex);
            return false;
        }
    }

    @Override
    public boolean renew() {
        String token = currentToken.get();
        if (token == null) {
            return false;
        }
        try {
            Long result = redisTemplate.execute(RENEW, List.of(lockKey()), token, Long.toString(ttlMillis));
            return Long.valueOf(1L).equals(result);
        } catch (RuntimeException ex) {
            logFailure(ex);
            return false;
        }
    }

    @Override
    public boolean isValid() {
        String token = currentToken.get();
        if (token == null) {
            return false;
        }
        try {
            return Objects.equals(token, redisTemplate.opsForValue().get(lockKey()));
        } catch (RuntimeException ex) {
            logFailure(ex);
            return false;
        }
    }

    @Override
    public long fence() {
        String token = currentToken.get();
        return token == null ? 0L : fenceFrom(token);
    }

    @Override
    public void release() {
        String token = currentToken.getAndSet(null);
        FencingContext.clear();
        if (token == null) {
            return;
        }
        try {
            redisTemplate.execute(RELEASE, List.of(lockKey()), token);
        } catch (RuntimeException ex) {
            logFailure(ex);
        }
    }

    String lockKey() {
        return properties.getKeyPrefix() + ":adaptive:lock";
    }

    String epochKey() {
        return properties.getKeyPrefix() + ":adaptive:epoch";
    }

    private static long fenceFrom(String token) {
        int separator = token.indexOf(':');
        if (separator <= 0) {
            return 0L;
        }
        try {
            return Long.parseLong(token.substring(0, separator));
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private void logFailure(RuntimeException ex) {
        long now = System.currentTimeMillis();
        long intervalMillis = Math.max(1, properties.getFailureLogIntervalSeconds()) * 1000;
        long previous = lastFailureLogAt.get();
        if (now - previous >= intervalMillis && lastFailureLogAt.compareAndSet(previous, now)) {
            log.warn("Redis adaptive-evaluation lock unavailable; skipping adaptive evaluation: {}",
                    ex.toString());
        }
    }
}
