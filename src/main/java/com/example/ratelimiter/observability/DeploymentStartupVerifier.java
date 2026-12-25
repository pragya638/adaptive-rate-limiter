package com.example.ratelimiter.observability;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import com.example.ratelimiter.config.ClientIdentityProperties;
import com.example.ratelimiter.gateway.GatewayProperties;
import com.example.ratelimiter.security.ManagementSecurityProperties;

/**
 * Fails fast when a production deployment is configured for Redis/adaptive mode
 * but its required dependencies are unreachable, or when the control plane is
 * enabled without a management API key. This prevents adaptive mode from being
 * enabled silently with degraded connectivity and prevents an accidentally
 * unprotected management surface.
 */
@Component
@ConditionalOnProperty(name = "deployment.verify-dependencies-on-startup", havingValue = "true")
public class DeploymentStartupVerifier implements ApplicationRunner {

    private final ReadinessService readinessService;
    private final ManagementSecurityProperties managementProperties;
    private final GatewayProperties gatewayProperties;
    private final ClientIdentityProperties clientIdentityProperties;
    private final Environment environment;

    public DeploymentStartupVerifier(ReadinessService readinessService,
            ManagementSecurityProperties managementProperties,
            GatewayProperties gatewayProperties,
            ClientIdentityProperties clientIdentityProperties,
            Environment environment) {
        this.readinessService = readinessService;
        this.managementProperties = managementProperties;
        this.gatewayProperties = gatewayProperties;
        this.clientIdentityProperties = clientIdentityProperties;
        this.environment = environment;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (managementProperties.isEnabled() && managementProperties.getApiKey().isBlank()) {
            throw new IllegalStateException(
                    "Management API protection is enabled but MANAGEMENT_API_KEY is empty; "
                            + "refusing to start with an unprotected control plane.");
        }
        if (environment.acceptsProfiles(Profiles.of("prod"))) {
            String applicationJson = environment.getProperty("spring.application.json");
            if (applicationJson != null && !applicationJson.isBlank()) {
                throw new IllegalStateException(
                        "SPRING_APPLICATION_JSON must be empty in the 'prod' profile; "
                                + "refusing to start with opaque runtime property overrides.");
            }
            if (!managementProperties.isEnabled()) {
                throw new IllegalStateException(
                        "Management API protection must remain enabled in the 'prod' profile; "
                                + "refusing to start with an unprotected control plane.");
            }
            if (!gatewayProperties.isRequireClientApiKey()) {
                throw new IllegalStateException(
                        "Gateway client API-key validation must remain enabled in the 'prod' profile.");
            }
            if (!clientIdentityProperties.isEnabled()) {
                throw new IllegalStateException(
                        "Client identity validation must remain enabled in the 'prod' profile.");
            }
            boolean allowUnsafeTargets = Boolean.parseBoolean(environment.getProperty("app.outbound.allow-unsafe-targets", "false"));
            boolean allowLocalStub = Boolean.parseBoolean(environment.getProperty("app.outbound.allow-local-stub", "false"));
            if (allowUnsafeTargets || allowLocalStub) {
                throw new IllegalStateException(
                        "Outbound unsafe-target and local-stub bypasses must remain disabled in the 'prod' profile.");
            }
        }
        ReadinessDto result = readinessService.check();
        if (!ReadinessService.READY.equals(result.status())) {
            throw new IllegalStateException(
                    "Deployment readiness verification failed; refusing to start with "
                            + "adaptive=" + result.adaptiveEnabled() + ", store=" + result.store()
                            + ". " + result);
        }
    }
}
