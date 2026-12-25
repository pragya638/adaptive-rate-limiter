package com.example.ratelimiter.monitoring;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;

import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Redis-backed shared completed window queue.
 *
 * <p>Design: ZSET {@code rl:adaptive:windows} (score=sequence, member=sequence)
 * + payload key {@code rl:adaptive:window:{sequence}} containing JSON
 * {@link TrafficMetricsDto}. Publishing is idempotent and never overwrites an
 * existing payload (SET NX + ZADD NX). Consumption is leader-only by scheduler
 * contract; this store never uses destructive ZPOPMIN before successful
 * evaluation. Ack requires a still-valid leader and removes payload then ZSET
 * member.
 *
 * <p>Gap policy: if a queue member exists but payload is missing/corrupt, the
 * member is moved to gap set {@code rl:adaptive:windows:gaps} and removed from
 * the queue. The gap is observable and never silently advanced as processed
 * evaluation data.
 */
public class RedisCompletedWindowStore implements CompletedWindowStore {

    private static final Logger log = LoggerFactory.getLogger(RedisCompletedWindowStore.class);
    static final Duration DEFAULT_PAYLOAD_TTL = Duration.ofHours(6);

    private static final DefaultRedisScript<Long> PUBLISH_SCRIPT = new DefaultRedisScript<>(
            "local payloadExists = redis.call('EXISTS', KEYS[1]) "
            + "if payloadExists == 1 then "
            + "  redis.call('ZADD', KEYS[2], 'NX', ARGV[2], ARGV[2]) "
            + "  return 0 "
            + "end "
            + "redis.call('SET', KEYS[1], ARGV[1], 'NX', 'PX', ARGV[3]) "
            + "local after = redis.call('GET', KEYS[1]) "
            + "if after ~= ARGV[1] then return -1 end "
            + "redis.call('ZADD', KEYS[2], 'NX', ARGV[2], ARGV[2]) "
            + "return 1",
            Long.class);

    private static final DefaultRedisScript<Long> ACK_SCRIPT = new DefaultRedisScript<>(
            "redis.call('DEL', KEYS[1]) "
            + "redis.call('ZREM', KEYS[2], ARGV[1]) "
            + "redis.call('ZREM', KEYS[3], ARGV[1]) "
            + "return 1",
            Long.class);

    /**
     * Recovery republishes a buffered window under a freshly allocated global
     * sequence. The origin key makes repeated recovery attempts idempotent: if
     * a previous attempt committed, the same published sequence is returned
     * and no second queue entry is created.
     */
    private static final DefaultRedisScript<String> RECOVERY_PUBLISH_SCRIPT = new DefaultRedisScript<>(
            "local origin = redis.call('GET', KEYS[3]) "
            + "if origin then return 'DUPLICATE:' .. origin end "
            + "local seq = redis.call('INCR', KEYS[4]) "
            + "local payload = string.gsub(ARGV[1], ARGV[2], tostring(seq)) "
            + "redis.call('SET', KEYS[1] .. tostring(seq), payload, 'NX', 'PX', ARGV[3]) "
            + "redis.call('ZADD', KEYS[2], 'NX', tostring(seq), tostring(seq)) "
            + "redis.call('SET', KEYS[3], tostring(seq), 'PX', ARGV[3]) "
            + "return 'PUBLISHED:' .. seq",
            String.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisRateLimitProperties properties;
    private final ObjectMapper objectMapper;
    private final InMemoryCompletedWindowStore fallback;
    private final MonitoringWindowSequenceAllocator sequenceAllocator;
    private final Duration payloadTtl;
    private final AtomicLong lastFailureLogAt = new AtomicLong();
    private final AtomicLong lastGapLogAt = new AtomicLong();

    public RedisCompletedWindowStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties,
            ObjectMapper objectMapper) {
        this(redisTemplate, properties, objectMapper, DEFAULT_PAYLOAD_TTL);
    }

    public RedisCompletedWindowStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties,
            ObjectMapper objectMapper,
            Duration payloadTtl) {
        this(redisTemplate, properties, objectMapper, payloadTtl,
                new InMemoryCompletedWindowStore(), null);
    }

    public RedisCompletedWindowStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties,
            ObjectMapper objectMapper,
            MonitoringWindowSequenceAllocator sequenceAllocator) {
        this(redisTemplate, properties, objectMapper, DEFAULT_PAYLOAD_TTL,
                new InMemoryCompletedWindowStore(), sequenceAllocator);
    }

    RedisCompletedWindowStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties,
            ObjectMapper objectMapper,
            Duration payloadTtl,
            InMemoryCompletedWindowStore fallback,
            MonitoringWindowSequenceAllocator sequenceAllocator) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.fallback = Objects.requireNonNull(fallback, "fallback");
        this.sequenceAllocator = sequenceAllocator;
        this.payloadTtl = payloadTtl == null || payloadTtl.isNegative() || payloadTtl.isZero()
                ? DEFAULT_PAYLOAD_TTL : payloadTtl;
    }

    @Override
    public void publish(TrafficMetricsDto window) {
        if (window == null) {
            throw new IllegalArgumentException("window cannot be null");
        }
        try {
            publishToRedis(window);
            drainFallbackToRedis();
        } catch (RuntimeException | JsonProcessingException ex) {
            logFailure("publish completed window " + window.getWindowSequence(), ex);
            fallback.publish(window);
            log.warn("Buffered completed window {} in local fallback; cross-instance completeness is NOT guaranteed while Redis is unavailable",
                    window.getWindowSequence());
        }
    }

    private PublishResult publishToRedis(TrafficMetricsDto window) throws JsonProcessingException {
        String payload = objectMapper.writeValueAsString(window);
        Long result = redisTemplate.execute(PUBLISH_SCRIPT,
                List.of(payloadKey(window.getWindowSequence()), queueKey()),
                payload,
                Long.toString(window.getWindowSequence()),
                Long.toString(payloadTtl.toMillis()));
        if (result == null || result < 0) {
            throw new IllegalStateException("Atomic publish failed for sequence " + window.getWindowSequence());
        }
        return result == 0 ? PublishResult.DUPLICATE : PublishResult.PUBLISHED;
    }

    private enum PublishResult {
        PUBLISHED,
        DUPLICATE
    }

    @Override
    public TrafficMetricsDto peekFirst() {
        try {
            drainFallbackToRedis();
            while (true) {
                Long sequence = firstSequence();
                if (sequence == null) {
                    return fallback.peekFirst();
                }
                String payload = redisTemplate.opsForValue().get(payloadKey(sequence));
                if (payload == null) {
                    markGap(sequence, "missing payload");
                    continue;
                }
                try {
                    return objectMapper.readValue(payload, TrafficMetricsDto.class);
                } catch (JsonProcessingException ex) {
                    markGap(sequence, "corrupt payload: " + ex.getOriginalMessage());
                }
            }
        } catch (RuntimeException ex) {
            logFailure("peek completed window", ex);
            return fallback.peekFirst();
        }
    }

    @Override
    public TrafficMetricsDto removeFirst() {
        TrafficMetricsDto window = peekFirst();
        if (window != null) {
            ack(window);
        }
        return window;
    }

    @Override
    public void ack(TrafficMetricsDto window) {
        ack(window, null);
    }

    @Override
    public boolean ack(TrafficMetricsDto window, BooleanSupplier leaderStillValid) {
        if (window == null) {
            return false;
        }
        if (leaderStillValid != null && !leaderStillValid.getAsBoolean()) {
            log.warn("Refusing to ack completed window {} because leader lock is no longer valid", window.getWindowSequence());
            return false;
        }
        try {
            redisTemplate.execute(ACK_SCRIPT,
                    List.of(payloadKey(window.getWindowSequence()), queueKey(), gapKey()),
                    Long.toString(window.getWindowSequence()));
            return true;
        } catch (RuntimeException ex) {
            logFailure("ack completed window " + window.getWindowSequence(), ex);
            return false;
        }
    }

    @Override
    public int size() {
        try {
            Long size = redisTemplate.opsForZSet().zCard(queueKey());
            int redisSize = size == null ? 0 : size.intValue();
            return redisSize + fallback.size();
        } catch (RuntimeException ex) {
            logFailure("read completed window queue size", ex);
            return fallback.size();
        }
    }

    /** Returns queue size, or -1 when Redis is unavailable (fallback-only count would be misleading). */
    public int sizeOrMinusOne() {
        try {
            Long size = redisTemplate.opsForZSet().zCard(queueKey());
            int redisSize = size == null ? 0 : size.intValue();
            return redisSize + fallback.size();
        } catch (RuntimeException ex) {
            logFailure("read completed window queue size", ex);
            return -1;
        }
    }

    @Override
    public void clear() {
        try {
            var members = redisTemplate.opsForZSet().range(queueKey(), 0, -1);
            if (members != null) {
                for (String member : members) {
                    deleteMemberPayload(member);
                }
            }
            var gaps = redisTemplate.opsForZSet().range(gapKey(), 0, -1);
            if (gaps != null) {
                for (String member : gaps) {
                    deleteMemberPayload(member);
                }
            }
            redisTemplate.delete(queueKey());
            redisTemplate.delete(gapKey());
        } catch (RuntimeException ex) {
            logFailure("clear completed window queue", ex);
        } finally {
            fallback.clear();
        }
    }

    @Override
    public List<Long> missingPayloadSequences() {
        try {
            var members = redisTemplate.opsForZSet().range(gapKey(), 0, -1);
            if (members == null || members.isEmpty()) {
                return List.of();
            }
            List<Long> sequences = new java.util.ArrayList<>();
            for (String member : members) {
                try {
                    sequences.add(Long.parseLong(member));
                } catch (NumberFormatException ignored) {
                    // ignore malformed member
                }
            }
            return sequences;
        } catch (RuntimeException ex) {
            logFailure("read missing completed window payloads", ex);
            return List.of();
        }
    }

    String queueKey() {
        return properties.getKeyPrefix() + ":adaptive:windows";
    }

    String payloadKey(long sequence) {
        return payloadKeyPrefix() + sequence;
    }

    String payloadKeyPrefix() {
        return properties.getKeyPrefix() + ":adaptive:window:";
    }

    String originKey(long localSequence) {
        return properties.getKeyPrefix() + ":adaptive:window-origin:" + localSequence;
    }

    String sequenceKey() {
        return properties.getKeyPrefix() + ":monitoring:window-sequence";
    }

    String gapKey() {
        return properties.getKeyPrefix() + ":adaptive:windows:gaps";
    }

    private void deleteMemberPayload(String member) {
        try {
            redisTemplate.delete(payloadKey(Long.parseLong(member)));
        } catch (NumberFormatException ignored) {
            // ignore malformed member during cleanup
        }
    }

    private Long firstSequence() {
        var values = redisTemplate.opsForZSet().range(queueKey(), 0, 0);
        if (values == null || values.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(values.iterator().next());
        } catch (NumberFormatException ex) {
            String bad = values.iterator().next();
            log.warn("Removing malformed completed window queue member '{}'", bad);
            redisTemplate.opsForZSet().remove(queueKey(), bad);
            return firstSequence();
        }
    }

    @Override
    @Scheduled(fixedDelayString = "${rate-limit.redis.fallback-recovery-interval:5s}",
            initialDelayString = "${rate-limit.redis.fallback-recovery-interval:5s}")
    public synchronized int drainFallbackToSharedStore() {
        return drainFallbackToRedis();
    }

    private int drainFallbackToRedis() {
        if (fallback.size() == 0) {
            return 0;
        }
        if (sequenceAllocator != null) {
            sequenceAllocator.reconcile();
        }
        int drained = 0;
        for (int i = 0; i < 16; i++) {
            TrafficMetricsDto buffered = fallback.peekFirst();
            if (buffered == null) {
                return drained;
            }
            try {
                String token = sequenceToken();
                String template = serializeForRecovery(buffered, token);
                String result = redisTemplate.execute(RECOVERY_PUBLISH_SCRIPT,
                        List.of(payloadKeyPrefix(), queueKey(), originKey(buffered.getWindowSequence()), sequenceKey()),
                        template, token, Long.toString(payloadTtl.toMillis()));
                parseRecoveryResult(result);
                fallback.removeFirst();
                drained++;
            } catch (RuntimeException | JsonProcessingException ex) {
                logFailure("drain fallback completed window " + buffered.getWindowSequence(), ex);
                return drained;
            }
        }
        return drained;
    }

    private String serializeForRecovery(TrafficMetricsDto window, String token) throws JsonProcessingException {
        ObjectNode node = objectMapper.valueToTree(window);
        node.put("windowSequence", token);
        return objectMapper.writeValueAsString(node).replace('"' + token + '"', token);
    }

    private static String sequenceToken() {
        return "__WINDOW_SEQUENCE__" + UUID.randomUUID().toString().replace("-", "") + "__";
    }

    private static long parseRecoveryResult(String result) {
        if (result == null) {
            throw new IllegalStateException("Recovery publish returned no result");
        }
        int separator = result.indexOf(':');
        if (separator < 0) {
            throw new IllegalStateException("Invalid recovery publish result: " + result);
        }
        return Long.parseLong(result.substring(separator + 1));
    }

    private void markGap(long sequence, String detail) {
        try {
            redisTemplate.opsForZSet().add(gapKey(), Long.toString(sequence), sequence);
            redisTemplate.opsForZSet().remove(queueKey(), Long.toString(sequence));
            redisTemplate.delete(payloadKey(sequence));
            logGap(sequence, detail);
        } catch (RuntimeException ex) {
            logFailure("record completed window gap " + sequence, ex);
        }
    }

    private void logGap(long sequence, String detail) {
        long now = System.currentTimeMillis();
        long intervalMillis = Math.max(1, properties.getFailureLogIntervalSeconds()) * 1000L;
        long previous = lastGapLogAt.get();
        if (now - previous >= intervalMillis && lastGapLogAt.compareAndSet(previous, now)) {
            log.warn("Completed window sequence {} is a GAP ({}). Queue entry moved to {} for observability; data cannot be reconstructed and must not be treated as processed evaluation",
                    sequence, detail, gapKey());
        }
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
