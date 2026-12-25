package com.example.ratelimiter.adaptive.store;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import com.example.ratelimiter.adaptive.AdaptiveEngineProperties;
import com.example.ratelimiter.adaptive.lock.FencingContext;
import com.example.ratelimiter.config.RedisRateLimitProperties;

/**
 * Redis-backed adaptive decision storage.
 *
 * <p>The shared snapshot is authoritative while Redis is reachable. Mutations
 * use a compare-and-set Lua script and an epoch fence so stale leaders cannot
 * overwrite newer decisions. The local snapshot is only a read-only outage
 * fallback and is never written back automatically.
 */
public class RedisAdaptiveLimitStore implements AdaptiveLimitStore {

    private static final Logger log = LoggerFactory.getLogger(RedisAdaptiveLimitStore.class);

    // Restores a missing key only when absent. Never overwrites an existing snapshot.
    // ARGV[2] expected watermark version; ARGV[3] "1" if confirmed snapshot, "0" if initial bootstrap.
    private static final DefaultRedisScript<String> RESTORE_IF_MISSING_SCRIPT = new DefaultRedisScript<>(
            "local raw = redis.call('GET', KEYS[1]) "
            + "if raw then return raw end "
            + "local watermark = redis.call('GET', KEYS[2]) "
            + "local expectedWm = tonumber(ARGV[2]) "
            + "local confirmed = ARGV[3] == '1' "
            + "if watermark then "
            + "  if expectedWm < 0 or tonumber(watermark) ~= expectedWm then return '' end "
            + "else "
            + "  if (not confirmed) and expectedWm >= 0 then return '' end "
            + "end "
            + "redis.call('SET', KEYS[1], ARGV[1]) "
            + "if watermark then redis.call('SET', KEYS[2], watermark) end "
            + "return ARGV[1]", String.class);

    // Atomic CAS with optional missing-key recovery. Recovery is allowed only when the
    // caller provides the expected snapshot (same version) that was previously observed
    // from Redis by this process. If key is missing: recreate expected snapshot, then CAS.
    // If key exists: normal CAS only. Never overwrites an existing non-matching snapshot.
    private static final DefaultRedisScript<String> CAS_RECOVER_MISSING_SCRIPT = new DefaultRedisScript<>(
            "local raw = redis.call('GET', KEYS[1]) "
            + "if not raw then "
            + "  if ARGV[8] == '1' then "
            + "    local watermark = redis.call('GET', KEYS[2]) "
            + "    local expectedWm = tonumber(ARGV[10]) "
            + "    local confirmed = ARGV[11] == '1' "
            + "    if watermark then "
            + "      if expectedWm < 0 or tonumber(watermark) ~= expectedWm then return '' end "
            + "    else "
            + "      if (not confirmed) and expectedWm >= 0 then return '' end "
            + "    end "
            + "    redis.call('SET', KEYS[1], ARGV[9]) "
            + "    raw = ARGV[9] "
            + "  else "
            + "    return '' "
            + "  end "
            + "end "
            + "local parts = {} "
            + "for part in string.gmatch(raw, '[^|]+') do parts[#parts + 1] = part end "
            + "local currentVersion = tonumber(parts[2]) or 0 "
            + "if currentVersion ~= tonumber(ARGV[1]) then return raw end "
            + "if tonumber(ARGV[3]) > 0 then "
            + "  local epoch = redis.call('GET', KEYS[3]) "
            + "  if not epoch or tonumber(epoch) ~= tonumber(ARGV[3]) then return raw end "
            + "end "
            + "local nextVersion = currentVersion + 1 "
            + "local result = ARGV[2] .. '|' .. nextVersion .. '|' .. ARGV[4] "
            + "  .. '|' .. ARGV[5] .. '|' .. ARGV[6] .. '|' .. ARGV[7] "
            + "redis.call('SET', KEYS[1], result) "
            + "local wm = redis.call('GET', KEYS[2]) "
            + "if (not wm) or tonumber(wm) < nextVersion then redis.call('SET', KEYS[2], tostring(nextVersion)) end "
            + "return result", String.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisRateLimitProperties properties;
    private final int minLimit;
    private final int maxLimit;
    private final int initialLimit;
    private final AtomicReference<LimitState> lastKnownState;
    private final AtomicLong lastFailureLogAt = new AtomicLong();
    private volatile boolean lastKnownStateConfirmed;

    public RedisAdaptiveLimitStore(StringRedisTemplate redisTemplate,
                                   RedisRateLimitProperties properties,
                                   AdaptiveEngineProperties engineProperties) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.properties = Objects.requireNonNull(properties, "properties");
        Objects.requireNonNull(engineProperties, "engineProperties");
        this.minLimit = engineProperties.getMinLimit();
        this.maxLimit = engineProperties.getMaxLimit();
        validateBounds(minLimit, maxLimit);
        this.initialLimit = clamp(engineProperties.getInitialLimit());
        this.lastKnownState = new AtomicReference<>(new LimitState(initialLimit, 0L));
    }

    @Override
    public LimitState getState() {
        try {
            String raw = redisTemplate.opsForValue().get(limitKey());
            if (raw == null) {
                LimitState local = lastKnownState.get();
                if (canRestoreMissingKeyOnRead(local)) {
                    String result = redisTemplate.execute(RESTORE_IF_MISSING_SCRIPT,
                            List.of(limitKey(), watermarkKey()),
                            format(local),
                            restoreWatermarkExpectation(local),
                            lastKnownStateConfirmed ? "1" : "0");
                    if (result != null && !result.isEmpty()) {
                        LimitState parsed = parse(result);
                        lastKnownState.set(parsed);
                        lastKnownStateConfirmed = true;
                        return parsed;
                    }
                } else {
                    logMissingKeyWithoutBootstrap(local);
                }
                return local;
            }
            LimitState parsed = parse(raw);
            lastKnownState.set(parsed);
            lastKnownStateConfirmed = true;
            return parsed;
        } catch (RuntimeException ex) {
            logFailure(ex);
            return lastKnownState.get();
        }
    }

    @Override
    public LimitState updateState(long expectedVersion, int proposedLimit) {
        return updateState(expectedVersion, getState().withValue(clamp(proposedLimit)),
                FencingContext.currentFence());
    }

    @Override
    public LimitState updateState(long expectedVersion, LimitState desired, long fence) {
        Objects.requireNonNull(desired, "desired");
        try {
            LimitState local = lastKnownState.get();
            boolean allowMissingRecovery = canRecoverMissingForUpdate(local, expectedVersion);
            String expectedSnapshot = format(local);
            String result = redisTemplate.execute(CAS_RECOVER_MISSING_SCRIPT,
                    List.of(limitKey(), watermarkKey(), epochKey()),
                    Long.toString(expectedVersion), Integer.toString(clamp(desired.value())),
                    Long.toString(fence),
                    Integer.toString(desired.consecutiveNormalWindows()),
                    Integer.toString(desired.consecutiveAnomalousWindows()),
                    Integer.toString(desired.consecutiveGrowthWindows()),
                    Long.toString(desired.lastProcessedWindowSequence()),
                    allowMissingRecovery ? "1" : "0",
                    expectedSnapshot,
                    restoreWatermarkExpectation(local),
                    lastKnownStateConfirmed ? "1" : "0");
            if (result == null || result.isEmpty()) {
                // Missing key and recovery not safe/possible; keep local snapshot.
                logMissingKeyWithoutBootstrap(local);
                return local;
            }
            LimitState state = parse(result);
            lastKnownState.set(state);
            lastKnownStateConfirmed = true;
            return state;
        } catch (RuntimeException ex) {
            logFailure(ex);
            return lastKnownState.get();
        }
    }

    String limitKey() {
        return properties.getKeyPrefix() + ":limit:current";
    }

    String epochKey() {
        return properties.getKeyPrefix() + ":adaptive:epoch";
    }

    String watermarkKey() {
        return properties.getKeyPrefix() + ":limit:version-watermark";
    }

    private LimitState parse(String raw) {
        if (raw == null || raw.isEmpty()) {
            return lastKnownState.get();
        }
        String[] parts = raw.split("\\|", -1);
        if (parts.length < 2) {
            log.warn("Invalid adaptive decision value '{}'; retaining local snapshot", raw);
            return lastKnownState.get();
        }
        try {
            int value = clamp(Integer.parseInt(parts[0]));
            long version = Long.parseLong(parts[1]);
            int normal = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
            int anomalous = parts.length > 3 ? Integer.parseInt(parts[3]) : 0;
            int growth = parts.length > 4 ? Integer.parseInt(parts[4]) : 0;
            long sequence = parts.length > 5 ? Long.parseLong(parts[5]) : Long.MIN_VALUE;
            return new LimitState(value, version, normal, anomalous, growth, sequence);
        } catch (NumberFormatException ex) {
            log.warn("Invalid adaptive decision value '{}'; retaining local snapshot", raw);
            return lastKnownState.get();
        }
    }

    private static String format(LimitState state) {
        return state.value() + "|" + state.version() + "|"
                + state.consecutiveNormalWindows() + "|"
                + state.consecutiveAnomalousWindows() + "|"
                + state.consecutiveGrowthWindows() + "|"
                + state.lastProcessedWindowSequence();
    }

    private int clamp(int value) {
        return Math.max(minLimit, Math.min(maxLimit, value));
    }

    private boolean canRestoreMissingKeyOnRead(LimitState local) {
        // Never restore from an unconfirmed local snapshot. Only a snapshot previously
        // observed from Redis (or successfully written) may be restored.
        if (!lastKnownStateConfirmed) {
            return false;
        }
        return canBootstrapMissingKey(local) || lastKnownStateConfirmed;
    }

    private boolean canRecoverMissingForUpdate(LimitState local, long expectedVersion) {
        if (local.version() != expectedVersion) {
            return false;
        }
        if (lastKnownStateConfirmed) {
            return true;
        }
        // Unconfirmed bootstrap is only safe for the initial default state.
        // The Lua watermark guard prevents recreating a stale default when a newer
        // authoritative version watermark exists.
        return canBootstrapMissingKey(local);
    }

    private String restoreWatermarkExpectation(LimitState local) {
        if (lastKnownStateConfirmed) {
            return Long.toString(local.version());
        }
        if (canBootstrapMissingKey(local)) {
            return "-1";
        }
        return Long.toString(local.version());
    }

    private boolean canBootstrapMissingKey(LimitState local) {
        return local.version() == 0L
                && local.value() == initialLimit
                && local.consecutiveNormalWindows() == 0
                && local.consecutiveAnomalousWindows() == 0
                && local.consecutiveGrowthWindows() == 0
                && local.lastProcessedWindowSequence() == Long.MIN_VALUE;
    }

    private void logMissingKeyWithoutBootstrap(LimitState local) {
        long now = System.currentTimeMillis();
        long intervalMillis = Math.max(1, properties.getFailureLogIntervalSeconds()) * 1000;
        long previous = lastFailureLogAt.get();
        if (now - previous >= intervalMillis && lastFailureLogAt.compareAndSet(previous, now)) {
            log.warn("Redis adaptive-limit key {} is missing but local state is not safely bootstrappable (limit={}, version={}, confirmed={}); retaining local snapshot without write-back",
                    limitKey(), local.value(), local.version(), lastKnownStateConfirmed);
        }
    }

    private void logFailure(RuntimeException ex) {
        long now = System.currentTimeMillis();
        long intervalMillis = Math.max(1, properties.getFailureLogIntervalSeconds()) * 1000;
        long previous = lastFailureLogAt.get();
        if (now - previous >= intervalMillis && lastFailureLogAt.compareAndSet(previous, now)) {
            log.warn("Redis adaptive-limit store unavailable; retaining last known limit {}: {}",
                    lastKnownState.get().value(), ex.toString());
        }
    }

    private static void validateBounds(int minLimit, int maxLimit) {
        if (minLimit < 1 || maxLimit < minLimit) {
            throw new IllegalArgumentException("Invalid adaptive limit bounds");
        }
    }
}
