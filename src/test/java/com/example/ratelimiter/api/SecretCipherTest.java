package com.example.ratelimiter.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class SecretCipherTest {

    private static final String VALID_KEY = Base64.getEncoder()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @Test
    void productionRequiresConfiguredKey() {
        assertThatThrownBy(() -> new SecretCipher("", productionEnvironment()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APP_SECRETS_KEY must be set");
    }

    @Test
    void productionRejectsInvalidBase64() {
        assertThatThrownBy(() -> new SecretCipher("not valid base64!", productionEnvironment()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("valid Base64");
    }

    @Test
    void productionRejectsWrongKeyLength() {
        String shortKey = Base64.getEncoder().encodeToString("too-short".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> new SecretCipher(shortKey, productionEnvironment()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("16, 24, or 32 bytes");
    }

    @Test
    void productionEncryptsWithValidKey() {
        SecretCipher cipher = new SecretCipher(VALID_KEY, productionEnvironment());

        String encrypted = cipher.encrypt("target-secret");

        assertThat(encrypted).isNotEqualTo("target-secret");
        assertThat(cipher.decrypt(encrypted)).isEqualTo("target-secret");
    }

    @Test
    void developmentFallsBackWhenKeyIsMissing() {
        SecretCipher cipher = new SecretCipher("", new MockEnvironment());

        String encrypted = cipher.encrypt("target-secret");

        assertThat(cipher.decrypt(encrypted)).isEqualTo("target-secret");
    }

    private MockEnvironment productionEnvironment() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");
        return environment;
    }
}
