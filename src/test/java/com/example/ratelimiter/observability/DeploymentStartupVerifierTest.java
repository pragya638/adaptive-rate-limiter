package com.example.ratelimiter.observability;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.springframework.boot.ApplicationArguments;
import org.springframework.mock.env.MockEnvironment;

import com.example.ratelimiter.config.ClientIdentityProperties;
import com.example.ratelimiter.gateway.GatewayProperties;
import com.example.ratelimiter.observability.ReadinessDto.Component;
import com.example.ratelimiter.security.ManagementSecurityProperties;

class DeploymentStartupVerifierTest {

    private final ReadinessService readinessService = mock(ReadinessService.class);

    @Test
    void refusesToStartWithManagementProtectionEnabledWithoutAKey() {
        DeploymentStartupVerifier verifier = verifier(properties(true, ""));

        assertThatThrownBy(() -> verifier.run(mock(ApplicationArguments.class)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MANAGEMENT_API_KEY");

        verifyNoInteractions(readinessService);
    }

    @Test
    void verifiesReadinessWhenManagementKeyIsConfigured() {
        when(readinessService.check()).thenReturn(ready());
        DeploymentStartupVerifier verifier = verifier(properties(true, "secret"));

        assertThatCode(() -> verifier.run(mock(ApplicationArguments.class)))
                .doesNotThrowAnyException();

        verify(readinessService).check();
    }

    @Test
    void allowsDisabledManagementProtectionOutsideProd() {
        when(readinessService.check()).thenReturn(ready());
        DeploymentStartupVerifier verifier = verifier(properties(false, ""));

        assertThatCode(() -> verifier.run(mock(ApplicationArguments.class)))
                .doesNotThrowAnyException();

        verify(readinessService).check();
    }

    @Test
    void refusesToStartInProdWhenManagementProtectionIsDisabled() {
        DeploymentStartupVerifier verifier = verifier(properties(false, ""), new GatewayProperties(),
                new ClientIdentityProperties(), prodEnvironment());

        assertThatThrownBy(() -> verifier.run(mock(ApplicationArguments.class)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Management API protection must remain enabled");

        verifyNoInteractions(readinessService);
    }

    @Test
    void refusesToStartInProdWhenGatewayClientKeyRequirementIsDisabled() {
        GatewayProperties gateway = new GatewayProperties();
        gateway.setRequireClientApiKey(false);
        DeploymentStartupVerifier verifier = verifier(properties(true, "secret"), gateway,
                new ClientIdentityProperties(), prodEnvironment());

        assertThatThrownBy(() -> verifier.run(mock(ApplicationArguments.class)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Gateway client API-key validation must remain enabled");

        verifyNoInteractions(readinessService);
    }

    @Test
    void refusesToStartInProdWhenClientIdentityValidationIsDisabled() {
        ClientIdentityProperties identity = new ClientIdentityProperties();
        identity.setEnabled(false);
        DeploymentStartupVerifier verifier = verifier(properties(true, "secret"), new GatewayProperties(),
                identity, prodEnvironment());

        assertThatThrownBy(() -> verifier.run(mock(ApplicationArguments.class)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Client identity validation must remain enabled");

        verifyNoInteractions(readinessService);
    }

    @Test
    void refusesToStartInProdWhenOutboundUnsafeTargetsAreEnabled() {
        MockEnvironment environment = prodEnvironment();
        environment.setProperty("app.outbound.allow-unsafe-targets", "true");
        DeploymentStartupVerifier verifier = verifier(properties(true, "secret"), new GatewayProperties(),
                new ClientIdentityProperties(), environment);

        assertThatThrownBy(() -> verifier.run(mock(ApplicationArguments.class)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Outbound unsafe-target and local-stub bypasses must remain disabled");

        verifyNoInteractions(readinessService);
    }
    @Test
    void refusesToStartInProdWhenSpringApplicationJsonIsSet() {
        MockEnvironment environment = prodEnvironment();
        environment.setProperty("spring.application.json", "{\"app\":{\"management\":{\"enabled\":false}}}");
        DeploymentStartupVerifier verifier = verifier(properties(true, "secret"), new GatewayProperties(),
                new ClientIdentityProperties(), environment);

        assertThatThrownBy(() -> verifier.run(mock(ApplicationArguments.class)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SPRING_APPLICATION_JSON must be empty");

        verifyNoInteractions(readinessService);
    }

    @Test
    void refusesToStartWhenDependenciesAreNotReady() {
        when(readinessService.check()).thenReturn(new ReadinessDto(
                "unavailable",
                Instant.now(),
                "redis",
                true,
                Component.available("application", "ok"),
                Component.unavailable("redis", "down"),
                Component.available("ml", "ok")));
        DeploymentStartupVerifier verifier = verifier(properties(true, "secret"));

        assertThatThrownBy(() -> verifier.run(mock(ApplicationArguments.class)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("readiness verification failed");
    }

    private DeploymentStartupVerifier verifier(ManagementSecurityProperties properties) {
        return verifier(properties, new GatewayProperties(), new ClientIdentityProperties(), new MockEnvironment());
    }

    private DeploymentStartupVerifier verifier(ManagementSecurityProperties properties,
            GatewayProperties gatewayProperties,
            ClientIdentityProperties clientIdentityProperties,
            MockEnvironment environment) {
        return new DeploymentStartupVerifier(readinessService, properties, gatewayProperties,
                clientIdentityProperties, environment);
    }

    private static MockEnvironment prodEnvironment() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");
        return environment;
    }

    private static ManagementSecurityProperties properties(boolean enabled, String apiKey) {
        ManagementSecurityProperties properties = new ManagementSecurityProperties();
        properties.setEnabled(enabled);
        properties.setApiKey(apiKey);
        return properties;
    }

    private static ReadinessDto ready() {
        return new ReadinessDto(
                ReadinessService.READY,
                Instant.now(),
                "redis",
                true,
                Component.available("application", "ok"),
                Component.available("redis", "ok"),
                Component.available("ml", "ok"));
    }
}
