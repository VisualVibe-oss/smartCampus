package com.example.demo.postgres;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Fixtures SQL indépendantes des contrôleurs et des services : elles écrivent directement
 * dans le schéma, ce qui les rend insensibles aux évolutions de sécurité ou de contrat HTTP.
 */
public final class DatabaseFixtures {

    public static final Duration RESERVATION_DURATION = Duration.ofHours(168);

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;

    public DatabaseFixtures(JdbcTemplate jdbc, PasswordEncoder passwordEncoder) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
    }

    public static OffsetDateTime ts(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    /** Vide toutes les tables métier (jamais flyway_schema_history). */
    public void truncateAll() {
        jdbc.execute("TRUNCATE refresh_tokens, refresh_token_families, login_attempts, auth_sessions, reservations, room_equipments, rooms, equipments, users CASCADE");
    }

    public UUID user(String email, String role) {
        return userWithHash(email, role, "hash-de-test-non-utilisable", true);
    }

    /** Compte capable de se connecter réellement (hash BCrypt d'un mot de passe de test). */
    public UUID loginUser(String email, String role, String rawPassword) {
        return loginUser(email, "Utilisateur " + email, role, rawPassword);
    }

    /** Compte capable de se connecter réellement avec nom complet explicite. */
    public UUID loginUser(String email, String fullName, String role, String rawPassword) {
        return userWithHash(email, fullName, role, passwordEncoder.encode(rawPassword), true);
    }

    public UUID userWithHash(String email, String role, String passwordHash, boolean active) {
        return userWithHash(email, "Utilisateur " + email, role, passwordHash, active);
    }

    public UUID userWithHash(String email, String fullName, String role, String passwordHash, boolean active) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO users (id, full_name, email, password_hash, role, is_active, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, id, fullName, email, passwordHash, role, active, ts(Instant.now()));
        return id;
    }

    public UUID room(String building, String code, int capacity, boolean active) {
        return room(building, code, "Salle " + code, capacity, active);
    }

    public UUID room(String building, String code, String name, int capacity, boolean active) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO rooms (id, code, name, building, capacity, is_active) VALUES (?, ?, ?, ?, ?, ?)",
                id, code, name, building, capacity, active);
        return id;
    }

    public UUID room(String code) {
        return room("Batiment " + UUID.randomUUID().toString().substring(0, 8), code, 30, true);
    }

    public UUID equipment(String name) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO equipments (id, name) VALUES (?, ?)", id, name);
        return id;
    }

    public void equip(UUID roomId, UUID equipmentId) {
        jdbc.update("INSERT INTO room_equipments (room_id, equipment_id) VALUES (?, ?)", roomId, equipmentId);
    }

    /** Réservation CONFIRMED de 168 h exactement. */
    public UUID confirmed(UUID roomId, UUID userId, Instant startAt) {
        return reservation(roomId, userId, startAt, startAt.plus(RESERVATION_DURATION), "CONFIRMED", null);
    }

    public UUID cancelled(UUID roomId, UUID userId, Instant startAt) {
        return reservation(roomId, userId, startAt, startAt.plus(RESERVATION_DURATION), "CANCELLED", null);
    }

    public UUID revoked(UUID roomId, UUID userId, Instant startAt, UUID adminId) {
        return revoked(roomId, userId, startAt, adminId, null);
    }

    public UUID revoked(UUID roomId, UUID userId, Instant startAt, UUID adminId, String reason) {
        return reservation(roomId, userId, startAt, startAt.plus(RESERVATION_DURATION), "REVOKED", adminId, reason);
    }

    /** Insertion cohérente avec le statut (champs d'annulation/révocation renseignés si nécessaire). */
    public UUID reservation(UUID roomId, UUID userId, Instant startAt, Instant endAt, String status,
                            UUID revokedBy) {
        return reservation(roomId, userId, startAt, endAt, status, revokedBy, null);
    }

    public UUID reservation(UUID roomId, UUID userId, Instant startAt, Instant endAt, String status,
                            UUID revokedBy, String revocationReason) {
        UUID id = UUID.randomUUID();
        Instant now = Instant.now();
        jdbc.update("""
                INSERT INTO reservations (id, user_id, room_id, start_at, end_at, status,
                                          created_at, cancelled_at, revoked_by, revoked_at, revocation_reason)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, userId, roomId, ts(startAt), ts(endAt), status, ts(now),
                "CANCELLED".equals(status) ? ts(now) : null,
                "REVOKED".equals(status) ? revokedBy : null,
                "REVOKED".equals(status) ? ts(now) : null,
                "REVOKED".equals(status) ? revocationReason : null);
        return id;
    }

    /** Session d'authentification (condensat SHA-256 hexadécimal de 64 caractères). */
    public void session(UUID userId, String tokenHash, Instant expiresAt) {
        jdbc.update("INSERT INTO auth_sessions (token_hash, user_id, created_at, expires_at) VALUES (?, ?, ?, ?)",
                tokenHash, userId, ts(Instant.now()), ts(expiresAt));
    }

    public long countConfirmed(UUID roomId) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM reservations WHERE room_id = ? AND status = 'CONFIRMED'", Long.class, roomId);
        return count == null ? 0 : count;
    }
}
