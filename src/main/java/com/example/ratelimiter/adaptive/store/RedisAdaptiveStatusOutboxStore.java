package com.example.ratelimiter.adaptive.store;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Redis-backed durable outbox for adaptive status snapshots.
 *
 * <p>The outbox uses a hash keyed by a deterministic member and a sorted set
 * for ordered recovery. Both writes happen in one Lua script, so an entry is
 * either completely prepared or absent. Removal is compare-and-delete to
 * avoid deleting a newer entry for the same member.
 */
public class RedisAdaptiveStatusOutboxStore implements AdaptiveStatusOutboxStore {

    private static final Logger log = LoggerFactory.getLogger(RedisAdaptiveStatusOutboxStore.class);

    private static final DefaultRedisScript<Long> PREPARE_SCRIPT = new DefaultRedisScript<>(
            "local existing = redis.call('HGET', KEYS[1], ARGV[1]) "
            + "if existing then "
            + "  if existing == ARGV[2] then "
            + "    redis.call('ZADD', KEYS[2], 'NX', ARGV[3], ARGV[1]) "
            + "    return 1 "
            + "  end "
            + "  return 0 "
            + "end "
            + "redis.call('HSET', KEYS[1], ARGV[1], ARGV[2]) "
            + "redis.call('ZADD', KEYS[2], ARGV[3], ARGV[1]) "
            + "return 1",
            Long.class);

    private static final DefaultRedisScript<Long> REMOVE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('HGET', KEYS[1], ARGV[1]) == ARGV[2] then "
            + "  redis.call('HDEL', KEYS[1], ARGV[1]) "
            + "  redis.call('ZREM', KEYS[2], ARGV[1]) "
            + "  return 1 "
            + "end "
            + "return 0",
            Long.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisRateLimitProperties properties;
    private final ObjectMapper objectMapper;

    public RedisAdaptiveStatusOutboxStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties, ObjectMapper objectMapper) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper").copy();
        this.objectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @Override
    public boolean prepare(AdaptiveStatusSnapshot snapshot) {
        if (!isValid(snapshot)) {
            return false;
        }
        try {
            String member = member(snapshot);
            String payload = objectMapper.writeValueAsString(snapshot);
            Long result = redisTemplate.execute(PREPARE_SCRIPT, List.of(hashKey(), indexKey()),
                    member, payload, Long.toString(snapshot.windowSequence()));
            return Long.valueOf(1L).equals(result);
        } catch (RuntimeException | JsonProcessingException ex) {
            log.warn("Could not durably prepare adaptive status for window {}; refusing to acknowledge it: {}",
                    snapshot.windowSequence(), ex.toString());
            return false;
        }
    }

    @Override
    public List<AdaptiveStatusSnapshot> pending() {
        try {
            Map<Object, Object> entries = redisTemplate.opsForHash().entries(hashKey());
            List<AdaptiveStatusSnapshot> snapshots = new ArrayList<>();
            for (Map.Entry<Object, Object> entry : entries.entrySet()) {
                if (!(entry.getValue() instanceof String payload)) {
                    continue;
                }
                try {
                    AdaptiveStatusSnapshot snapshot = objectMapper.readValue(payload, AdaptiveStatusSnapshot.class);
                    if (isValid(snapshot)) {
                        snapshots.add(snapshot);
                    }
                } catch (JsonProcessingException ex) {
                    log.warn("Ignoring malformed adaptive status outbox entry {}: {}", entry.getKey(),
                            ex.getOriginalMessage());
                }
            }
            snapshots.sort(Comparator.comparingLong(AdaptiveStatusSnapshot::windowSequence));
            return snapshots;
        } catch (RuntimeException ex) {
            log.warn("Could not read adaptive status outbox: {}", ex.toString());
            return List.of();
        }
    }

    @Override
    public Integer pendingCountOrNull() {
        try {
            Long size = redisTemplate.opsForHash().size(hashKey());
            return size == null ? 0 : size.intValue();
        } catch (RuntimeException ex) {
            log.warn("Could not read adaptive status outbox count: {}", ex.toString());
            return null;
        }
    }

    @Override
    public boolean remove(AdaptiveStatusSnapshot snapshot) {
        if (!isValid(snapshot)) {
            return false;
        }
        try {
            String member = member(snapshot);
            String payload = objectMapper.writeValueAsString(snapshot);
            Long result = redisTemplate.execute(REMOVE_SCRIPT, List.of(hashKey(), indexKey()),
                    member, payload);
            return Long.valueOf(1L).equals(result);
        } catch (RuntimeException | JsonProcessingException ex) {
            log.warn("Could not remove adaptive status outbox entry for window {}: {}",
                    snapshot.windowSequence(), ex.toString());
            return false;
        }
    }

    String hashKey() {
        return properties.getKeyPrefix() + ":adaptive:status-outbox";
    }

    String indexKey() {
        return properties.getKeyPrefix() + ":adaptive:status-outbox-index";
    }

    private static boolean isValid(AdaptiveStatusSnapshot snapshot) {
        return snapshot != null
                && snapshot.schemaVersion() == AdaptiveStatusSnapshot.SCHEMA_VERSION
                && snapshot.evaluatorInstanceId() != null
                && !snapshot.evaluatorInstanceId().isBlank();
    }

    private static String member(AdaptiveStatusSnapshot snapshot) {
        return snapshot.windowSequence() + ":" + snapshot.evaluatorInstanceId();
    }
}
