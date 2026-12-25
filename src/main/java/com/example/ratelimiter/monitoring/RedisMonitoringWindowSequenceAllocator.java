package com.example.ratelimiter.monitoring;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import com.example.ratelimiter.config.RedisRateLimitProperties;

/**
 * Sequence allocator that reserves disjoint blocks in Redis and persists the
 * current block locally.
 *
 * <p>Normal operation allocates one sequence at a time from Redis. When Redis
 * is unavailable, an instance may only use sequences from its own persisted
 * reserved block. Those local sequences are never published to the shared
 * queue as-is: recovery renumbers them with a fresh Redis sequence. If the
 * reserved block is exhausted, allocation fails closed: local monotonicity
 * alone is never treated as global uniqueness. Once Redis is reachable again,
 * {@link #reconcile()} advances the shared counter beyond the local block so
 * future reservations cannot overlap it.
 */
public class RedisMonitoringWindowSequenceAllocator implements MonitoringWindowSequenceAllocator {

    private static final Logger log = LoggerFactory.getLogger(RedisMonitoringWindowSequenceAllocator.class);

    private static final DefaultRedisScript<Long> RESERVE_SCRIPT = new DefaultRedisScript<>(
            "local current = redis.call('GET', KEYS[1]) "
            + "local floor = tonumber(ARGV[1]) "
            + "if (not current) or (tonumber(current) < floor) then "
            + "  redis.call('SET', KEYS[1], ARGV[1]) "
            + "end "
            + "return redis.call('INCRBY', KEYS[1], ARGV[2])",
            Long.class);

    private static final DefaultRedisScript<Long> NEXT_SCRIPT = new DefaultRedisScript<>(
            "local current = redis.call('GET', KEYS[1]) "
            + "local floor = tonumber(ARGV[1]) "
            + "if (not current) or (tonumber(current) < floor) then "
            + "  redis.call('SET', KEYS[1], ARGV[1]) "
            + "end "
            + "return redis.call('INCR', KEYS[1])",
            Long.class);

    private static final DefaultRedisScript<Long> RECONCILE_SCRIPT = new DefaultRedisScript<>(
            "local current = redis.call('GET', KEYS[1]) "
            + "local floor = tonumber(ARGV[1]) "
            + "if (not current) or (tonumber(current) < floor) then "
            + "  redis.call('SET', KEYS[1], ARGV[1]) "
            + "end "
            + "return redis.call('GET', KEYS[1])",
            Long.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisRateLimitProperties properties;
    private final Path statePath;
    private final int blockSize;
    private final AtomicLong lastFailureLogAt = new AtomicLong();

    private LocalState state;
    private boolean stateLoaded;

    public RedisMonitoringWindowSequenceAllocator(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties) {
        this(redisTemplate, properties, resolveStatePath(properties));
    }

    public RedisMonitoringWindowSequenceAllocator(StringRedisTemplate redisTemplate,
            RedisRateLimitProperties properties, Path statePath) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.statePath = Objects.requireNonNull(statePath, "statePath");
        int configuredBlockSize = properties.getSequenceBlockSize();
        this.blockSize = configuredBlockSize < 1 ? 1 : configuredBlockSize;
    }

    @Override
    public synchronized void initializeFromLastProcessed(long lastProcessedWindowSequence) {
        long floor = Math.max(0L, lastProcessedWindowSequence);
        ensureStateLoaded();
        reconcileTo(state == null ? floor : Math.max(floor, state.blockEnd()));
        if (state == null || state.exhausted()) {
            reserveBlock(floor);
        }
    }

    @Override
    public synchronized long nextSequence() {
        ensureStateLoaded();
        try {
            Long sequence = redisTemplate.execute(NEXT_SCRIPT, List.of(sequenceKey()), "0");
            if (sequence == null) {
                throw new IllegalStateException("Redis sequence allocator returned null");
            }
            return sequence;
        } catch (RuntimeException ex) {
            logFailure("allocate window sequence", ex);
        }
        if (state == null || state.exhausted()) {
            throw new IllegalStateException(
                    "No safe window sequence available: Redis is unavailable and this instance has no unused reserved sequence block. "
                    + "Configure rate-limit.redis.sequence-state-path so the block survives restarts.");
        }
        long sequence = state.next();
        persist(state.advanced());
        log.warn("Using reserved local window sequence {} during Redis outage; it will be renumbered before shared publication",
                sequence);
        return sequence;
    }

    @Override
    public synchronized void reconcile() {
        ensureStateLoaded();
        if (state == null) {
            return;
        }
        reconcileTo(state.blockEnd());
        if (state.exhausted()) {
            reserveBlock(state.blockEnd());
        }
    }

    String sequenceKey() {
        return properties.getKeyPrefix() + ":monitoring:window-sequence";
    }

    Path statePath() {
        return statePath;
    }

    private void ensureStateLoaded() {
        if (stateLoaded) {
            return;
        }
        stateLoaded = true;
        state = readState();
    }

    private LocalState readState() {
        if (!Files.exists(statePath)) {
            return null;
        }
        Properties stored = new Properties();
        try (InputStream in = Files.newInputStream(statePath)) {
            stored.load(in);
            long next = Long.parseLong(stored.getProperty("next"));
            long blockEnd = Long.parseLong(stored.getProperty("blockEnd"));
            if (next < 1L || blockEnd < next) {
                throw new NumberFormatException("invalid reserved block bounds");
            }
            return new LocalState(next, blockEnd);
        } catch (IOException | NumberFormatException ex) {
            log.warn("Ignoring invalid local sequence state at {}; the instance will reserve a fresh block from Redis: {}",
                    statePath, ex.toString());
            return null;
        }
    }

    private void persist(LocalState updated) {
        Properties stored = new Properties();
        stored.setProperty("next", Long.toString(updated.next()));
        stored.setProperty("blockEnd", Long.toString(updated.blockEnd()));
        Path parent = statePath.toAbsolutePath().getParent();
        try {
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path temporary = Files.createTempFile(parent == null ? Paths.get(".") : parent,
                    "window-sequence-", ".tmp");
            try (OutputStream out = Files.newOutputStream(temporary)) {
                stored.store(out, "Reserved monitoring window sequence block");
            }
            try {
                Files.move(temporary, statePath, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException ex) {
                Files.move(temporary, statePath, StandardCopyOption.REPLACE_EXISTING);
            }
            state = updated;
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to persist reserved sequence state to " + statePath, ex);
        }
    }

    private void reserveBlock(long floor) {
        try {
            Long blockEnd = redisTemplate.execute(RESERVE_SCRIPT, List.of(sequenceKey()),
                    Long.toString(floor), Integer.toString(blockSize));
            if (blockEnd == null) {
                throw new IllegalStateException("Redis sequence reservation returned null");
            }
            persist(new LocalState(blockEnd - blockSize + 1L, blockEnd + 1L));
        } catch (RuntimeException ex) {
            logFailure("reserve window sequence block", ex);
        }
    }

    private void reconcileTo(long floor) {
        try {
            redisTemplate.execute(RECONCILE_SCRIPT, List.of(sequenceKey()), Long.toString(floor));
        } catch (RuntimeException ex) {
            logFailure("reconcile window sequence counter", ex);
        }
    }

    private void logFailure(String action, RuntimeException ex) {
        long now = System.currentTimeMillis();
        long intervalMillis = Math.max(1, properties.getFailureLogIntervalSeconds()) * 1000L;
        long previous = lastFailureLogAt.get();
        if (now - previous >= intervalMillis && lastFailureLogAt.compareAndSet(previous, now)) {
            log.warn("Redis unavailable while trying to {}: {}", action, ex.toString());
        }
    }

    private static Path resolveStatePath(RedisRateLimitProperties properties) {
        String configured = properties.getSequenceStatePath();
        if (configured != null && !configured.isBlank()) {
            return Paths.get(configured);
        }
        String safePrefix = properties.getKeyPrefix().replaceAll("[^A-Za-z0-9_.-]", "_");
        String fileName = "adaptive-rate-limiter-sequence-" + safePrefix + "-" + UUID.randomUUID() + ".properties";
        return Paths.get(System.getProperty("java.io.tmpdir"), fileName);
    }

    private record LocalState(long next, long blockEnd) {

        boolean exhausted() {
            return next >= blockEnd;
        }

        LocalState advanced() {
            return new LocalState(next + 1L, blockEnd);
        }
    }
}
