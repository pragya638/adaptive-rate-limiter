package com.example.ratelimiter.adaptive.store;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Redis-backed shared adaptive status metadata. Writes are atomic Lua CAS
 * operations guarded by the current leader epoch/lock and by
 * (windowSequence, leaderFence) monotonicity. Redis failures use a checked
 * local fallback for reads only; local state is never written back to Redis.
 */
public class RedisAdaptiveStatusStore implements AdaptiveStatusStore {

    private static final Logger log = LoggerFactory.getLogger(RedisAdaptiveStatusStore.class);

    private static final DefaultRedisScript<Long> PUBLISH_IF_NEWER_SCRIPT = new DefaultRedisScript<>("""
            local raw = redis.call('GET', KEYS[1])
            local curFence = 0
            local curSeq = -9223372036854775807
            if raw then
              local ok, decoded = pcall(cjson.decode, raw)
              if ok and decoded then
                curFence = tonumber(decoded['leaderFence'] or 0)
                curSeq = tonumber(decoded['windowSequence'] or '-9223372036854775807')
              end
            end

            local newFence = tonumber(ARGV[2])
            local newSeq = tonumber(ARGV[3])

            if newFence > 0 then
              local epoch = tonumber(redis.call('GET', KEYS[2]) or '0')
              if epoch ~= newFence then return 0 end
              local token = redis.call('GET', KEYS[3])
              if not token then return 0 end
              local separator = string.find(token, ':')
              if not separator then return 0 end
              if tonumber(string.sub(token, 1, separator - 1)) ~= newFence then return 0 end
            end

            if raw then
              if newFence < curFence then return 0 end
              if newSeq < curSeq then return 0 end
              if newFence == curFence and newSeq <= curSeq then return 0 end
            end

            redis.call('SET', KEYS[1], ARGV[1])
            return 1
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisRateLimitProperties properties;
    private final ObjectMapper objectMapper;
    private final AdaptiveStatusStore localFallback;
    private final AtomicLong lastFailureLogAt = new AtomicLong();

    public RedisAdaptiveStatusStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties,
            ObjectMapper objectMapper) {
        this(redisTemplate, properties, objectMapper, new InMemoryAdaptiveStatusStore());
    }

    RedisAdaptiveStatusStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties,
            ObjectMapper objectMapper,
            AdaptiveStatusStore localFallback) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper").copy();
        this.localFallback = Objects.requireNonNull(localFallback, "localFallback");
        this.objectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @Override
    public Optional<AdaptiveStatusSnapshot> get() {
        return read().snapshot();
    }

    @Override
    public Read read() {
        try {
            String raw = redisTemplate.opsForValue().get(statusKey());
            if (raw == null || raw.isBlank()) {
                return new Read(Optional.empty(), Source.REDIS_SHARED);
            }
            AdaptiveStatusSnapshot snapshot = objectMapper.readValue(raw, AdaptiveStatusSnapshot.class);
            if (snapshot == null || snapshot.schemaVersion() != AdaptiveStatusSnapshot.SCHEMA_VERSION) {
                return new Read(Optional.empty(), Source.REDIS_SHARED);
            }
            localFallback.publishIfNewer(snapshot);
            return new Read(Optional.of(snapshot), Source.REDIS_SHARED);
        } catch (RuntimeException | JsonProcessingException ex) {
            logFailure("read adaptive status", ex);
            return new Read(localFallback.get(), Source.LOCAL_FALLBACK);
        }
    }

    @Override
    public boolean publishIfNewer(AdaptiveStatusSnapshot snapshot) {
        if (snapshot == null || snapshot.schemaVersion() != AdaptiveStatusSnapshot.SCHEMA_VERSION) {
            return false;
        }
        try {
            String payload = objectMapper.writeValueAsString(snapshot);
            Long result = redisTemplate.execute(PUBLISH_IF_NEWER_SCRIPT,
                    List.of(statusKey(), epochKey(), lockKey()),
                    payload,
                    Long.toString(snapshot.leaderFence()),
                    Long.toString(snapshot.windowSequence()));
            boolean published = Long.valueOf(1L).equals(result);
            if (published) {
                localFallback.publishIfNewer(snapshot);
            }
            return published;
        } catch (RuntimeException | JsonProcessingException ex) {
            logFailure("publish adaptive status", ex);
            localFallback.publishIfNewer(snapshot);
            return false;
        }
    }

    @Override
    public void clear() {
        localFallback.clear();
        try {
            redisTemplate.delete(statusKey());
        } catch (RuntimeException ex) {
            logFailure("clear adaptive status", ex);
        }
    }

    String statusKey() {
        return properties.getKeyPrefix() + ":adaptive:status";
    }

    String epochKey() {
        return properties.getKeyPrefix() + ":adaptive:epoch";
    }

    String lockKey() {
        return properties.getKeyPrefix() + ":adaptive:lock";
    }

    private void logFailure(String action, Exception ex) {
        long now = System.currentTimeMillis();
        long intervalMillis = Math.max(1, properties.getFailureLogIntervalSeconds()) * 1000L;
        long previous = lastFailureLogAt.get();
        if (now - previous >= intervalMillis && lastFailureLogAt.compareAndSet(previous, now)) {
            log.warn("Redis unavailable while trying to {}: {}", action, ex.toString());
        }
    }
}
