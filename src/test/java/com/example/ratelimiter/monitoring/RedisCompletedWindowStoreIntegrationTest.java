package com.example.ratelimiter.monitoring;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.example.ratelimiter.support.RedisTestServer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

class RedisCompletedWindowStoreIntegrationTest {

    private static RedisTestServer server;
    private static ObjectMapper objectMapper;

    @BeforeAll
    static void startRedis() {
        server = RedisTestServer.startOrNull();
        objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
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
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.cleanNamespace();
        }
    }

    @Test
    void sharedQueuePublishingFromTwoIndependentInstances() {
        RedisCompletedWindowStore storeA = newStore("a");
        RedisCompletedWindowStore storeB = newStore("b");

        storeA.publish(window(1, 10));
        storeB.publish(window(2, 20));

        assertThat(storeA.size()).isEqualTo(2);
        assertThat(storeB.peekFirst().getWindowSequence()).isEqualTo(1);
        assertThat(storeB.peekFirst().getWindowRequestCount()).isEqualTo(10);

        storeB.ack(storeB.peekFirst(), () -> true);
        TrafficMetricsDto second = storeA.peekFirst();
        assertThat(second.getWindowSequence()).isEqualTo(2);
        assertThat(second.getWindowRequestCount()).isEqualTo(20);
    }

    @Test
    void idempotentDuplicatePublishingDoesNotOverwritePayload() {
        RedisCompletedWindowStore store = newStore("dup");
        TrafficMetricsDto original = window(7, 100);
        TrafficMetricsDto duplicateDifferentPayload = window(7, 999);

        store.publish(original);
        store.publish(duplicateDifferentPayload);

        assertThat(store.size()).isEqualTo(1);
        TrafficMetricsDto peeked = store.peekFirst();
        assertThat(peeked.getWindowSequence()).isEqualTo(7);
        assertThat(peeked.getWindowRequestCount()).isEqualTo(100);
        assertThat(store.missingPayloadSequences()).isEmpty();
    }

    @Test
    void leaderProcessesAnotherInstanceWindow() {
        RedisCompletedWindowStore producer = newStore("producer");
        RedisCompletedWindowStore leader = newStore("leader");
        producer.publish(window(5, 55));

        TrafficMetricsDto polled = leader.peekFirst();
        assertThat(polled.getWindowSequence()).isEqualTo(5);
        assertThat(leader.ack(polled, () -> true)).isTrue();
        assertThat(leader.peekFirst()).isNull();
        assertThat(producer.size()).isEqualTo(0);
    }

    @Test
    void crashBeforeAckRecoveryWindowRemainsForNextLeader() {
        RedisCompletedWindowStore crashedLeader = newStore("crashed");
        RedisCompletedWindowStore recoveredLeader = newStore("recovered");
        crashedLeader.publish(window(11, 1));

        TrafficMetricsDto beforeCrash = crashedLeader.peekFirst();
        assertThat(beforeCrash.getWindowSequence()).isEqualTo(11);
        // simulate crash before ack: no ack call

        TrafficMetricsDto afterRecovery = recoveredLeader.peekFirst();
        assertThat(afterRecovery.getWindowSequence()).isEqualTo(11);
        assertThat(recoveredLeader.ack(afterRecovery, () -> true)).isTrue();
        assertThat(recoveredLeader.peekFirst()).isNull();
    }

    @Test
    void missingPayloadIsRecordedAsObservableGapAndDoesNotBlockQueue() {
        RedisCompletedWindowStore store = newStore("gap");
        store.publish(window(1, 1));
        store.publish(window(2, 2));

        server.template().delete(store.payloadKey(1));

        TrafficMetricsDto next = store.peekFirst();
        assertThat(next.getWindowSequence()).isEqualTo(2);
        assertThat(store.missingPayloadSequences()).contains(1L);
        assertThat(store.ack(next, () -> true)).isTrue();
        assertThat(store.peekFirst()).isNull();
        assertThat(store.missingPayloadSequences()).contains(1L);
    }

    @Test
    void corruptPayloadIsRecordedAsObservableGap() {
        RedisCompletedWindowStore store = newStore("corrupt");
        store.publish(window(3, 3));
        server.template().opsForValue().set(store.payloadKey(3), "{not-json");

        assertThat(store.peekFirst()).isNull();
        assertThat(store.missingPayloadSequences()).contains(3L);
    }

    @Test
    void leaderLeaseExpiryDuringProcessingPreventsAck() {
        RedisCompletedWindowStore store = newStore("lease");
        store.publish(window(9, 9));

        TrafficMetricsDto window = store.peekFirst();
        AtomicBoolean valid = new AtomicBoolean(true);
        valid.set(false);

        assertThat(store.ack(window, valid::get)).isFalse();
        assertThat(store.peekFirst()).isNotNull();
        assertThat(store.peekFirst().getWindowSequence()).isEqualTo(9);
    }

    @Test
    void redisOutageBuffersLocallyAndRepublishesAfterRecovery() {
        RedisRateLimitProperties properties = props("recovery");
        InMemoryCompletedWindowStore fallback = new InMemoryCompletedWindowStore();
        RedisCompletedWindowStore unavailable = new RedisCompletedWindowStore(
                badTemplate(), properties, objectMapper,
                RedisCompletedWindowStore.DEFAULT_PAYLOAD_TTL, fallback, null);

        unavailable.publish(window(20, 20));
        assertThat(unavailable.size()).isEqualTo(1);

        RedisCompletedWindowStore recovered = new RedisCompletedWindowStore(
                server.template(), properties, objectMapper,
                RedisCompletedWindowStore.DEFAULT_PAYLOAD_TTL, fallback, null);
        int drained = recovered.drainFallbackToSharedStore();
        assertThat(drained).isEqualTo(1);
        TrafficMetricsDto recoveredWindow = recovered.peekFirst();
        assertThat(recoveredWindow).isNotNull();
        assertThat(recoveredWindow.getWindowRequestCount()).isEqualTo(20);
        assertThat(recoveredWindow.getWindowSequence()).isNotEqualTo(20L);

        assertThat(recovered.drainFallbackToSharedStore()).isZero();
        assertThat(recovered.size()).isEqualTo(1);
        assertThat(recovered.peekFirst().getWindowRequestCount()).isEqualTo(20);
    }

    @Test
    void orderingAndDeduplicationAcrossInstances() {
        RedisCompletedWindowStore a = newStore("order-a");
        RedisCompletedWindowStore b = newStore("order-b");

        b.publish(window(2, 2));
        a.publish(window(1, 1));
        b.publish(window(2, 222));
        a.publish(window(3, 3));

        assertThat(a.peekFirst().getWindowSequence()).isEqualTo(1);
        a.ack(a.peekFirst(), () -> true);
        assertThat(b.peekFirst().getWindowSequence()).isEqualTo(2);
        assertThat(b.peekFirst().getWindowRequestCount()).isEqualTo(2);
        b.ack(b.peekFirst(), () -> true);
        assertThat(a.peekFirst().getWindowSequence()).isEqualTo(3);
    }

    private RedisCompletedWindowStore newStore(String name) {
        return new RedisCompletedWindowStore(server.template(), props("queue"), objectMapper);
    }

    private RedisRateLimitProperties props(String name) {
        RedisRateLimitProperties properties = new RedisRateLimitProperties();
        properties.setKeyPrefix(server.keyPrefix("rl-b1-" + name));
        properties.setFailureLogIntervalSeconds(1);
        return properties;
    }

    private static TrafficMetricsDto window(long sequence, long requestCount) {
        Instant end = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(sequence);
        return new TrafficMetricsDto(
                requestCount, requestCount, 0L, 0.0, 1.0 * requestCount, 1.0 * requestCount,
                end, requestCount, requestCount, 0L, 0.0,
                sequence, end.minusSeconds(10), end, 10.0);
    }

    private static StringRedisTemplate badTemplate() {
        org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory factory =
                new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory("127.0.0.1", 1);
        factory.setTimeout(200);
        factory.afterPropertiesSet();
        StringRedisTemplate template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        return template;
    }
}
