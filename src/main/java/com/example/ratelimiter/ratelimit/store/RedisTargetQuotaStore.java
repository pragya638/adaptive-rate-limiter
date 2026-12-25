package com.example.ratelimiter.ratelimit.store;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import com.example.ratelimiter.api.TargetLimitConfig;
import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.example.ratelimiter.ratelimit.ClientKey;
import com.example.ratelimiter.ratelimit.RateLimitDecision;

public class RedisTargetQuotaStore implements TargetQuotaStore {

    private static final Logger log = LoggerFactory.getLogger(RedisTargetQuotaStore.class);

    private static final String TIME_AND_LIMITS = """
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local limit = tonumber(ARGV[1])
            local window = tonumber(ARGV[2])
            local ttl = tonumber(ARGV[3])
            """;

    private static final String FIXED_SCRIPT = TIME_AND_LIMITS + """
            local bucket = math.floor(now / window) * window
            local key = KEYS[1] .. ':fw:' .. bucket
            local current = redis.call('INCR', key)
            if current == 1 then
              redis.call('PEXPIRE', key, ttl)
            end
            local allowed = 0
            if current <= limit then
              allowed = 1
            end
            local remaining = limit - current
            if remaining < 0 then
              remaining = 0
            end
            local resetMillis = bucket + window - now
            if resetMillis < 1 then
              resetMillis = 1
            end
            local resetAfter = math.ceil(resetMillis / 1000)
            local retryAfter = 0
            if allowed == 0 then
              retryAfter = resetAfter
            end
            return {allowed, remaining, retryAfter, resetAfter}
            """;

    private static final String SLIDING_SCRIPT = TIME_AND_LIMITS + """
            local key = KEYS[1]
            redis.call('ZREMRANGEBYSCORE', key, '-inf', now - window)
            local count = redis.call('ZCARD', key)
            local allowed = 0
            if count < limit then
              allowed = 1
              redis.call('ZADD', key, now, ARGV[4])
              count = count + 1
            end
            redis.call('PEXPIRE', key, ttl)
            local remaining = limit - count
            if remaining < 0 then
              remaining = 0
            end
            local resetMillis = window
            local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
            if oldest[2] ~= nil then
              resetMillis = tonumber(oldest[2]) + window - now
              if resetMillis < 1 then
                resetMillis = 1
              end
            end
            local resetAfter = math.ceil(resetMillis / 1000)
            local retryAfter = 0
            if allowed == 0 then
              retryAfter = resetAfter
            end
            return {allowed, remaining, retryAfter, resetAfter}
            """;

    private static final String TOKEN_SCRIPT = TIME_AND_LIMITS + """
            local burst = tonumber(ARGV[4])
            local capacity = limit
            if burst < capacity then
              capacity = burst
            end
            if capacity < 1 then
              capacity = 1
            end
            local raw = redis.call('GET', KEYS[1])
            local tokens = nil
            local last = nil
            if raw ~= false then
              local sep = string.find(raw, '|', 1, true)
              if sep ~= nil then
                tokens = tonumber(string.sub(raw, 1, sep - 1))
                last = tonumber(string.sub(raw, sep + 1))
              end
            end
            if tokens == nil or last == nil then
              tokens = capacity
              last = now
            end
            local rate = limit / window
            if now > last then
              tokens = math.min(capacity, tokens + (now - last) * rate)
              last = now
            elseif now < last then
              last = now
            end
            if tokens > capacity then
              tokens = capacity
            end
            local allowed = 0
            if tokens >= 1 - 0.000000001 then
              allowed = 1
              tokens = math.max(0, tokens - 1)
            end
            redis.call('SET', KEYS[1], string.format('%.6f|%d', tokens, last), 'PX', ttl)
            local remaining = math.floor(tokens)
            if remaining < 0 then
              remaining = 0
            end
            local retryMillis = 0
            if allowed == 0 then
              retryMillis = math.ceil((1 - tokens) / rate)
              if retryMillis < 1 then
                retryMillis = 1
              end
            end
            local resetMillis = math.ceil((capacity - tokens) / rate)
            if resetMillis < 1 then
              resetMillis = 1
            end
            return {allowed, remaining, math.ceil(retryMillis / 1000), math.ceil(resetMillis / 1000)}
            """;

    private static final DefaultRedisScript<List> FIXED = new DefaultRedisScript<>(FIXED_SCRIPT, List.class);
    private static final DefaultRedisScript<List> SLIDING = new DefaultRedisScript<>(SLIDING_SCRIPT, List.class);
    private static final DefaultRedisScript<List> TOKEN = new DefaultRedisScript<>(TOKEN_SCRIPT, List.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisRateLimitProperties properties;
    private final AtomicLong lastFailureLogAt = new AtomicLong();

    public RedisTargetQuotaStore(StringRedisTemplate redisTemplate, RedisRateLimitProperties properties) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.properties = Objects.requireNonNull(properties, "properties");
        if (properties.getKeyPrefix() == null || properties.getKeyPrefix().isBlank()) {
            throw new IllegalArgumentException("rate-limit.redis.key-prefix must not be blank");
        }
        if (properties.getTtlGrace() == null || properties.getTtlGrace().isNegative()) {
            throw new IllegalArgumentException("rate-limit.redis.ttl-grace must be zero or positive");
        }
        Objects.requireNonNull(properties.getFailureMode(), "rate-limit.redis.failure-mode");
    }

    @Override
    public RateLimitDecision tryAcquire(long targetId, String clientKey, TargetLimitConfig config,
            int effectiveLimit) {
        int effective = Math.max(1, Math.min(config.maxRequests(), effectiveLimit));
        String key = baseKey(targetId, clientKey, config);
        long window = config.windowMillis();
        try {
            return switch (config.algorithm()) {
                case FIXED_WINDOW -> fixedWindow(key, window, effective);
                case SLIDING_WINDOW -> slidingWindow(key, window, effective);
                case TOKEN_BUCKET -> tokenBucket(key, config, window, effective);
            };
        } catch (RuntimeException ex) {
            logFailure(ex);
            return degradedDecision(effective, window);
        }
    }

    @Override
    public void reset(long targetId) {
        String pattern = properties.getKeyPrefix() + ":target:" + targetId + ":*";
        List<String> batch = new ArrayList<>();
        try (Cursor<String> cursor = redisTemplate.scan(
                ScanOptions.scanOptions().match(pattern).count(100).build())) {
            while (cursor.hasNext()) {
                batch.add(cursor.next());
                if (batch.size() >= 100) {
                    redisTemplate.delete(batch);
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) {
                redisTemplate.delete(batch);
            }
        } catch (RuntimeException ex) {
            logFailure(ex);
        }
    }

    private RateLimitDecision fixedWindow(String key, long window, int effectiveLimit) {
        List<Object> values = execute(FIXED, List.of(key),
                Integer.toString(effectiveLimit), Long.toString(window), Long.toString(ttlMillis(window)));
        return decision(values, effectiveLimit);
    }

    private RateLimitDecision slidingWindow(String key, long window, int effectiveLimit) {
        List<Object> values = execute(SLIDING, List.of(key),
                Integer.toString(effectiveLimit), Long.toString(window), Long.toString(ttlMillis(window)),
                System.currentTimeMillis() + "-" + UUID.randomUUID());
        return decision(values, effectiveLimit);
    }

    private RateLimitDecision tokenBucket(String key, TargetLimitConfig config, long window, int effectiveLimit) {
        List<Object> values = execute(TOKEN, List.of(key),
                Integer.toString(effectiveLimit), Long.toString(window), Long.toString(ttlMillis(window)),
                Integer.toString(config.burstCapacity()));
        return decision(values, effectiveLimit);
    }

    @SuppressWarnings("unchecked")
    private List<Object> execute(DefaultRedisScript<List> script, List<String> keys, String... args) {
        List result = redisTemplate.execute(script, keys, args);
        if (result == null || result.size() < 4) {
            throw new IllegalStateException("Redis target quota script returned an invalid result");
        }
        return (List<Object>) result;
    }

    private RateLimitDecision decision(List<Object> values, int effectiveLimit) {
        long allowed = number(values.get(0));
        long remaining = Math.max(0L, Math.min(effectiveLimit, number(values.get(1))));
        long retryAfter = Math.max(0L, number(values.get(2)));
        long resetAfter = Math.max(1L, number(values.get(3)));
        return new RateLimitDecision(allowed == 1L, effectiveLimit, (int) remaining, retryAfter,
                false, false, resetAfter);
    }

    private RateLimitDecision degradedDecision(int effectiveLimit, long windowMillis) {
        long retryAfter = secondsUntil(windowMillis);
        if (properties.getFailureMode() == RedisRateLimitProperties.FailureMode.CLOSED) {
            return new RateLimitDecision(false, effectiveLimit, 0, retryAfter, true, true, retryAfter);
        }
        return new RateLimitDecision(true, effectiveLimit, effectiveLimit, 0, true, false, retryAfter);
    }

    private String baseKey(long targetId, String clientKey, TargetLimitConfig config) {
        String safeClient = clientKey == null || clientKey.isBlank() ? DEFAULT_CLIENT_KEY : clientKey;
        return properties.getKeyPrefix() + ":target:" + targetId
                + ":" + ClientKey.forStorage(safeClient)
                + ":" + ClientKey.forStorage(config.signature());
    }

    private long ttlMillis(long windowMillis) {
        long grace = properties.getTtlGrace().toMillis();
        if (grace > Long.MAX_VALUE - windowMillis) {
            return Long.MAX_VALUE;
        }
        return Math.max(1L, windowMillis + grace);
    }

    private static long number(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(value));
    }

    private static long secondsUntil(long millis) {
        return Math.max(1L, (millis + 999L) / 1000L);
    }

    private void logFailure(RuntimeException ex) {
        long now = System.currentTimeMillis();
        long interval = Math.max(1L, properties.getFailureLogIntervalSeconds()) * 1000L;
        long previous = lastFailureLogAt.get();
        if (now - previous >= interval && lastFailureLogAt.compareAndSet(previous, now)) {
            log.warn("Redis target quota store unavailable; applying '{}' failure mode: {}",
                    properties.getFailureMode(), ex.toString());
        }
    }
}
