package com.example.ratelimiter.monitoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.example.ratelimiter.config.RedisRateLimitProperties;
import com.example.ratelimiter.support.RedisTestServer;

class RedisMonitoringWindowSequenceAllocatorIntegrationTest {

    private static RedisTestServer server;
    private static RedisRateLimitProperties properties;
    private static Path stateDirectory;

    @BeforeAll
    static void startRedis() throws IOException {
        server = RedisTestServer.startOrNull();
        if (server == null) {
            return;
        }
        properties = new RedisRateLimitProperties();
        properties.setKeyPrefix(server.keyPrefix("rl-b1-sequence"));
        properties.setSequenceBlockSize(8);
        properties.setFailureLogIntervalSeconds(1);
        stateDirectory = Files.createTempDirectory("rl-b1-sequence-");
    }

    @AfterAll
    static void stopRedis() throws IOException {
        if (server != null) {
            server.close();
        }
        if (stateDirectory != null) {
            Files.walk(stateDirectory).sorted((a, b) -> b.getNameCount() - a.getNameCount())
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignored) {
                            // best-effort cleanup
                        }
                    });
        }
    }

    @BeforeEach
    void setUp() {
        Assumptions.assumeTrue(server != null, RedisTestServer.UNAVAILABLE_REASON);
        server.cleanNamespace();
    }

    @AfterEach
    void cleanNamespace() {
        if (server != null) {
            server.cleanNamespace();
        }
    }

    @Test
    void reservedBlocksKeepOutageSequencesDisjointAcrossInstances() {
        Path pathA = stateDirectory.resolve("instance-a.properties");
        Path pathB = stateDirectory.resolve("instance-b.properties");

        RedisMonitoringWindowSequenceAllocator healthyA =
                new RedisMonitoringWindowSequenceAllocator(server.template(), properties, pathA);
        RedisMonitoringWindowSequenceAllocator healthyB =
                new RedisMonitoringWindowSequenceAllocator(server.template(), properties, pathB);
        healthyA.initializeFromLastProcessed(0L);
        healthyB.initializeFromLastProcessed(0L);

        RedisMonitoringWindowSequenceAllocator outageA =
                new RedisMonitoringWindowSequenceAllocator(badTemplate(), properties, pathA);
        RedisMonitoringWindowSequenceAllocator outageB =
                new RedisMonitoringWindowSequenceAllocator(badTemplate(), properties, pathB);
        outageA.initializeFromLastProcessed(0L);
        outageB.initializeFromLastProcessed(0L);

        Set<Long> sequencesA = new HashSet<>();
        Set<Long> sequencesB = new HashSet<>();
        for (int i = 0; i < 8; i++) {
            sequencesA.add(outageA.nextSequence());
            sequencesB.add(outageB.nextSequence());
        }
        assertThat(sequencesA).hasSize(8);
        assertThat(sequencesB).hasSize(8);
        assertThat(sequencesA).doesNotContainAnyElementsOf(sequencesB);

        assertThatThrownBy(outageA::nextSequence)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No safe window sequence available");
    }

    @Test
    void reconcileAdvancesSharedCounterPastThePersistedLocalBlock() {
        Path path = stateDirectory.resolve("reconcile.properties");
        RedisMonitoringWindowSequenceAllocator healthy =
                new RedisMonitoringWindowSequenceAllocator(server.template(), properties, path);
        healthy.initializeFromLastProcessed(0L);

        RedisMonitoringWindowSequenceAllocator outage =
                new RedisMonitoringWindowSequenceAllocator(badTemplate(), properties, path);
        outage.initializeFromLastProcessed(0L);
        long localSequence = outage.nextSequence();

        RedisMonitoringWindowSequenceAllocator recovered =
                new RedisMonitoringWindowSequenceAllocator(server.template(), properties, path);
        recovered.initializeFromLastProcessed(0L);
        recovered.reconcile();

        Long counter = Long.parseLong(server.template().opsForValue().get(healthy.sequenceKey()));
        assertThat(counter).isGreaterThan(localSequence);
        assertThat(recovered.nextSequence()).isGreaterThan(counter);
    }

    private static StringRedisTemplate badTemplate() {
        LettuceConnectionFactory factory = new LettuceConnectionFactory("127.0.0.1", 1);
        factory.setTimeout(200);
        factory.afterPropertiesSet();
        StringRedisTemplate template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        return template;
    }
}
