package com.example.demo.postgres;

import com.example.demo.security.cleanup.AuthCleanupService;
import com.example.demo.security.cleanup.AuthCleanupService.CleanupSummary;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.http.Cookie;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 15 (SC-188, SC-189, SC-190, SC-191) — Validation bout-en-bout sur PostgreSQL 17 :
 * cycle complet JWT RS256, rotation, détection de rejeu, révocation immédiate, sécurité navigateur et nettoyage.
 */
class JwtTokenLifecyclePostgresIT extends AbstractJwtPostgresIT {

    private static final String PASSWORD = "PostgresJwtPassword123!";

    @Autowired
    private AuthCleanupService cleanupService;

    @Test
    void fullLoginRefreshLogoutLifecyclePersistsOnlyHashesAndImmediatelyInvalidatesJwtOnPostgres() throws Exception {
        UUID userId = fixtures.loginUser("lifecycle.pg@univ.test", "STUDENT", PASSWORD);

        JwtSessionTokens gen1 = jwtLogin("lifecycle.pg@univ.test", PASSWORD);
        assertThat(gen1.rawBody()).doesNotContain(gen1.refreshToken());
        assertThat(gen1.setCookieHeader())
                .contains("HttpOnly")
                .contains("Secure")
                .contains("SameSite=Strict")
                .contains("Path=/api/auth");

        SignedJWT jwt1 = SignedJWT.parse(gen1.accessToken());
        UUID sid = UUID.fromString(jwt1.getJWTClaimsSet().getStringClaim("sid"));
        String jti1 = jwt1.getJWTClaimsSet().getJWTID();

        // /api/auth/me avec JWT RS256 valide
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + gen1.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(userId.toString()));

        // Rotation -> génération 2, même sid, nouveau jti, aucun token brut en base
        JwtSessionTokens gen2 = jwtRefresh(gen1.refreshToken());
        SignedJWT jwt2 = SignedJWT.parse(gen2.accessToken());
        assertThat(jwt2.getJWTClaimsSet().getStringClaim("sid")).isEqualTo(sid.toString());
        assertThat(jwt2.getJWTClaimsSet().getJWTID()).isNotEqualTo(jti1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE token_hash = ?",
                Integer.class, gen1.refreshToken())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE token_hash = ?",
                Integer.class, gen2.refreshToken())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE session_id = ?",
                Integer.class, sid)).isEqualTo(2);

        // Logout révoque immédiatement la session et rend jwt2 (non expiré) immédiatement inutilisable
        CsrfTokens csrf = fetchCsrf();
        MvcResult logoutRes = mvc.perform(post("/api/auth/logout")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE, gen2.refreshToken()))
                        .header(CSRF_HEADER, csrf.token())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + gen2.accessToken()))
                .andExpect(status().isNoContent())
                .andReturn();
        assertThat(findRefreshSetCookie(logoutRes)).contains("Max-Age=0");

        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + gen2.accessToken()))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE, gen2.refreshToken()))
                        .header(CSRF_HEADER, csrf.token()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void reuseAttackRevokesOnlyCompromisedFamilyAndPersistsOnPostgres() throws Exception {
        fixtures.loginUser("replay.pg@univ.test", "STAFF", PASSWORD);

        JwtSessionTokens familyA1 = jwtLogin("replay.pg@univ.test", PASSWORD);
        JwtSessionTokens familyB = jwtLogin("replay.pg@univ.test", PASSWORD);

        JwtSessionTokens familyA2 = jwtRefresh(familyA1.refreshToken());

        // Rejeu de familyA1 -> 401 + révocation persistante de toute la famille A
        CsrfTokens csrf = fetchCsrf();
        mvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE, familyA1.refreshToken()))
                        .header(CSRF_HEADER, csrf.token()))
                .andExpect(status().isUnauthorized());

        UUID sidA = UUID.fromString(SignedJWT.parse(familyA1.accessToken()).getJWTClaimsSet().getStringClaim("sid"));
        assertThat(jdbc.queryForObject("SELECT revoked_at IS NOT NULL FROM auth_sessions WHERE session_id = ?",
                Boolean.class, sidA)).isTrue();
        assertThat(jdbc.queryForObject("SELECT revoked_at IS NOT NULL FROM refresh_token_families WHERE session_id = ?",
                Boolean.class, sidA)).isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM refresh_tokens WHERE session_id = ? AND revoked_at IS NULL",
                Integer.class, sidA)).isZero();

        // familyA2 et son JWT sont immédiatement rejetés ; familyB reste parfaitement active !
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + familyA2.accessToken()))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + familyB.accessToken()))
                .andExpect(status().isOk());
    }

    @Test
    void userDeactivationPasswordChangeAndReactivationEnforcePermanentRevocationOnPostgres() throws Exception {
        fixtures.loginUser("admin.rev.pg@univ.test", "ADMIN", PASSWORD);
        UUID targetId = fixtures.loginUser("target.rev.pg@univ.test", "STAFF", PASSWORD);
        fixtures.loginUser("other.rev.pg@univ.test", "STUDENT", PASSWORD);

        JwtSessionTokens adminTokens = jwtLogin("admin.rev.pg@univ.test", PASSWORD);
        JwtSessionTokens targetTokens = jwtLogin("target.rev.pg@univ.test", PASSWORD);
        JwtSessionTokens otherTokens = jwtLogin("other.rev.pg@univ.test", PASSWORD);

        // Désactivation -> révocation immédiate des sessions de target
        mvc.perform(put("/api/users/{id}", targetId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTokens.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"target.rev.pg@univ.test","fullName":"Target","role":"STAFF","active":false}
                                """))
                .andExpect(status().isOk());

        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + targetTokens.accessToken()))
                .andExpect(status().isUnauthorized());

        // Nouvelle connexion refusée en 403 et Refresh Token rejeté en 401 après désactivation
        CsrfTokens csrf = fetchCsrf();
        mvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(csrf.cookie())
                        .header(CSRF_HEADER, csrf.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"target.rev.pg@univ.test\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE, targetTokens.refreshToken()))
                        .header(CSRF_HEADER, csrf.token()))
                .andExpect(status().isUnauthorized());

        // Réactivation -> les anciens jetons restent définitivement révoqués
        mvc.perform(put("/api/users/{id}", targetId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTokens.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"target.rev.pg@univ.test","fullName":"Target","role":"STAFF","active":true}
                                """))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + targetTokens.accessToken()))
                .andExpect(status().isUnauthorized());

        // Suppression d'un utilisateur disposant de Refresh Tokens ayant subi une rotation (replaced_by NOT NULL)
        JwtSessionTokens rotatedTargetGen1 = jwtLogin("target.rev.pg@univ.test", PASSWORD);
        JwtSessionTokens rotatedTargetGen2 = jwtRefresh(rotatedTargetGen1.refreshToken());
        mvc.perform(delete("/api/users/{id}", targetId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTokens.accessToken()))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + rotatedTargetGen2.accessToken()))
                .andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE user_id = ?",
                Integer.class, targetId)).isZero();

        // Les autres comptes ne sont pas affectés
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + otherTokens.accessToken()))
                .andExpect(status().isOk());
    }

    @Test
    void browserSecurityCorsAndCsrfAndCleanupWorkOnPostgres17() throws Exception {
        fixtures.loginUser("clean.pg@univ.test", "STUDENT", PASSWORD);

        // Preflight CORS autorisé vs interdit
        mvc.perform(options("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, ALLOWED_ORIGIN));
        mvc.perform(options("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, "https://untrusted.pg.test")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"))
                .andExpect(status().isForbidden());

        // CSRF manquant sur login -> 403
        mvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"clean.pg@univ.test\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isForbidden());

        // Nettoyage PostgreSQL (SKIP LOCKED) : conserve la famille active, purge la famille définitivement expirée
        JwtSessionTokens activeSession = jwtLogin("clean.pg@univ.test", PASSWORD);
        jwtRefresh(activeSession.refreshToken()); // gen1 consommé + gen2 actif

        JwtSessionTokens expiredSession = jwtLogin("clean.pg@univ.test", PASSWORD);
        UUID expiredSid = UUID.fromString(
                SignedJWT.parse(expiredSession.accessToken()).getJWTClaimsSet().getStringClaim("sid"));

        // Recule la famille expirée bien au-delà de la période de grâce tout en respectant les CHECK SQL.
        jdbc.update("""
                UPDATE refresh_tokens
                SET created_at = NOW() - INTERVAL '40 days',
                    expires_at = NOW() - INTERVAL '10 days',
                    family_expires_at = NOW() - INTERVAL '5 days'
                WHERE session_id = ?
                """, expiredSid);
        jdbc.update("""
                UPDATE refresh_token_families
                SET created_at = NOW() - INTERVAL '40 days',
                    expires_at = NOW() - INTERVAL '5 days'
                WHERE session_id = ?
                """, expiredSid);
        jdbc.update("""
                UPDATE auth_sessions
                SET created_at = NOW() - INTERVAL '40 days',
                    expires_at = NOW() - INTERVAL '5 days'
                WHERE session_id = ?
                """, expiredSid);

        CleanupSummary summary = cleanupService.cleanupExpiredData();
        assertThat(summary.expiredJwtSessionsDeleted()).isEqualTo(1);
        assertThat(summary.expiredFamiliesDeleted()).isEqualTo(1);
        assertThat(summary.expiredRefreshTokensDeleted()).isEqualTo(1);

        // La famille active conserve ses 2 tokens (dont gen1 consommé pour la détection de rejeu) !
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_tokens", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token_families", Integer.class)).isEqualTo(1);
    }
}
