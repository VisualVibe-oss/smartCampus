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
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Famille de Refresh Tokens rattachée à une session authentifiée ({@code session_id}).
 * Porte la durée maximale absolue ({@code expires_at}) et l'état de révocation de toute la famille.
 */
@Entity
@Table(name = "refresh_token_families")
public class RefreshTokenFamily {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false, updatable = false)
    private User user;

    @Column(name = "session_id", nullable = false, unique = true, updatable = false)
    private UUID sessionId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    @Version
    @Column(nullable = false)
    private long version;

    protected RefreshTokenFamily() {
        // Constructeur réservé à JPA.
    }

    private RefreshTokenFamily(User user, UUID sessionId, Instant createdAt, Instant expiresAt) {
        this.user = Objects.requireNonNull(user, "user is required");
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId is required");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt is required");
        this.expiresAt = Objects.requireNonNull(expiresAt, "expiresAt is required");
        if (!expiresAt.isAfter(createdAt)) {
            throw new IllegalArgumentException("family expiresAt must be after createdAt");
        }
    }

    public static RefreshTokenFamily open(User user, UUID sessionId, Instant createdAt, Instant expiresAt) {
        return new RefreshTokenFamily(user, sessionId, createdAt, expiresAt);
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

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getRevokedAt() {
        return revokedAt;
    }

    public long getVersion() {
        return version;
    }

    public boolean isRevoked() {
        return revokedAt != null;
    }

    public boolean isExpiredAt(Instant now) {
        Objects.requireNonNull(now, "now is required");
        return !now.isBefore(expiresAt);
    }

    public boolean isActiveAt(Instant now) {
        return !isRevoked() && !isExpiredAt(now);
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
}
