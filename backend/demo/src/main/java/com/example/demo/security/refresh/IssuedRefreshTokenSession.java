package com.example.demo.security.refresh;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Résultat d'ouverture d'une session JWT et de sa famille de Refresh Tokens (SC-187).
 * {@link #toString()} masque systématiquement le jeton brut.
 */
public record IssuedRefreshTokenSession(
        UUID sessionId,
        UUID familyId,
        UUID refreshTokenId,
        int generation,
        String rawRefreshToken,
        Instant createdAt,
        Instant expiresAt,
        Instant familyExpiresAt
) {
    public IssuedRefreshTokenSession {
        Objects.requireNonNull(sessionId, "sessionId is required");
        Objects.requireNonNull(familyId, "familyId is required");
        Objects.requireNonNull(refreshTokenId, "refreshTokenId is required");
        if (generation < 1) {
            throw new IllegalArgumentException("generation must be >= 1");
        }
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw new IllegalArgumentException("rawRefreshToken is required");
        }
        Objects.requireNonNull(createdAt, "createdAt is required");
        Objects.requireNonNull(expiresAt, "expiresAt is required");
        Objects.requireNonNull(familyExpiresAt, "familyExpiresAt is required");
    }

    @Override
    public String toString() {
        return "IssuedRefreshTokenSession[sessionId=" + sessionId
                + ", familyId=" + familyId
                + ", refreshTokenId=" + refreshTokenId
                + ", generation=" + generation
                + ", rawRefreshToken=<redacted>"
                + ", expiresAt=" + expiresAt
                + ", familyExpiresAt=" + familyExpiresAt + "]";
    }
}
