package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Connexion réelle, persistance de la session opaque et invalidation sur PostgreSQL 17. */
class AuthenticationPostgresIT extends AbstractPostgresIT {

    private static final String EMAIL = "etudiant.postgres@univ.test";
    private static final String PASSWORD = "mot-de-passe-de-test-1";

    @Test
    void loginPersistsAnOpaqueSessionWhichLogoutInvalidates() throws Exception {
        UUID userId = fixtures.loginUser(EMAIL, "STUDENT", PASSWORD);

        String body = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(EMAIL, PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.user.id").value(userId.toString()))
                .andExpect(jsonPath("$.user.password").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        String token = JsonPath.read(body, "$.token");

        // Session persistée : seul le condensat SHA-256 existe en base, jamais le jeton.
        List<Map<String, Object>> sessions = jdbc.queryForList(
                "SELECT token_hash, user_id, created_at, expires_at FROM auth_sessions");
        assertThat(sessions).hasSize(1);
        assertThat(sessions.get(0)).containsEntry("user_id", userId)
                .containsEntry("token_hash", sha256Hex(token));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_sessions WHERE token_hash = ?", Integer.class,
                token)).isZero();
        assertThat(jdbc.queryForObject("SELECT expires_at > created_at FROM auth_sessions", Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT expires_at > NOW() FROM auth_sessions", Boolean.class)).isTrue();

        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(EMAIL));

        mvc.perform(post("/api/auth/logout").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().is2xxSuccessful());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_sessions", Integer.class)).isZero();
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void wrongPasswordCreatesNoSession() throws Exception {
        fixtures.loginUser(EMAIL, "STUDENT", PASSWORD);

        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"incorrect-12345\"}".formatted(EMAIL)))
                .andExpect(status().isUnauthorized());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_sessions", Integer.class)).isZero();
    }

    @Test
    void loginIsCaseInsensitiveOnEmailAndExpiredSessionsAreRejected() throws Exception {
        UUID userId = fixtures.loginUser(EMAIL, "STAFF", PASSWORD);

        String body = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(EMAIL.toUpperCase(), PASSWORD)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String token = JsonPath.read(body, "$.token");

        // Expiration : created_at est reculé pour respecter ck_auth_sessions_expiry_after_creation.
        jdbc.update("UPDATE auth_sessions SET created_at = NOW() - INTERVAL '2 hours', "
                + "expires_at = NOW() - INTERVAL '1 hour' WHERE user_id = ?", userId);

        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void anExpiredSessionFixtureIsPurgedByTheNextLogin() throws Exception {
        UUID userId = fixtures.loginUser(EMAIL, "ADMIN", PASSWORD);
        fixtures.session(userId, "c".repeat(64), Instant.now().plusSeconds(3600));
        jdbc.update("UPDATE auth_sessions SET created_at = NOW() - INTERVAL '3 hours', "
                + "expires_at = NOW() - INTERVAL '2 hours'");

        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(EMAIL, PASSWORD)))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForList("SELECT token_hash FROM auth_sessions", String.class))
                .hasSize(1).doesNotContain("c".repeat(64));
    }

    private static String sha256Hex(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
