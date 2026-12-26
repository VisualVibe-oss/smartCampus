package com.example.demo.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Compteur persistant des échecs consécutifs de connexion pour un identifiant normalisé.
 * Seul le condensat SHA-256 hexadécimal minuscule est stocké (aucun mot de passe ni e-mail en clair).
 */
@Entity
@Table(name = "login_attempts")
public class LoginAttempt {

    private static final Pattern SHA_256_HEX_PATTERN = Pattern.compile("^[0-9a-f]{64}$");

    @Id
    @Column(name = "identifier_hash", nullable = false, updatable = false, length = 64)
    private String identifierHash;

    @Column(name = "consecutive_failures", nullable = false)
    private int consecutiveFailures;

    @Column(name = "last_failed_at", nullable = false)
    private Instant lastFailedAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    protected LoginAttempt() {
        // Constructeur requis par JPA.
    }

    public LoginAttempt(String identifierHash, int consecutiveFailures, Instant now, Instant expiresAt) {
        this.identifierHash = requireSha256Hash(identifierHash);
        if (consecutiveFailures < 0) {
            throw new IllegalArgumentException("consecutiveFailures must be non-negative");
        }
        Objects.requireNonNull(now, "now is required");
        Objects.requireNonNull(expiresAt, "expiresAt is required");
        if (!expiresAt.isAfter(now)) {
            throw new IllegalArgumentException("expiresAt must be after now");
        }
        this.consecutiveFailures = consecutiveFailures;
        this.lastFailedAt = now;
        this.updatedAt = now;
        this.expiresAt = expiresAt;
    }

    public int recordFailureAt(Instant now, Instant newExpiresAt) {
        Objects.requireNonNull(now, "now is required");
        Objects.requireNonNull(newExpiresAt, "newExpiresAt is required");
        if (!newExpiresAt.isAfter(now)) {
            throw new IllegalArgumentException("newExpiresAt must be after now");
        }
        if (!this.expiresAt.isAfter(now)) {
            this.consecutiveFailures = 1;
        } else {
            this.consecutiveFailures = this.consecutiveFailures + 1;
        }
        this.lastFailedAt = now;
        this.updatedAt = now;
        this.expiresAt = newExpiresAt;
        return this.consecutiveFailures;
    }

    public boolean isExpiredAt(Instant now) {
        Objects.requireNonNull(now, "now is required");
        return !this.expiresAt.isAfter(now);
    }

    public String getIdentifierHash() {
        return identifierHash;
    }

    public int getConsecutiveFailures() {
        return consecutiveFailures;
    }

    public Instant getLastFailedAt() {
        return lastFailedAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    private static String requireSha256Hash(String hash) {
        if (hash == null || !SHA_256_HEX_PATTERN.matcher(hash).matches()) {
            throw new IllegalArgumentException("identifierHash must be a lowercase 64-char SHA-256 hex digest");
        }
        return hash;
    }

    @Override
    public String toString() {
        return "LoginAttempt[identifierRef=" + identifierHash.substring(0, 12)
                + ", consecutiveFailures=" + consecutiveFailures
                + ", expiresAt=" + expiresAt + "]";
    }
}
