package com.example.ratelimiter.ratelimit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.regex.Pattern;

public final class ClientKey {

    public static final int MAX_LENGTH = 128;

    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9._:@-]{1," + MAX_LENGTH + "}");

    private ClientKey() {
    }

    public static String resolve(String value, String fallback) {
        String key = sanitize(value);
        if (key != null) {
            return key;
        }
        key = sanitize(fallback);
        return key == null ? "unknown" : key;
    }

    public static String sanitize(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_LENGTH || !VALID.matcher(trimmed).matches()) {
            return null;
        }
        return trimmed;
    }

    public static String forStorage(String key) {
        String sanitized = sanitize(key);
        if (sanitized != null) {
            return sanitized;
        }
        return "h-" + sha256Hex(key == null ? "" : key);
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) {
                result.append(String.format("%02x", item));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }
}
