package com.example.ratelimiter.support;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * Starts Redis for integration tests using ONLY disposable or explicitly
 * dedicated infrastructure.
 *
 * <p>Selection order:
 * <ol>
 *   <li>Testcontainers (preferred; a fresh container is created per JVM), or</li>
 *   <li>an external Redis that is explicitly opted in via
 *       {@code -Dredis.test.external=true} or {@code REDIS_TEST_EXTERNAL=true};
 *       host/port come from {@code redis.host}/{@code redis.port} or
 *       {@code REDIS_HOST}/{@code REDIS_PORT}, otherwise {@code localhost:6379},
 *       or</li>
 *   <li>return {@code null} so the test skips with a clear message.</li>
 * </ol>
 *
 * <p>This helper never calls FLUSHDB/FLUSHALL. All keys created by a test run
 * live under a unique UUID namespace, and cleanup deletes only keys under
 * that namespace.
 */
public final class RedisTestServer implements AutoCloseable {

    public static final String UNAVAILABLE_REASON =
            "Redis integration tests skipped: no disposable Redis is available. "
                    + "Start Docker Desktop, or explicitly opt in to a dedicated external Redis "
                    + "with -Dredis.test.external=true / REDIS_TEST_EXTERNAL=true.";

    private static final Logger log = LoggerFactory.getLogger(RedisTestServer.class);
    private static final String NAMESPACE = "it-" + UUID.randomUUID();

    private final GenericContainer<?> container;
    private final String host;
    private final int port;
    private final LettuceConnectionFactory connectionFactory;
    private final StringRedisTemplate template;

    private RedisTestServer(GenericContainer<?> container, String host, int port) {
        this.container = container;
        this.host = host;
        this.port = port;
        this.connectionFactory = new LettuceConnectionFactory(host, port);
        this.connectionFactory.afterPropertiesSet();
        this.template = new StringRedisTemplate(connectionFactory);
        this.template.afterPropertiesSet();
    }

    public static RedisTestServer startOrNull() {
        if (isDockerAvailable()) {
            try {
                GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                        .withExposedPorts(6379)
                        .waitingFor(Wait.forListeningPort()
                                .withStartupTimeout(Duration.ofSeconds(90)));
                container.start();
                log.info("Started disposable Redis test container on {}:{}", container.getHost(),
                        container.getMappedPort(6379));
                return new RedisTestServer(container, container.getHost(), container.getMappedPort(6379));
            } catch (RuntimeException ex) {
                log.warn("Could not start Redis test container; external Redis is not used unless opted in", ex);
            }
        }

        if (!isExternalOptIn()) {
            log.info("No disposable Redis and no external-Redis opt-in; integration tests will be skipped");
            return null;
        }

        String host = System.getProperty("redis.host",
                System.getenv().getOrDefault("REDIS_HOST", "localhost"));
        int port = Integer.parseInt(System.getProperty("redis.port",
                System.getenv().getOrDefault("REDIS_PORT", "6379")));

        if (canConnect(host, port)) {
            log.warn("Using explicitly opted-in external Redis at {}:{}. "
                    + "Only keys under the unique namespace '{}' will be touched.", host, port, NAMESPACE);
            return new RedisTestServer(null, host, port);
        }

        log.info("No Redis available at {}:{}; integration tests will be skipped", host, port);
        return null;
    }

    public StringRedisTemplate template() {
        return template;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public String namespace() {
        return NAMESPACE;
    }

    public String keyPrefix(String name) {
        return NAMESPACE + ":" + name;
    }

    /**
     * Deletes only keys under this run's unique namespace. Never flushes the DB.
     */
    public void cleanNamespace() {
        RedisConnectionFactory factory = template.getConnectionFactory();
        try (RedisConnection connection = factory.getConnection()) {
            List<byte[]> keys = new ArrayList<>();
            Cursor<byte[]> cursor = connection.keyCommands().scan(
                    ScanOptions.scanOptions().match(NAMESPACE + ":*").count(100).build());
            try {
                while (cursor.hasNext()) {
                    keys.add(cursor.next());
                }
            } finally {
                cursor.close();
            }
            if (!keys.isEmpty()) {
                connection.keyCommands().del(keys.toArray(new byte[0][]));
            }
        }
    }

    @Override
    public void close() {
        try {
            connectionFactory.destroy();
        } finally {
            if (container != null) {
                container.stop();
            }
        }
    }

    private static boolean isExternalOptIn() {
        return Boolean.parseBoolean(System.getProperty("redis.test.external",
                System.getenv().getOrDefault("REDIS_TEST_EXTERNAL", "false")));
    }

    private static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (RuntimeException ex) {
            log.debug("Docker is not available: {}", ex.toString());
            return false;
        }
    }

    private static boolean canConnect(String host, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 500);
            return true;
        } catch (IOException ex) {
            return false;
        }
    }
}
