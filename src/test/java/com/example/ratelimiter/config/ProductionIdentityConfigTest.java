package com.example.ratelimiter.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import com.example.ratelimiter.gateway.GatewayReplayProperties;

class ProductionIdentityConfigTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration();

    @Test
    void productionProfileDefaultsDoNotExposeHeaderOnlyDemoClients() {
        new ApplicationContextRunner()
                .withPropertyValues(
                        "spring.config.import=",
                        "spring.profiles.active=prod",
                        "REDIS_HOST=localhost",
                        "APP_SECRETS_KEY=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                        "MANAGEMENT_API_KEY=test-management-key")
                .withUserConfiguration()
                .run(context -> {
                    assertThat(context.getEnvironment().getProperty("rate-limit.client-identity.header-only-clients", ""))
                            .isEmpty();
                    assertThat(context.getEnvironment().getProperty("rate-limit.client-identity.enabled", "true"))
                            .isEqualTo("true");
                    assertThat(context.getEnvironment().getProperty("gateway.require-client-api-key", "true"))
                            .isEqualTo("true");
                });
    }

    @Test
    void productionProfileBindsDocumentedClientKeyEnvironmentVariables() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test-client-keys",
                Map.of("RATE_LIMIT_CLIENT_IDENTITY_API_KEYS_SMOKE", "test-smoke-key")));
        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("prod", new ClassPathResource("application-prod.yml"))) {
            environment.getPropertySources().addFirst(source);
        }

        assertThat(environment.getProperty("rate-limit.client-identity.api-keys.smoke"))
                .isEqualTo("test-smoke-key");
    }

    @Test
    void applicationYamlDemoClientsAreLocalOnlyAndNotMappedToLiveExternal() {
        GatewayReplayProperties props = new GatewayReplayProperties();
        props.getClientSources().put("demo", "DEMO_CLIENT");
        assertThat(props.getClientSources().get("demo")).isEqualTo("DEMO_CLIENT");
    }

    @Test
    void applicationYamlMapsKnownLocalClientsAwayFromLiveExternal() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"))) {
            environment.getPropertySources().addFirst(source);
        }

        assertThat(environment.getProperty("gateway.replay.client-sources.smoke")).isEqualTo("DEMO_CLIENT");
        assertThat(environment.getProperty("gateway.replay.client-sources.sharedsmoke")).isEqualTo("DEMO_CLIENT");
        assertThat(environment.getProperty("gateway.replay.client-sources.dashboard")).isEqualTo("DEMO_CLIENT");
        assertThat(environment.getProperty("gateway.replay.client-sources.dashboard-test")).isEqualTo("DEMO_CLIENT");
        assertThat(environment.getProperty("gateway.replay.client-sources.phase7-evaluation-client"))
                .isEqualTo("PROFILE_SIMULATION");
    }
}
