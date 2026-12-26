package com.example.demo.security.jwt;

import com.example.demo.entity.Role;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Identité et métadonnées de session extraites d'un Access Token JWT RS256 validé.
 * Ne contient jamais le jeton brut.
 */
public record ValidatedAccessToken(
        UUID userId,
        Role role,
        UUID sessionId,
        UUID tokenId,
        Instant issuedAt,
        Instant expiresAt
) {
    public ValidatedAccessToken {
        Objects.requireNonNull(userId, "userId is required");
        Objects.requireNonNull(role, "role is required");
        Objects.requireNonNull(sessionId, "sessionId is required");
        Objects.requireNonNull(tokenId, "tokenId is required");
        Objects.requireNonNull(issuedAt, "issuedAt is required");
        Objects.requireNonNull(expiresAt, "expiresAt is required");
    }
}
