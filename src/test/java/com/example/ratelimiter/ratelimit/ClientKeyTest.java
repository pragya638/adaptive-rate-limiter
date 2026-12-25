package com.example.ratelimiter.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ClientKeyTest {

    @Test
    void acceptsBoundedClientIds() {
        assertThat(ClientKey.sanitize("client-one")).isEqualTo("client-one");
        assertThat(ClientKey.sanitize("  client.one_2:3-4  ")).isEqualTo("client.one_2:3-4");
    }

    @Test
    void rejectsUnsafeOrOversizedClientIds() {
        assertThat(ClientKey.sanitize("bad id")).isNull();
        assertThat(ClientKey.sanitize("bad|id")).isNull();
        assertThat(ClientKey.sanitize("a".repeat(ClientKey.MAX_LENGTH + 1))).isNull();
    }

    @Test
    void fallsBackWhenHeaderIsUnusable() {
        assertThat(ClientKey.resolve("bad|id", "127.0.0.1")).isEqualTo("127.0.0.1");
        assertThat(ClientKey.resolve(" ", "bad fallback")).isEqualTo("unknown");
    }

    @Test
    void hashesUnsafeStorageKeysWithoutPreservingRawValue() {
        String storageKey = ClientKey.forStorage("bad|id\n");

        assertThat(storageKey).startsWith("h-");
        assertThat(storageKey).doesNotContain("bad");
        assertThat(storageKey).hasSizeLessThanOrEqualTo(66);
    }
}
