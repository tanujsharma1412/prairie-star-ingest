package com.prairiestar.ingest.web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Tokens from the environment, held as hashes. A bad setting stops startup instead of leaving the API open. */
@Component
public class TokenRegistry {

    private static final int MIN_LENGTH = 24;

    private final Map<String, Caller> callers = new HashMap<>();

    public TokenRegistry(@Value("${app.api-tokens}") String setting) {
        String[] entries = setting.isBlank() ? new String[0] : setting.split(",");
        for (int i = 0; i < entries.length; i++) {
            String[] parts = entries[i].trim().split(":");
            if (parts.length != 3 || parts[0].length() < MIN_LENGTH || parts[1].isBlank()) {
                // The entry holds a secret, so name its position only.
                throw new IllegalStateException("API_TOKENS entry " + (i + 1)
                        + " must be token:tenant:role with a token of at least " + MIN_LENGTH + " characters");
            }
            Caller.Role role = switch (parts[2].toLowerCase(Locale.ROOT)) {
                case "admin" -> Caller.Role.ADMIN;
                case "reader" -> Caller.Role.READER;
                default -> throw new IllegalStateException(
                        "API_TOKENS entry " + (i + 1) + " role must be admin or reader");
            };
            if (callers.put(hash(parts[0]), new Caller(parts[1], role)) != null) {
                throw new IllegalStateException("API_TOKENS entry " + (i + 1) + " repeats a token");
            }
        }
        if (callers.isEmpty()) {
            throw new IllegalStateException("API_TOKENS is not set");
        }
    }

    public Optional<Caller> find(String token) {
        return Optional.ofNullable(callers.get(hash(token)));
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
