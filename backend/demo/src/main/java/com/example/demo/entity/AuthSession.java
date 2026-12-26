package com.example.demo.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Session authentifiée persistée dans {@code auth_sessions}.
 *
 * <p>Pour les sessions historiques {@link AuthSessionType#OPAQUE}, {@code token_hash} contient
 * exclusivement le condensat SHA-256 hexadécimal du jeton Bearer opaque.
 * Pour les sessions {@link AuthSessionType#JWT}, {@code token_hash} est strictement {@code null}
 * et l'identifiant stable {@code session_id} correspond au claim {@code sid} du JWT.
 */
@Entity
@Table(name = "auth_sessions")
public class AuthSession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false, unique = true, updatable = false)
    private UUID sessionId = UUID.randomUUID();

    @Enumerated(EnumType.STRING)
    @Column(name = "session_type", nullable = false, length = 20)
    private AuthSessionType sessionType = AuthSessionType.OPAQUE;

    @Column(name = "token_hash", unique = true, length = 64)
    private String tokenHash;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    public static AuthSession jwtSession(User user, UUID sessionId, Instant createdAt, Instant expiresAt) {
        Objects.requireNonNull(user, "user is required");
        Objects.requireNonNull(sessionId, "sessionId is required");
        Objects.requireNonNull(createdAt, "createdAt is required");
        Objects.requireNonNull(expiresAt, "expiresAt is required");
        if (!expiresAt.isAfter(createdAt)) {
            throw new IllegalArgumentException("expiresAt must be after createdAt");
        }
        AuthSession session = new AuthSession();
        session.setSessionId(sessionId);
        session.setSessionType(AuthSessionType.JWT);
        session.setTokenHash(null);
        session.setUser(user);
        session.setCreatedAt(createdAt);
        session.setExpiresAt(expiresAt);
        return session;
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public UUID getSessionId() {
        return sessionId;
    }

    public void setSessionId(UUID sessionId) {
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId is required");
    }

    public AuthSessionType getSessionType() {
        return sessionType;
    }

    public void setSessionType(AuthSessionType sessionType) {
        this.sessionType = Objects.requireNonNull(sessionType, "sessionType is required");
    }

    @JsonIgnore
    public String getTokenHash() {
        return tokenHash;
    }

    public void setTokenHash(String tokenHash) {
        this.tokenHash = tokenHash;
    }

    public User getUser() {
        return user;
    }

    public void setUser(User user) {
        this.user = user;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public Instant getRevokedAt() {
        return revokedAt;
    }

    public boolean isRevoked() {
        return revokedAt != null;
    }

    public boolean isActiveAt(Instant now) {
        Objects.requireNonNull(now, "now is required");
        return !isRevoked() && expiresAt != null && expiresAt.isAfter(now);
    }

    public void revoke(Instant now) {
        Objects.requireNonNull(now, "now is required");
        if (createdAt != null && now.isBefore(createdAt)) {
            throw new IllegalArgumentException("revokedAt cannot precede createdAt");
        }
        if (this.revokedAt == null) {
            this.revokedAt = now;
        }
    }

    @Override
    public String toString() {
        return "AuthSession[id=" + id
                + ", sessionId=" + sessionId
                + ", sessionType=" + sessionType
                + ", tokenHash=<redacted>"
                + ", expiresAt=" + expiresAt
                + ", revokedAt=" + revokedAt + "]";
    }
}
