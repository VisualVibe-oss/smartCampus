package com.example.demo.security.jwt;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Représentation d'un Access Token JWT émis. {@link #toString()} masque systématiquement le jeton.
 */
public record IssuedAccessToken(
        String tokenValue,
        UUID tokenId,
        UUID sessionId,
        Instant issuedAt,
        Instant expiresAt
) {
    public IssuedAccessToken {
        if (tokenValue == null || tokenValue.isBlank()) {
            throw new IllegalArgumentException("tokenValue is required");
        }
        Objects.requireNonNull(tokenId, "tokenId is required");
        Objects.requireNonNull(sessionId, "sessionId is required");
        Objects.requireNonNull(issuedAt, "issuedAt is required");
        Objects.requireNonNull(expiresAt, "expiresAt is required");
        if (!expiresAt.isAfter(issuedAt)) {
            throw new IllegalArgumentException("expiresAt must be after issuedAt");
        }
    }

    public long expiresInSeconds() {
        return Duration.between(issuedAt, expiresAt).toSeconds();
    }

    @Override
    public String toString() {
        return "IssuedAccessToken[tokenValue=<redacted>, tokenId=" + tokenId
                + ", sessionId=" + sessionId
                + ", issuedAt=" + issuedAt
                + ", expiresAt=" + expiresAt + "]";
    }
}
