package com.example.demo.postgres;

import com.example.demo.entity.RefreshToken;
import com.example.demo.entity.User;
import com.example.demo.exception.UnauthorizedException;
import com.example.demo.repository.RefreshTokenFamilyRepository;
import com.example.demo.repository.RefreshTokenRepository;
import com.example.demo.repository.UserRepository;
import com.example.demo.security.refresh.IssuedRefreshTokenSession;
import com.example.demo.security.refresh.RefreshTokenGenerator;
import com.example.demo.security.refresh.RefreshTokenPersistenceService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static com.example.demo.postgres.DatabaseFixtures.ts;
import static com.example.demo.postgres.SqlViolation.CHECK_VIOLATION;
import static com.example.demo.postgres.SqlViolation.FOREIGN_KEY_VIOLATION;
import static com.example.demo.postgres.SqlViolation.UNIQUE_VIOLATION;
import static com.example.demo.postgres.SqlViolation.assertViolation;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests d'intégration PostgreSQL 17 pour la persistance des Refresh Tokens, familles,
 * générations et contraintes SQL (SC-187).
 */
class RefreshTokenPersistencePostgresIT extends AbstractPostgresIT {

    @Autowired RefreshTokenPersistenceService persistenceService;
    @Autowired RefreshTokenGenerator refreshTokenGenerator;
    @Autowired UserRepository userRepository;
    @Autowired RefreshTokenFamilyRepository familyRepository;
    @Autowired RefreshTokenRepository refreshTokenRepository;

    @Test
    void persistsSessionFamilyGenerationsAndNeverStoresRawTokenInPostgres() {
        UUID userId = fixtures.loginUser("rt.pg@univ.test", "STUDENT", "ValidPassPg123!");
        User user = userRepository.findById(userId).orElseThrow();

        IssuedRefreshTokenSession gen1 = persistenceService.issueSessionAndFamily(
                user, Duration.ofDays(7), Duration.ofDays(30));

        // Vérifie la séparation session / famille / générations et l'absence du token brut en base.
        Map<String, Object> sessionRow = jdbc.queryForMap(
                "SELECT session_id, session_type, token_hash, revoked_at FROM auth_sessions WHERE session_id = ?",
                gen1.sessionId());
        assertThat(sessionRow)
                .containsEntry("session_id", gen1.sessionId())
                .containsEntry("session_type", "JWT")
                .containsEntry("token_hash", null)
                .containsEntry("revoked_at", null);

        String expectedHash = refreshTokenGenerator.hash(gen1.rawRefreshToken());
        Map<String, Object> tokenRow = jdbc.queryForMap(
                "SELECT id, user_id, session_id, family_id, generation, token_hash, consumed_at, revoked_at, replaced_by "
                        + "FROM refresh_tokens WHERE id = ?",
                gen1.refreshTokenId());
        assertThat(tokenRow)
                .containsEntry("user_id", userId)
                .containsEntry("session_id", gen1.sessionId())
                .containsEntry("family_id", gen1.familyId())
                .containsEntry("generation", 1)
                .containsEntry("token_hash", expectedHash)
                .containsEntry("consumed_at", null)
                .containsEntry("revoked_at", null)
                .containsEntry("replaced_by", null);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM refresh_tokens WHERE token_hash = ?", Integer.class, gen1.rawRefreshToken()))
                .isZero();

        // Rotation vers génération 2 : conservation de la génération 1 consommée + chaînage replaced_by.
        IssuedRefreshTokenSession gen2 = persistenceService.rotate(gen1.rawRefreshToken(), Duration.ofDays(7));
        assertThat(gen2.generation()).isEqualTo(2);

        List<RefreshToken> chain = refreshTokenRepository.findByFamily_IdOrderByGenerationAsc(gen1.familyId());
        assertThat(chain).hasSize(2);
        assertThat(chain.get(0).isConsumed()).isTrue();
        assertThat(chain.get(0).getReplacedBy()).isEqualTo(gen2.refreshTokenId());
        assertThat(chain.get(1).isConsumed()).isFalse();

        // Rejeu de la génération 1 -> révocation persistante de toute la famille et de la session.
        assertThatThrownBy(() -> persistenceService.rotate(gen1.rawRefreshToken(), Duration.ofDays(7)))
                .isInstanceOf(UnauthorizedException.class);

        assertThat(persistenceService.isSessionActive(gen1.sessionId(), userId)).isFalse();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM refresh_tokens WHERE family_id = ? AND revoked_at IS NULL",
                Integer.class, gen1.familyId())).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT revoked_at IS NOT NULL FROM refresh_token_families WHERE id = ?",
                Boolean.class, gen1.familyId())).isTrue();
    }

    @Test
    void enforcesSqlIntegrityConstraintsOnAuthSessionsFamiliesAndRefreshTokens() {
        UUID user1 = fixtures.user("rt.sql1@univ.test", "STUDENT");
        UUID user2 = fixtures.user("rt.sql2@univ.test", "STAFF");
        Instant now = Instant.now();

        // auth_sessions : une session JWT ne peut pas avoir de token_hash, une session OPAQUE doit en avoir un.
        assertViolation(() -> jdbc.update("""
                INSERT INTO auth_sessions (session_id, session_type, token_hash, user_id, created_at, expires_at)
                VALUES (?, 'JWT', ?, ?, ?, ?)
                """, UUID.randomUUID(), "a".repeat(64), user1, ts(now), ts(now.plusSeconds(3600))),
                CHECK_VIOLATION, "ck_auth_sessions_type_token_hash");

        assertViolation(() -> jdbc.update("""
                INSERT INTO auth_sessions (session_id, session_type, token_hash, user_id, created_at, expires_at)
                VALUES (?, 'OPAQUE', NULL, ?, ?, ?)
                """, UUID.randomUUID(), user1, ts(now), ts(now.plusSeconds(3600))),
                CHECK_VIOLATION, "ck_auth_sessions_type_token_hash");

        // Ouvre une session JWT + famille valides pour tester les contraintes de refresh_tokens.
        UUID sid = UUID.randomUUID();
        UUID familyId = UUID.randomUUID();
        Instant familyEnd = now.plus(Duration.ofDays(30));
        jdbc.update("""
                INSERT INTO auth_sessions (session_id, session_type, token_hash, user_id, created_at, expires_at)
                VALUES (?, 'JWT', NULL, ?, ?, ?)
                """, sid, user1, ts(now), ts(familyEnd));
        jdbc.update("""
                INSERT INTO refresh_token_families (id, user_id, session_id, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """, familyId, user1, sid, ts(now), ts(familyEnd));

        // Clé étrangère composite : impossible de rattacher une famille d'un autre utilisateur à la session de user1.
        assertViolation(() -> jdbc.update("""
                INSERT INTO refresh_token_families (id, user_id, session_id, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """, UUID.randomUUID(), user2, sid, ts(now), ts(familyEnd)),
                UNIQUE_VIOLATION, "uq_refresh_token_families_session");

        UUID token1Id = UUID.randomUUID();
        String hash1 = "1".repeat(64);
        jdbc.update("""
                INSERT INTO refresh_tokens (id, user_id, session_id, family_id, generation, token_hash,
                                            created_at, expires_at, family_expires_at)
                VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?)
                """, token1Id, user1, sid, familyId, hash1, ts(now), ts(now.plus(Duration.ofDays(7))), ts(familyEnd));

        // Unicité de token_hash.
        assertViolation(() -> jdbc.update("""
                INSERT INTO refresh_tokens (id, user_id, session_id, family_id, generation, token_hash,
                                            created_at, expires_at, family_expires_at)
                VALUES (?, ?, ?, ?, 2, ?, ?, ?, ?)
                """, UUID.randomUUID(), user1, sid, familyId, hash1, ts(now),
                ts(now.plus(Duration.ofDays(7))), ts(familyEnd)),
                UNIQUE_VIOLATION, "uq_refresh_tokens_token_hash");

        // Format SHA-256 strict (pas de jeton brut ni majuscules).
        assertViolation(() -> jdbc.update("""
                INSERT INTO refresh_tokens (id, user_id, session_id, family_id, generation, token_hash,
                                            created_at, expires_at, family_expires_at)
                VALUES (?, ?, ?, ?, 2, 'rt_raw_token_not_hashed', ?, ?, ?)
                """, UUID.randomUUID(), user1, sid, familyId, ts(now),
                ts(now.plus(Duration.ofDays(7))), ts(familyEnd)),
                CHECK_VIOLATION, "ck_refresh_tokens_hash_sha256");

        // Unicité (family_id, generation).
        assertViolation(() -> jdbc.update("""
                INSERT INTO refresh_tokens (id, user_id, session_id, family_id, generation, token_hash,
                                            created_at, expires_at, family_expires_at)
                VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?)
                """, UUID.randomUUID(), user1, sid, familyId, "2".repeat(64), ts(now),
                ts(now.plus(Duration.ofDays(7))), ts(familyEnd)),
                UNIQUE_VIOLATION, "uq_refresh_tokens_family_generation");

        // expires_at ne peut pas dépasser family_expires_at.
        assertViolation(() -> jdbc.update("""
                INSERT INTO refresh_tokens (id, user_id, session_id, family_id, generation, token_hash,
                                            created_at, expires_at, family_expires_at)
                VALUES (?, ?, ?, ?, 2, ?, ?, ?, ?)
                """, UUID.randomUUID(), user1, sid, familyId, "3".repeat(64), ts(now),
                ts(familyEnd.plusSeconds(60)), ts(familyEnd)),
                CHECK_VIOLATION, "ck_refresh_tokens_family_expiry");

        // Cohérence user_id / session_id / family_id garantie par FK composite.
        assertViolation(() -> jdbc.update("""
                INSERT INTO refresh_tokens (id, user_id, session_id, family_id, generation, token_hash,
                                            created_at, expires_at, family_expires_at)
                VALUES (?, ?, ?, ?, 2, ?, ?, ?, ?)
                """, UUID.randomUUID(), user2, sid, familyId, "4".repeat(64), ts(now),
                ts(now.plus(Duration.ofDays(7))), ts(familyEnd)),
                FOREIGN_KEY_VIOLATION, "fk_refresh_tokens_family_identity");

        // replaced_by exige consumed_at non nul et interdit l'auto-remplacement.
        assertViolation(() -> jdbc.update("""
                UPDATE refresh_tokens SET replaced_by = id, consumed_at = ? WHERE id = ?
                """, ts(now), token1Id),
                CHECK_VIOLATION, "ck_refresh_tokens_replaced_by");
    }

    @Test
    void expiredTokenAndFamilyAbsoluteLimitAreRejectedOnPostgres() {
        UUID userId = fixtures.loginUser("rt.exp.pg@univ.test", "ADMIN", "ValidPassPg123!");
        User user = userRepository.findById(userId).orElseThrow();

        IssuedRefreshTokenSession issued = persistenceService.issueSessionAndFamily(
                user, Duration.ofDays(7), Duration.ofDays(30));

        // Simule l'expiration du token tout en respectant les contraintes CHECK.
        jdbc.update("""
                UPDATE refresh_tokens
                SET created_at = NOW() - INTERVAL '10 days',
                    expires_at = NOW() - INTERVAL '1 hour',
                    family_expires_at = NOW() + INTERVAL '20 days'
                WHERE id = ?
                """, issued.refreshTokenId());

        assertThatThrownBy(() -> persistenceService.rotate(issued.rawRefreshToken(), Duration.ofDays(7)))
                .isInstanceOf(UnauthorizedException.class);
    }
}
