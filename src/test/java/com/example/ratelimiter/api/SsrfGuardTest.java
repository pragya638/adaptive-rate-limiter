package com.example.ratelimiter.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.URI;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SsrfGuardTest {

    private final SsrfGuard strict = new SsrfGuard(false);
    private final SsrfGuard permissive = new SsrfGuard(true);
    private final SsrfGuard localStubOnly = new SsrfGuard(false, true);

    @ParameterizedTest
    @ValueSource(strings = {
            "file:///etc/passwd",
            "ftp://example.com/file",
            "javascript:alert(1)",
            "gopher://example.com",
    })
    void rejectsNonHttpSchemes(String url) {
        assertThatThrownBy(() -> strict.validate(url))
                .isInstanceOf(InvalidTargetException.class)
                .hasMessageContaining("http");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://localhost/admin",
            "http://localhost./admin",
            "http://api.localhost/admin",
            "http://metadata.google.internal/",
            "http://169.254.169.254/latest/meta-data/",
            "http://127.0.0.1:8080/",
            "http://127.10.20.30/",
            "http://10.0.0.1/",
            "http://192.168.1.10/",
            "http://172.16.0.1/",
            "http://100.64.0.1/",
            "http://[::1]/",
            "http://[fd00::1]/",
            "http://0.0.0.0/",
    })
    void rejectsInternalAndMetadataTargets(String url) {
        assertThatThrownBy(() -> strict.validate(url))
                .isInstanceOf(InvalidTargetException.class);
    }

    @Test
    void rejectsBlankAndMalformedUrls() {
        assertThatThrownBy(() -> strict.validate(null))
                .isInstanceOf(InvalidTargetException.class);
        assertThatThrownBy(() -> strict.validate("   "))
                .isInstanceOf(InvalidTargetException.class);
        assertThatThrownBy(() -> strict.validate("not a url"))
                .isInstanceOf(InvalidTargetException.class)
                .hasMessageContaining("URI");
        assertThatThrownBy(() -> strict.validate("http:///path"))
                .isInstanceOf(InvalidTargetException.class)
                .hasMessageContaining("host");
    }

    @Test
    void allowsLoopbackOnlyWhenExplicitlyPermitted() {
        assertThatCode(() -> permissive.validate("http://127.0.0.1:8080/echo"))
                .doesNotThrowAnyException();
    }

    @Test
    void resolveReturnsValidatedAddressesForPinning() {
        SsrfGuard.ResolvedTarget target = permissive.resolve("http://127.0.0.1:8080/echo");

        assertThat(target.uri()).hasToString("http://127.0.0.1:8080/echo");
        assertThat(target.addresses())
                .extracting(InetAddress::getHostAddress)
                .contains("127.0.0.1");
    }

    @Test
    void allowsOnlyExactLocalStubWhenLocalStubPropertyEnabled() {
        assertThatCode(() -> localStubOnly.validate("http://127.0.0.1:9090/ping"))
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://127.0.0.1:9090/",
            "http://127.0.0.1:9090/ping/",
            "http://127.0.0.1:9090/ping/extra",
            "http://127.0.0.1:9090/other",
            "http://127.0.0.1:9090/ping?x=1",
            "http://127.0.0.1:9090/ping#frag",
            "http://127.0.0.1:9091/ping",
            "http://127.0.0.1:8080/ping",
            "http://localhost:9090/ping",
            "http://127.0.0.2:9090/ping",
            "http://127.0.0.1:9090@127.0.0.1:9090/ping",
            "https://127.0.0.1:9090/ping",
            "http://[::1]:9090/ping",
            "http://10.0.0.1:9090/ping",
            "http://192.168.1.10:9090/ping",
            "http://169.254.169.254:9090/ping",
            "http://metadata.google.internal:9090/ping"
    })
    void rejectsNonExactLocalStubTargetsEvenWhenLocalStubEnabled(String url) {
        assertThatThrownBy(() -> localStubOnly.validate(url))
                .isInstanceOf(InvalidTargetException.class);
    }

    @Test
    void localStubExceptionIsDisabledByDefault() {
        assertThatThrownBy(() -> strict.validate("http://127.0.0.1:9090/ping"))
                .isInstanceOf(InvalidTargetException.class);
    }

    @Test
    void localStubExceptionDoesNotEnableGlobalUnsafeTargets() {
        assertThatThrownBy(() -> localStubOnly.validate("http://127.0.0.1:8080/echo"))
                .isInstanceOf(InvalidTargetException.class);
        assertThatThrownBy(() -> localStubOnly.validate("http://127.0.0.1:9091/"))
                .isInstanceOf(InvalidTargetException.class);
    }

    @Test
    void localStubExceptionDoesNotApplyWhenGlobalUnsafeTargetsEnabled() {
        SsrfGuard unsafeAndLocalStub = new SsrfGuard(true, true);
        assertThatCode(() -> unsafeAndLocalStub.validate("http://127.0.0.1:9999/anything"))
                .doesNotThrowAnyException();
    }

    @Test
    void redirectValidationUsesSameLocalStubRestriction() {
        assertThatCode(() -> localStubOnly.validateRedirect(URI.create("http://127.0.0.1:9090/ping")))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> localStubOnly.validateRedirect(URI.create("http://127.0.0.1:9090/other")))
                .isInstanceOf(InvalidTargetException.class);
        assertThatThrownBy(() -> localStubOnly.validateRedirect(URI.create("http://169.254.169.254/latest/meta-data/")))
                .isInstanceOf(InvalidTargetException.class);
        assertThatThrownBy(() -> localStubOnly.validateRedirect(URI.create("http://127.0.0.1:9091/ping")))
                .isInstanceOf(InvalidTargetException.class);
    }

    @Test
    void rejectsUserInfoEvenForLocalStub() {
        assertThatThrownBy(() -> localStubOnly.validate("http://user@127.0.0.1:9090/ping"))
                .isInstanceOf(InvalidTargetException.class);
    }

    @Test
    void classifiesAddresses() throws Exception {
        assertThat(SsrfGuard.isUnsafe(InetAddress.getByName("127.0.0.1"))).isTrue();
        assertThat(SsrfGuard.isUnsafe(InetAddress.getByName("10.1.2.3"))).isTrue();
        assertThat(SsrfGuard.isUnsafe(InetAddress.getByName("172.16.5.4"))).isTrue();
        assertThat(SsrfGuard.isUnsafe(InetAddress.getByName("192.168.0.5"))).isTrue();
        assertThat(SsrfGuard.isUnsafe(InetAddress.getByName("100.64.10.20"))).isTrue();
        assertThat(SsrfGuard.isUnsafe(InetAddress.getByName("169.254.169.254"))).isTrue();
        assertThat(SsrfGuard.isUnsafe(InetAddress.getByName("8.8.8.8"))).isFalse();
        assertThat(SsrfGuard.isUnsafe(InetAddress.getByName("1.1.1.1"))).isFalse();
    }
}
