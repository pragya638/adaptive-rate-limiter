package com.example.ratelimiter.gateway.telemetry;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import com.example.ratelimiter.gateway.telemetry.GatewayTelemetryController.PublicRequestPage;
import com.example.ratelimiter.gateway.telemetry.GatewayTelemetryController.PublicTelemetrySnapshot;

class GatewayTelemetryControllerTest {

    private final Clock clock = Clock.fixed(Instant.parse("2026-12-19T12:00:00Z"), ZoneOffset.UTC);
    private final GatewayTelemetry telemetry = new GatewayTelemetry(clock);
    private final GatewayTelemetryController controller = new GatewayTelemetryController(telemetry);

    @Test
    void publicTelemetryRedactsClientIdentityButKeepsRealTrafficSource() {
        telemetry.record("sensitive-client", "Sensitive Application", "LIVE_EXTERNAL_CLIENT", 7L, "Orders API",
                "GET", "/gateway/7/orders", 200, 12L, GatewayDecision.ALLOWED, null, "token=secret");

        PublicTelemetrySnapshot snapshot = controller.telemetry();

        assertThat(snapshot.totalRequests()).isEqualTo(1);
        assertThat(snapshot.sources()).singleElement().satisfies(source -> {
            assertThat(source.clientId()).isEqualTo("redacted");
            assertThat(source.applicationName()).isEqualTo("redacted");
            assertThat(source.source()).isEqualTo("LIVE_EXTERNAL_CLIENT");
        });
        assertThat(controller.detailedTelemetry().sources()).singleElement()
                .extracting("clientId")
                .isEqualTo("sensitive-client");
    }

    @Test
    void publicRequestLogRedactsIdentityAndRawErrorDetails() {
        telemetry.record("sensitive-client", "Sensitive Application", "DEMO_CLIENT", 7L, "Orders API",
                "GET", "/gateway/7/orders", 502, 12L, GatewayDecision.ERROR, null, "upstream token=secret");

        PublicRequestPage page = controller.requests(0, 25);

        assertThat(page.total()).isEqualTo(1);
        assertThat(page.items()).singleElement().satisfies(item -> {
            assertThat(item.clientId()).isEqualTo("redacted");
            assertThat(item.applicationName()).isEqualTo("redacted");
            assertThat(item.source()).isEqualTo("DEMO_CLIENT");
            assertThat(item.error()).isEqualTo("request failed");
        });
        assertThat(controller.detailedRequests(0, 25).items()).singleElement()
                .extracting("clientId")
                .isEqualTo("sensitive-client");
    }
}
