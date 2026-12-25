package com.example.ratelimiter.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import com.example.ratelimiter.config.ClientIdentityProperties;
import com.example.ratelimiter.config.RateLimitProperties;

class ClientIdentityValidatorTest {

    private ClientIdentityProperties identityProperties;
    private ClientIdentityValidator validator;

    @BeforeEach
    void setUp() {
        RateLimitProperties rateLimitProperties = new RateLimitProperties();
        identityProperties = new ClientIdentityProperties();
        identityProperties.getApiKeys().put("secure-client", "secret-key");
        identityProperties.getHeaderOnlyClients().add("eval-client");
        validator = new ClientIdentityValidator(rateLimitProperties, identityProperties);
    }

    @Test
    void trustsRequestsWithoutExplicitClientId() {
        assertThat(validator.isTrusted(new MockHttpServletRequest())).isTrue();
    }

    @Test
    void trustsUnsafeClientIdBecauseItFallsBackToConnectionIdentity() {
        MockHttpServletRequest request = requestWithClient("bad|id");

        assertThat(validator.isTrusted(request)).isTrue();
    }

    @Test
    void trustsConfiguredEvaluationClient() {
        assertThat(validator.isTrusted(requestWithClient("eval-client"))).isTrue();
    }

    @Test
    void trustsClientWithMatchingApiKey() {
        MockHttpServletRequest request = requestWithClient("secure-client");
        request.addHeader("X-API-Key", "secret-key");

        assertThat(validator.isTrusted(request)).isTrue();
    }

    @Test
    void rejectsClientWithMissingOrWrongApiKey() {
        assertThat(validator.isTrusted(requestWithClient("secure-client"))).isFalse();

        MockHttpServletRequest wrongKey = requestWithClient("secure-client");
        wrongKey.addHeader("X-API-Key", "wrong");
        assertThat(validator.isTrusted(wrongKey)).isFalse();

        MockHttpServletRequest blankKey = requestWithClient("secure-client");
        blankKey.addHeader("X-API-Key", "   ");
        assertThat(validator.isTrusted(blankKey)).isFalse();
    }

    @Test
    void rejectsWhenConfiguredKeyIsBlankOrMalformed() {
        identityProperties.getApiKeys().put("blank-key-client", "   ");
        assertThat(validator.isTrusted(requestWithClient("blank-key-client"))).isFalse();
    }

    @Test
    void doesNotTrimProvidedApiKey() {
        MockHttpServletRequest padded = requestWithClient("secure-client");
        padded.addHeader("X-API-Key", " secret-key ");

        assertThat(validator.isTrusted(padded)).isFalse();
    }

    @Test
    void rejectsUnknownClientId() {
        assertThat(validator.isTrusted(requestWithClient("attacker"))).isFalse();
    }

    @Test
    void trustsAllClientsWhenValidationIsDisabled() {
        identityProperties.setEnabled(false);

        assertThat(validator.isTrusted(requestWithClient("attacker"))).isTrue();
    }

    private static MockHttpServletRequest requestWithClient(String clientId) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Client-Id", clientId);
        return request;
    }
}
