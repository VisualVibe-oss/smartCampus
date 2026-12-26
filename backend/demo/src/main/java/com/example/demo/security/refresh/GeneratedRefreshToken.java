package com.example.demo.security.refresh;

import java.util.Objects;

/**
 * Paire (jeton brut, empreinte SHA-256). Ne divulgue jamais ses valeurs via {@link #toString()}.
 */
public record GeneratedRefreshToken(String rawToken, String tokenHash) {

    public GeneratedRefreshToken {
        if (rawToken == null || rawToken.isBlank()) {
            throw new IllegalArgumentException("rawToken is required");
        }
        Objects.requireNonNull(tokenHash, "tokenHash is required");
    }

    @Override
    public String toString() {
        return "GeneratedRefreshToken[values=<redacted>]";
    }
}
