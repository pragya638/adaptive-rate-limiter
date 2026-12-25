package com.example.ratelimiter.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Symmetric encryption for stored target-API header values.
 *
 * <p>Values are encrypted at rest with AES-GCM and never returned to the
 * frontend in clear text. The key is supplied through {@code APP_SECRETS_KEY}
 * as base64. In production ({@code prod} profile) the key is mandatory and must
 * be valid base64 that decodes to 16, 24, or 32 bytes; startup fails otherwise.
 * Outside production a deterministic development key is used when the value is
 * absent, which keeps local development convenient without weakening deployed
 * environments.
 */
@Component
public class SecretCipher {

    private static final Logger log = LoggerFactory.getLogger(SecretCipher.class);
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final String DEV_KEY_SEED = "adaptive-rate-limiter-development-key";

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public SecretCipher(@Value("${app.secrets.key:}") String keyBase64, Environment environment) {
        boolean production = environment.acceptsProfiles(Profiles.of("prod"));
        this.key = new SecretKeySpec(resolveKey(keyBase64, production), "AES");
    }

    private static byte[] resolveKey(String keyBase64, boolean production) {
        if (keyBase64 == null || keyBase64.isBlank()) {
            if (production) {
                throw new IllegalStateException(
                        "APP_SECRETS_KEY must be set when the 'prod' profile is active. "
                                + "Generate one with: openssl rand -base64 32");
            }
            log.warn("app.secrets.key is not configured; using an insecure development key. "
                    + "Set APP_SECRETS_KEY before deploying.");
            return sha256(DEV_KEY_SEED.getBytes(StandardCharsets.UTF_8));
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(keyBase64.trim());
        } catch (IllegalArgumentException ex) {
            if (production) {
                throw new IllegalStateException(
                        "APP_SECRETS_KEY must be valid Base64 when the 'prod' profile is active. "
                                + "Generate one with: openssl rand -base64 32",
                        ex);
            }
            log.warn("app.secrets.key is not valid base64; deriving a key from its raw bytes.");
            decoded = keyBase64.getBytes(StandardCharsets.UTF_8);
        }
        if (decoded.length == 16 || decoded.length == 24 || decoded.length == 32) {
            return decoded;
        }
        if (production) {
            throw new IllegalStateException(
                    "APP_SECRETS_KEY must decode to 16, 24, or 32 bytes when the 'prod' profile is active; "
                            + "got " + decoded.length + " bytes. Generate one with: openssl rand -base64 32");
        }
        return sha256(decoded);
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is required but unavailable", ex);
        }
    }

    public String encrypt(String plainText) {
        if (plainText == null || plainText.isEmpty()) {
            return plainText;
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] cipherText = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + cipherText.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(cipherText, 0, combined, iv.length, cipherText.length);
            return Base64.getEncoder().encodeToString(combined);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to encrypt stored secret", ex);
        }
    }

    public String decrypt(String encoded) {
        if (encoded == null || encoded.isEmpty()) {
            return encoded;
        }
        try {
            byte[] combined = Base64.getDecoder().decode(encoded);
            if (combined.length < IV_BYTES) {
                throw new IllegalArgumentException("ciphertext is too short");
            }
            byte[] iv = new byte[IV_BYTES];
            System.arraycopy(combined, 0, iv, 0, IV_BYTES);
            byte[] cipherText = new byte[combined.length - IV_BYTES];
            System.arraycopy(combined, IV_BYTES, cipherText, 0, cipherText.length);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(cipherText), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to decrypt stored secret", ex);
        }
    }
}
