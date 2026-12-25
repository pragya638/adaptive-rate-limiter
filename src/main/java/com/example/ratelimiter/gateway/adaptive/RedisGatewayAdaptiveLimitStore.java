package com.example.ratelimiter.gateway.adaptive;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import com.example.ratelimiter.config.RedisRateLimitProperties;

/**
 * Redis-backed gateway adaptive limit storage.
 *
 * <p>The shared Redis value is authoritative while Redis is reachable. A local
 * last-known snapshot is retained only for reads during an outage. Updates use a
 * compare-and-set Lua script so a stale scheduler cannot overwrite a newer
 * decision from another instance.
 */
public class RedisGatewayAdaptiveLimitStore implements GatewayAdaptiveLimitStore {

    private static final Logger log = LoggerFactory.getLogger(RedisGatewayAdaptiveLimitStore.class);

    private static final DefaultRedisScript<String> CAS_SCRIPT = new DefaultRedisScript<>(
            "local raw = redis.call('GET', KEYS[1]) "
            + "local value, currentVersion = 0, 0 "
            + "if raw then "
            + "  local parts = {} "
            + "  for part in string.gmatch(raw, '[^|]+') do parts[#parts + 1] = part end "
            + "  if #parts >= 2 then "
            + "    value = tonumber(parts[1]) "
            + "    currentVersion = tonumber(parts[2]) "
            + "  end "
            + "end "
            + "if currentVersion ~= tonumber(ARGV[1]) then return raw or '' end "
            + "local result = ARGV[2] .. '|' .. (currentVersion + 1) .. '|' "
            + "  .. ARGV[3] .. '|' .. ARGV[4] .. '|' .. ARGV[5] "
            + "redis.call('SET', KEYS[1], result) "
            + "return result", String.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisRateLimitProperties properties;
    private final ConcurrentHashMap<Long, GatewayAdaptiveLimitState> lastKnown = new ConcurrentHashMap<>();
    private final AtomicLong lastFailureLogAt = new AtomicLong();

    public RedisGatewayAdaptiveLimitStore(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.properties = Objects.requireNonNull(properties, "properties");
    }

    @Override
    public GatewayAdaptiveLimitState get(long targetId, int initialLimit, int minLimit, int maxLimit) {
        int initial = clamp(initialLimit, minLimit, maxLimit);
        GatewayAdaptiveLimitState fallback = lastKnown.computeIfAbsent(targetId,
                ignored -> new GatewayAdaptiveLimitState(initial, 0L));
        try {
            String raw = redisTemplate.opsForValue().get(key(targetId));
            if (raw == null) {
                GatewayAdaptiveLimitState initialised = new GatewayAdaptiveLimitState(initial, 0L);
                Boolean created = redisTemplate.opsForValue().setIfAbsent(key(targetId), format(initialised));
                if (Boolean.TRUE.equals(created)) {
                    lastKnown.put(targetId, initialised);
                    return initialised;
                }
                raw = redisTemplate.opsForValue().get(key(targetId));
                if (raw == null) {
                    return initialised;
                }
            }
            GatewayAdaptiveLimitState parsed = parse(targetId, raw, initial, minLimit, maxLimit);
            lastKnown.put(targetId, parsed);
            return parsed;
        } catch (RuntimeException ex) {
            logFailure(ex);
            return fallback;
        }
    }

    @Override
    public GatewayAdaptiveLimitState update(long targetId, long expectedVersion,
            GatewayAdaptiveLimitState desired, int minLimit, int maxLimit) {
        Objects.requireNonNull(desired, "desired");
        GatewayAdaptiveLimitState fallback = lastKnown.get(targetId);
        try {
            String result = redisTemplate.execute(CAS_SCRIPT, List.of(key(targetId)),
                    Long.toString(expectedVersion),
                    Integer.toString(clamp(desired.value(), minLimit, maxLimit)),
                    Integer.toString(Math.max(0, desired.consecutiveNormalWindows())),
                    Integer.toString(Math.max(0, desired.consecutiveGrowthWindows())),
                    Long.toString(desired.lastChangedEpochMillis()));
            GatewayAdaptiveLimitState parsed = parse(targetId, result, desired.value(), minLimit, maxLimit);
            lastKnown.put(targetId, parsed);
            return parsed;
        } catch (RuntimeException ex) {
            logFailure(ex);
            return fallback == null ? desired : fallback;
        }
    }

    @Override
    public void reset(long targetId) {
        lastKnown.remove(targetId);
        try {
            redisTemplate.delete(key(targetId));
        } catch (RuntimeException ex) {
            logFailure(ex);
        }
    }

    String key(long targetId) {
        return properties.getKeyPrefix() + ":gateway:adaptive:" + targetId;
    }

    private GatewayAdaptiveLimitState parse(long targetId, String raw, int fallbackValue,
            int minLimit, int maxLimit) {
        GatewayAdaptiveLimitState fallback = lastKnown.get(targetId);
        if (fallback == null && (raw == null || raw.isEmpty())) {
            fallback = new GatewayAdaptiveLimitState(clamp(fallbackValue, minLimit, maxLimit), 0L);
        }
        if (raw == null || raw.isEmpty()) {
            return fallback;
        }
        String[] parts = raw.split("\\|", -1);
        if (parts.length < 2) {
            return fallback == null
                    ? new GatewayAdaptiveLimitState(clamp(fallbackValue, minLimit, maxLimit), 0L)
                    : fallback;
        }
        try {
            int value = clamp(Integer.parseInt(parts[0]), minLimit, maxLimit);
            long version = Long.parseLong(parts[1]);
            int normal = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
            int growth = parts.length > 3 ? Integer.parseInt(parts[3]) : 0;
            long lastChanged = parts.length > 4 ? Long.parseLong(parts[4]) : 0L;
            return new GatewayAdaptiveLimitState(value, Math.max(0L, version),
                    Math.max(0, normal), Math.max(0, growth), Math.max(0L, lastChanged));
        } catch (NumberFormatException ex) {
            return fallback == null
                    ? new GatewayAdaptiveLimitState(clamp(fallbackValue, minLimit, maxLimit), 0L)
                    : fallback;
        }
    }

    private static String format(GatewayAdaptiveLimitState state) {
        return state.value() + "|" + state.version() + "|"
                + state.consecutiveNormalWindows() + "|"
                + state.consecutiveGrowthWindows() + "|"
                + state.lastChangedEpochMillis();
    }

    private static int clamp(int value, int minLimit, int maxLimit) {
        return Math.max(minLimit, Math.min(maxLimit, value));
    }

    private void logFailure(RuntimeException ex) {
        long now = System.currentTimeMillis();
        long intervalMillis = Math.max(1, properties.getFailureLogIntervalSeconds()) * 1000L;
        long previous = lastFailureLogAt.get();
        if (now - previous >= intervalMillis && lastFailureLogAt.compareAndSet(previous, now)) {
            log.warn("Redis gateway adaptive-limit store unavailable; retaining last known limits: {}",
                    ex.toString());
        }
    }
}
