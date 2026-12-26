package com.example.demo.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Génération individuelle d'un Refresh Token opaque appartenant à une {@link RefreshTokenFamily}
 * et une session ({@code session_id}). Seul le condensat SHA-256 hexadécimal minuscule est persisté.
 *
 * <p>Les tokens consommés conservent {@code consumed_at} et {@code replaced_by} afin de détecter
 * toute tentative de réutilisation (replay attack) sans suppression prématurée.
 */
@Entity
@Table(
        name = "refresh_tokens",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_refresh_tokens_family_generation",
                columnNames = {"family_id", "generation"}))
public class RefreshToken {

    private static final Pattern SHA_256_HEX_PATTERN = Pattern.compile("^[0-9a-f]{64}$");

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false, updatable = false)
    private User user;

    @Column(name = "session_id", nullable = false, updatable = false)
    private UUID sessionId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "family_id", nullable = false, updatable = false)
    private RefreshTokenFamily family;

    @Column(name = "generation", nullable = false, updatable = false)
    private int generation;

    @Column(name = "token_hash", nullable = false, unique = true, length = 64, updatable = false)
    private String tokenHash;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    @Column(name = "family_expires_at", nullable = false, updatable = false)
    private Instant familyExpiresAt;

    @Column(name = "consumed_at")
    private Instant consumedAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    @Column(name = "replaced_by")
    private UUID replacedBy;

    @Version
    @Column(nullable = false)
    private long version;

    protected RefreshToken() {
        // Constructeur réservé à JPA.
    }

    private RefreshToken(
            User user,
            UUID sessionId,
            RefreshTokenFamily family,
            int generation,
            String tokenHash,
            Instant createdAt,
            Instant expiresAt,
            Instant familyExpiresAt) {
        this.user = Objects.requireNonNull(user, "user is required");
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId is required");
        this.family = Objects.requireNonNull(family, "family is required");
        if (generation < 1) {
            throw new IllegalArgumentException("generation must be >= 1");
        }
        this.generation = generation;
        this.tokenHash = requireSha256Hash(tokenHash);
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt is required");
        this.expiresAt = Objects.requireNonNull(expiresAt, "expiresAt is required");
        this.familyExpiresAt = Objects.requireNonNull(familyExpiresAt, "familyExpiresAt is required");
        validateExpirationDates();
    }

    public static RefreshToken issue(
            User user,
            UUID sessionId,
            RefreshTokenFamily family,
            int generation,
            String tokenHash,
            Instant createdAt,
            Instant expiresAt,
            Instant familyExpiresAt) {
        return new RefreshToken(user, sessionId, family, generation, tokenHash, createdAt, expiresAt, familyExpiresAt);
    }

    public UUID getId() {
        return id;
    }

    @JsonIgnore
    public User getUser() {
        return user;
    }

    public UUID getSessionId() {
        return sessionId;
    }

    public RefreshTokenFamily getFamily() {
        return family;
    }

    public int getGeneration() {
        return generation;
    }

    @JsonIgnore
    public String getTokenHash() {
        return tokenHash;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getFamilyExpiresAt() {
        return familyExpiresAt;
    }

    public Instant getConsumedAt() {
        return consumedAt;
    }

    public Instant getRevokedAt() {
        return revokedAt;
    }

    public UUID getReplacedBy() {
        return replacedBy;
    }

    public long getVersion() {
        return version;
    }

    public boolean isConsumed() {
        return consumedAt != null;
    }

    public boolean isRevoked() {
        return revokedAt != null;
    }

    public boolean isExpiredAt(Instant now) {
        Objects.requireNonNull(now, "now is required");
        return !now.isBefore(expiresAt) || !now.isBefore(familyExpiresAt);
    }

    public boolean isUsableAt(Instant now) {
        return !isConsumed() && !isRevoked() && !isExpiredAt(now);
    }

    public void consume(Instant now, UUID replacementTokenId) {
        Objects.requireNonNull(now, "now is required");
        Objects.requireNonNull(replacementTokenId, "replacementTokenId is required");
        if (isConsumed()) {
            throw new IllegalStateException("Refresh token has already been consumed");
        }
        if (isRevoked()) {
            throw new IllegalStateException("Refresh token has been revoked");
        }
        if (isExpiredAt(now)) {
            throw new IllegalStateException("Refresh token has expired");
        }
        if (now.isBefore(createdAt)) {
            throw new IllegalArgumentException("consumedAt cannot precede createdAt");
        }
        if (id != null && id.equals(replacementTokenId)) {
            throw new IllegalArgumentException("A refresh token cannot replace itself");
        }
        this.consumedAt = now;
        this.replacedBy = replacementTokenId;
    }

    public void revoke(Instant now) {
        Objects.requireNonNull(now, "now is required");
        if (now.isBefore(createdAt)) {
            throw new IllegalArgumentException("revokedAt cannot precede createdAt");
        }
        if (this.revokedAt == null) {
            this.revokedAt = now;
        }
    }

    private void validateExpirationDates() {
        if (!expiresAt.isAfter(createdAt)) {
            throw new IllegalArgumentException("expiresAt must be after createdAt");
        }
        if (!familyExpiresAt.isAfter(createdAt)) {
            throw new IllegalArgumentException("familyExpiresAt must be after createdAt");
        }
        if (familyExpiresAt.isBefore(expiresAt)) {
            throw new IllegalArgumentException("familyExpiresAt must not precede expiresAt");
        }
    }

    private static String requireSha256Hash(String hash) {
        if (hash == null || !SHA_256_HEX_PATTERN.matcher(hash).matches()) {
            throw new IllegalArgumentException("tokenHash must be a lowercase 64-char SHA-256 hex digest");
        }
        return hash;
    }

    @Override
    public String toString() {
        return "RefreshToken[id=" + id
                + ", sessionId=" + sessionId
                + ", generation=" + generation
                + ", tokenHash=<redacted>"
                + ", expiresAt=" + expiresAt
                + ", consumedAt=" + consumedAt
                + ", revokedAt=" + revokedAt + "]";
    }
}
