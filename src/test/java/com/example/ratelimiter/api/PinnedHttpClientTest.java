package com.example.ratelimiter.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.example.ratelimiter.api.PinnedHttpClient.PinnedResponse;
import com.example.ratelimiter.api.SsrfGuard.ResolvedTarget;
import com.sun.net.httpserver.HttpServer;

class PinnedHttpClientTest {

    @Test
    void keepsOriginalHostHeaderWhileConnectingToValidatedAddress() throws Exception {
        AtomicReference<String> observedHost = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/pin", exchange -> {
            observedHost.set(exchange.getRequestHeaders().getFirst("Host"));
            byte[] payload = "pinned".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(payload);
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            SsrfGuard guard = new SsrfGuard(true);
            ResolvedTarget target = guard.resolve(URI.create("http://localhost:" + port + "/pin"));

            PinnedResponse response = new PinnedHttpClient().send(
                    target,
                    TargetMethod.GET,
                    Map.of(),
                    new byte[0],
                    Duration.ofSeconds(2),
                    Duration.ofSeconds(2),
                    1024);

            assertThat(response.status()).isEqualTo(200);
            assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("pinned");
            assertThat(observedHost.get()).isEqualTo("localhost:" + port);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void doesNotForwardAcceptEncodingHeader() throws Exception {
        AtomicReference<String> observedAcceptEncoding = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/pin", exchange -> {
            observedAcceptEncoding.set(exchange.getRequestHeaders().getFirst("Accept-Encoding"));
            byte[] payload = "pinned".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(payload);
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            SsrfGuard guard = new SsrfGuard(true);
            ResolvedTarget target = guard.resolve(URI.create("http://localhost:" + port + "/pin"));

            PinnedResponse response = new PinnedHttpClient().send(
                    target,
                    TargetMethod.GET,
                    Map.of("Accept-Encoding", "gzip, deflate, br, zstd"),
                    new byte[0],
                    Duration.ofSeconds(2),
                    Duration.ofSeconds(2),
                    1024);

            assertThat(response.status()).isEqualTo(200);
            assertThat(observedAcceptEncoding.get()).isNull();
        } finally {
            server.stop(0);
        }
    }
}
