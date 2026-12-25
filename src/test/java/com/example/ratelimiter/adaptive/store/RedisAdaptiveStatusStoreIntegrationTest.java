package com.example.ratelimiter.adaptive.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.ratelimiter.adaptive.AdaptiveIntegrationProperties;
import com.example.ratelimiter.adaptive.lock.FencingContext;
import com.example.ratelimiter.adaptive.lock.RedisAdaptiveEvaluationLock;
import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.example.ratelimiter.support.RedisTestServer;
import com.fasterxml.jackson.databind.ObjectMapper;

class RedisAdaptiveStatusStoreIntegrationTest {

    private static RedisTestServer server;
    private static RedisRateLimitProperties properties;
    private static ObjectMapper objectMapper;

    private AdaptiveStatusStore storeA;
    private AdaptiveStatusStore storeB;
    private final List<RedisAdaptiveEvaluationLock> locks = new ArrayList<>();

    @BeforeAll
    static void startRedis() {
        server = RedisTestServer.startOrNull();
        if (server == null) {
            return;
        }
        properties = new RedisRateLimitProperties();
        properties.setKeyPrefix(server.keyPrefix("rl-b2-status"));
        properties.setFailureLogIntervalSeconds(1);
        objectMapper = new ObjectMapper().findAndRegisterModules();
    }

    @AfterAll
    static void stopRedis() {
        if (server != null) {
            server.close();
        }
    }

    @BeforeEach
    void setUp() {
        Assumptions.assumeTrue(server != null, RedisTestServer.UNAVAILABLE_REASON);
        server.cleanNamespace();
        storeA = new RedisAdaptiveStatusStore(server.template(), properties, objectMapper);
        storeB = new RedisAdaptiveStatusStore(server.template(), properties, objectMapper);
    }

    @AfterEach
    void releaseLocks() {
        for (RedisAdaptiveEvaluationLock lock : locks) {
            lock.release();
        }
        locks.clear();
        FencingContext.clear();
    }

    @Test
    void sharedStatusIsVisibleAcrossInstancesWithAllRequiredMetadata() {
        RedisAdaptiveEvaluationLock leader = acquireLock();
        AdaptiveStatusSnapshot published = snapshot(leader.fence(), 7, 80, "instance-a");

        assertThat(storeA.publishIfNewer(published)).isTrue();
        AdaptiveStatusStore.Read read = storeB.read();

        assertThat(read.source()).isEqualTo(AdaptiveStatusStore.Source.REDIS_SHARED);
        assertThat(read.snapshot()).contains(published);
        assertThat(read.snapshot()).get().satisfies(snapshot -> {
            assertThat(snapshot.publishedAt()).isNotNull();
            assertThat(snapshot.evaluatorInstanceId()).isEqualTo("instance-a");
            assertThat(snapshot.leaderFence()).isEqualTo(leader.fence());
            assertThat(snapshot.windowSequence()).isEqualTo(7L);
            assertThat(snapshot.currentLimit()).isEqualTo(80);
            assertThat(snapshot.lastDecision()).isNotNull();
            assertThat(snapshot.latestAnomaly()).isNotNull();
            assertThat(snapshot.latestTraffic()).isNotNull();
            assertThat(snapshot.latestFeatureVector()).isNotNull();
        });
    }

    @Test
    void olderSequenceNeverOverwritesNewerSequence() {
        RedisAdaptiveEvaluationLock leader = acquireLock();
        assertThat(storeA.publishIfNewer(snapshot(leader.fence(), 10, 70, "old"))).isTrue();

        assertThat(storeA.publishIfNewer(snapshot(leader.fence(), 5, 90, "stale"))).isFalse();

        assertThat(storeB.get()).contains(snapshot(leader.fence(), 10, 70, "old"));
    }

    @Test
    void lowerFenceNeverOverwritesNewerFence() {
        RedisAdaptiveEvaluationLock currentLeader = acquireLock();
        assertThat(storeA.publishIfNewer(snapshot(currentLeader.fence(), 1, 60, "current"))).isTrue();
        long staleFence = currentLeader.fence() - 1;
        server.template().opsForValue().set(properties.getKeyPrefix() + ":adaptive:epoch",
                Long.toString(staleFence));
        server.template().opsForValue().set(properties.getKeyPrefix() + ":adaptive:lock",
                staleFence + ":stale-token");

        assertThat(storeA.publishIfNewer(snapshot(staleFence, 99, 10, "stale"))).isFalse();

        assertThat(storeB.get()).contains(snapshot(currentLeader.fence(), 1, 60, "current"));
    }

    @Test
    void staleLeaderCannotPublishSharedStatus() {
        RedisAdaptiveEvaluationLock oldLeader = acquireLock();
        long staleFence = oldLeader.fence();
        oldLeader.release();
        locks.remove(oldLeader);
        RedisAdaptiveEvaluationLock newLeader = acquireLock();
        AdaptiveStatusSnapshot current = snapshot(newLeader.fence(), 1, 50, "new");
        assertThat(storeA.publishIfNewer(current)).isTrue();

        assertThat(storeB.publishIfNewer(snapshot(staleFence, 2, 10, "old"))).isFalse();

        assertThat(storeA.get()).contains(current);
    }

    @Test
    void duplicatePublicationIsIdempotent() {
        RedisAdaptiveEvaluationLock leader = acquireLock();
        AdaptiveStatusSnapshot candidate = snapshot(leader.fence(), 4, 75, "instance-a");
        assertThat(storeA.publishIfNewer(candidate)).isTrue();

        assertThat(storeB.publishIfNewer(candidate)).isFalse();

        assertThat(storeA.get()).contains(candidate);
    }

    @Test
    void malformedSharedStatusCanBeReplacedByValidSnapshot() {
        RedisAdaptiveEvaluationLock leader = acquireLock();
        server.template().opsForValue().set(properties.getKeyPrefix() + ":adaptive:status", "{broken");
        AdaptiveStatusSnapshot candidate = snapshot(leader.fence(), 1, 75, "instance-a");

        assertThat(storeA.publishIfNewer(candidate)).isTrue();

        assertThat(storeB.get()).contains(candidate);
    }

    @Test
    void redisOutageUsesCheckedLocalFallbackAndDoesNotWriteItBackAfterRecovery() {
        AdaptiveStatusStore fallback = new InMemoryAdaptiveStatusStore();
        RedisAdaptiveStatusStore offline = new RedisAdaptiveStatusStore(
                brokenTemplate(), properties, objectMapper, fallback);
        AdaptiveStatusSnapshot localCandidate = snapshot(9, 12, 60, "fallback");
        assertThat(offline.publishIfNewer(localCandidate)).isFalse();

        AdaptiveStatusStore.Read fallbackRead = offline.read();
        assertThat(fallbackRead.source()).isEqualTo(AdaptiveStatusStore.Source.LOCAL_FALLBACK);
        assertThat(fallbackRead.snapshot()).contains(localCandidate);

        RedisAdaptiveStatusStore recovered = new RedisAdaptiveStatusStore(
                server.template(), properties, objectMapper, fallback);
        AdaptiveStatusStore.Read recoveredRead = recovered.read();
        assertThat(recoveredRead.source()).isEqualTo(AdaptiveStatusStore.Source.REDIS_SHARED);
        assertThat(recoveredRead.snapshot()).isEmpty();
        assertThat(server.template().hasKey(properties.getKeyPrefix() + ":adaptive:status")).isFalse();
    }

    private RedisAdaptiveEvaluationLock acquireLock() {
        AdaptiveIntegrationProperties integrationProperties = new AdaptiveIntegrationProperties();
        integrationProperties.setEvaluationLockTtlSeconds(30);
        RedisAdaptiveEvaluationLock lock = new RedisAdaptiveEvaluationLock(
                server.template(), properties, integrationProperties);
        assertThat(lock.tryAcquire()).isTrue();
        locks.add(lock);
        return lock;
    }

    private static AdaptiveStatusSnapshot snapshot(long fence, long sequence, int limit, String instanceId) {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        return new AdaptiveStatusSnapshot(
                AdaptiveStatusSnapshot.SCHEMA_VERSION,
                now,
                instanceId,
                fence,
                sequence,
                now,
                now,
                limit,
                new AdaptiveStatusSnapshot.DecisionSnapshot("DECREASE_LIMIT", 100, limit,
                        "ANOMALY_DETECTED", "test", now),
                new AdaptiveStatusSnapshot.AnomalySnapshot(true, true, 0.8, "anomaly", "IsolationForest"),
                new AdaptiveStatusSnapshot.TrafficSnapshot(sequence, now.minusSeconds(30), now, 30.0,
                        100L, 90L, 10L, 0.1, 2.0, 2.5),
                new AdaptiveStatusSnapshot.FeatureVectorSnapshot(2.0, 0.1, 1.0, 100L));
    }

    private static org.springframework.data.redis.core.StringRedisTemplate brokenTemplate() {
        org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory factory =
                new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory("127.0.0.1", 1);
        factory.setTimeout(200);
        factory.afterPropertiesSet();
        org.springframework.data.redis.core.StringRedisTemplate template =
                new org.springframework.data.redis.core.StringRedisTemplate(factory);
        template.afterPropertiesSet();
        return template;
    }
}
