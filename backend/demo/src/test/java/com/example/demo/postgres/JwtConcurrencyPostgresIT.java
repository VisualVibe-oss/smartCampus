package com.example.demo.postgres;

import com.example.demo.security.cleanup.AuthCleanupService;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 15 Section D (SC-188, SC-189, SC-190, SC-191) — Concurrence réelle sur PostgreSQL 17.
 * Chaque scénario critique est répété 3 fois pour vérifier l'absence de deadlock, d'HTTP 500,
 * de double émission ou de réactivation d'une session révoquée.
 */
class JwtConcurrencyPostgresIT extends AbstractJwtPostgresIT {

    private static final String PASSWORD = "ConcurrencyPgPassword123!";

    @Autowired
    private AuthCleanupService cleanupService;

    @RepeatedTest(3)
    void concurrentRefreshWithSameTokenAllowsSingleRotationRejectsReplayAndRevokesFamily() throws Exception {
        fixtures.loginUser("race.refresh@univ.test", "STUDENT", PASSWORD);
        JwtSessionTokens initial = jwtLogin("race.refresh@univ.test", PASSWORD);
        UUID sid = UUID.fromString(SignedJWT.parse(initial.accessToken()).getJWTClaimsSet().getStringClaim("sid"));

        CsrfTokens csrf1 = fetchCsrf();
        CsrfTokens csrf2 = fetchCsrf();

        List<MvcResult> results = runConcurrently(
                () -> mvc.perform(post("/api/auth/refresh")
                                .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                                .cookie(csrf1.cookie(), new Cookie(REFRESH_COOKIE, initial.refreshToken()))
                                .header(CSRF_HEADER, csrf1.token()))
                        .andReturn(),
                () -> mvc.perform(post("/api/auth/refresh")
                                .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                                .cookie(csrf2.cookie(), new Cookie(REFRESH_COOKIE, initial.refreshToken()))
                                .header(CSRF_HEADER, csrf2.token()))
                        .andReturn());

        List<Integer> statuses = results.stream().map(r -> r.getResponse().getStatus()).toList();
        assertThat(statuses).doesNotContain(500);
        assertThat(statuses).containsExactlyInAnyOrder(200, 401);

        // Exactement une seule nouvelle génération créée (gen 1 + gen 2 = 2 lignes, aucune double génération).
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM refresh_tokens WHERE session_id = ?", Integer.class, sid))
                .isEqualTo(2);

        // Politique stricte SC-188 : le second appel détecte le rejeu et révoque toute la famille et la session !
        assertThat(jdbc.queryForObject(
                "SELECT revoked_at IS NOT NULL FROM auth_sessions WHERE session_id = ?", Boolean.class, sid))
                .isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT revoked_at IS NOT NULL FROM refresh_token_families WHERE session_id = ?", Boolean.class, sid))
                .isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM refresh_tokens WHERE session_id = ? AND revoked_at IS NULL",
                Integer.class, sid)).isZero();

        // Le JWT émis par le gagnant est immédiatement inutilisable suite à la révocation de famille.
        MvcResult winner = results.stream().filter(r -> r.getResponse().getStatus() == 200).findFirst().orElseThrow();
        JwtSessionTokens winnerTokens = extractSessionTokens(winner);
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + winnerTokens.accessToken()))
                .andExpect(status().isUnauthorized());
    }

    @RepeatedTest(3)
    void concurrentRefreshAndLogoutNeverDeadlockAndEndRevoked() throws Exception {
        fixtures.loginUser("race.logout@univ.test", "STUDENT", PASSWORD);
        JwtSessionTokens initial = jwtLogin("race.logout@univ.test", PASSWORD);
        UUID sid = UUID.fromString(SignedJWT.parse(initial.accessToken()).getJWTClaimsSet().getStringClaim("sid"));

        CsrfTokens csrf1 = fetchCsrf();
        CsrfTokens csrf2 = fetchCsrf();

        List<MvcResult> results = runConcurrently(
                () -> mvc.perform(post("/api/auth/refresh")
                                .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                                .cookie(csrf1.cookie(), new Cookie(REFRESH_COOKIE, initial.refreshToken()))
                                .header(CSRF_HEADER, csrf1.token()))
                        .andReturn(),
                () -> mvc.perform(post("/api/auth/logout")
                                .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                                .cookie(csrf2.cookie(), new Cookie(REFRESH_COOKIE, initial.refreshToken()))
                                .header(CSRF_HEADER, csrf2.token())
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + initial.accessToken()))
                        .andReturn());

        int refreshStatus = results.get(0).getResponse().getStatus();
        int logoutStatus = results.get(1).getResponse().getStatus();
        assertThat(refreshStatus).isIn(200, 401);
        assertThat(logoutStatus).isEqualTo(204);

        // État final garanti : session, famille et toutes générations révoquées (aucune réactivation).
        assertThat(jdbc.queryForObject(
                "SELECT revoked_at IS NOT NULL FROM auth_sessions WHERE session_id = ?", Boolean.class, sid))
                .isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM refresh_tokens WHERE session_id = ? AND revoked_at IS NULL",
                Integer.class, sid)).isZero();
    }

    @RepeatedTest(3)
    void concurrentRefreshAndAccountDeactivationNeverDeadlockAndEndRevoked() throws Exception {
        fixtures.loginUser("race.admin1@univ.test", "ADMIN", PASSWORD);
        UUID userId = fixtures.loginUser("race.disable@univ.test", "STUDENT", PASSWORD);

        JwtSessionTokens adminTokens = jwtLogin("race.admin1@univ.test", PASSWORD);
        JwtSessionTokens userTokens = jwtLogin("race.disable@univ.test", PASSWORD);
        UUID sid = UUID.fromString(SignedJWT.parse(userTokens.accessToken()).getJWTClaimsSet().getStringClaim("sid"));
        CsrfTokens csrf = fetchCsrf();

        List<MvcResult> results = runConcurrently(
                () -> mvc.perform(post("/api/auth/refresh")
                                .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                                .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE, userTokens.refreshToken()))
                                .header(CSRF_HEADER, csrf.token()))
                        .andReturn(),
                () -> mvc.perform(put("/api/users/{id}", userId)
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTokens.accessToken())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"email":"race.disable@univ.test","fullName":"User","role":"STUDENT","active":false}
                                        """))
                        .andReturn());

        assertThat(results.get(0).getResponse().getStatus()).isIn(200, 401);
        assertThat(results.get(1).getResponse().getStatus()).isEqualTo(200);

        assertThat(jdbc.queryForObject(
                "SELECT revoked_at IS NOT NULL FROM auth_sessions WHERE session_id = ?", Boolean.class, sid))
                .isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM refresh_tokens WHERE session_id = ? AND revoked_at IS NULL",
                Integer.class, sid)).isZero();
    }

    @RepeatedTest(3)
    void concurrentRefreshAndPasswordChangeNeverDeadlockAndEndRevoked() throws Exception {
        fixtures.loginUser("race.admin2@univ.test", "ADMIN", PASSWORD);
        UUID userId = fixtures.loginUser("race.pwd@univ.test", "STAFF", PASSWORD);

        JwtSessionTokens adminTokens = jwtLogin("race.admin2@univ.test", PASSWORD);
        JwtSessionTokens userTokens = jwtLogin("race.pwd@univ.test", PASSWORD);
        UUID sid = UUID.fromString(SignedJWT.parse(userTokens.accessToken()).getJWTClaimsSet().getStringClaim("sid"));
        CsrfTokens csrf = fetchCsrf();

        List<MvcResult> results = runConcurrently(
                () -> mvc.perform(post("/api/auth/refresh")
                                .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                                .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE, userTokens.refreshToken()))
                                .header(CSRF_HEADER, csrf.token()))
                        .andReturn(),
                () -> mvc.perform(put("/api/users/{id}", userId)
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTokens.accessToken())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"email":"race.pwd@univ.test","fullName":"User","role":"STAFF","active":true,"password":"NewChangedPwd789!"}
                                        """))
                        .andReturn());

        assertThat(results.get(0).getResponse().getStatus()).isIn(200, 401);
        assertThat(results.get(1).getResponse().getStatus()).isEqualTo(200);

        assertThat(jdbc.queryForObject(
                "SELECT revoked_at IS NOT NULL FROM auth_sessions WHERE session_id = ?", Boolean.class, sid))
                .isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM refresh_tokens WHERE session_id = ? AND revoked_at IS NULL",
                Integer.class, sid)).isZero();
    }

    @RepeatedTest(3)
    void concurrentRefreshOnTwoIndependentFamiliesBothSucceedWithoutContention() throws Exception {
        fixtures.loginUser("race.multi@univ.test", "STUDENT", PASSWORD);
        JwtSessionTokens familyA = jwtLogin("race.multi@univ.test", PASSWORD);
        JwtSessionTokens familyB = jwtLogin("race.multi@univ.test", PASSWORD);

        CsrfTokens csrfA = fetchCsrf();
        CsrfTokens csrfB = fetchCsrf();

        List<MvcResult> results = runConcurrently(
                () -> mvc.perform(post("/api/auth/refresh")
                                .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                                .cookie(csrfA.cookie(), new Cookie(REFRESH_COOKIE, familyA.refreshToken()))
                                .header(CSRF_HEADER, csrfA.token()))
                        .andReturn(),
                () -> mvc.perform(post("/api/auth/refresh")
                                .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                                .cookie(csrfB.cookie(), new Cookie(REFRESH_COOKIE, familyB.refreshToken()))
                                .header(CSRF_HEADER, csrfB.token()))
                        .andReturn());

        assertThat(results.get(0).getResponse().getStatus()).isEqualTo(200);
        assertThat(results.get(1).getResponse().getStatus()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE revoked_at IS NOT NULL", Integer.class))
                .isZero();
    }

    @RepeatedTest(3)
    void concurrentCleanupAndRefreshNeverDeadlockAndPreserveActiveFamily() throws Exception {
        fixtures.loginUser("race.cleanup@univ.test", "STUDENT", PASSWORD);
        JwtSessionTokens activeSession = jwtLogin("race.cleanup@univ.test", PASSWORD);
        JwtSessionTokens expiredSession = jwtLogin("race.cleanup@univ.test", PASSWORD);
        UUID expiredSid = UUID.fromString(
                SignedJWT.parse(expiredSession.accessToken()).getJWTClaimsSet().getStringClaim("sid"));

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

        CsrfTokens csrf = fetchCsrf();

        List<Object> results = runConcurrently(
                () -> mvc.perform(post("/api/auth/refresh")
                                .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                                .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE, activeSession.refreshToken()))
                                .header(CSRF_HEADER, csrf.token()))
                        .andReturn(),
                () -> cleanupService.cleanupExpiredData());

        MvcResult refreshRes = (MvcResult) results.get(0);
        AuthCleanupService.CleanupSummary summary = (AuthCleanupService.CleanupSummary) results.get(1);

        assertThat(refreshRes.getResponse().getStatus()).isEqualTo(200);
        assertThat(summary.expiredJwtSessionsDeleted()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token_families", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_tokens", Integer.class)).isEqualTo(2);
    }

    @SafeVarargs
    private static <T> List<T> runConcurrently(Callable<T>... tasks) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(tasks.length);
        CountDownLatch ready = new CountDownLatch(tasks.length);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new java.util.ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    return task.call();
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<T> outputs = new java.util.ArrayList<>();
            for (Future<T> future : futures) {
                outputs.add(future.get(20, TimeUnit.SECONDS));
            }
            return outputs;
        } finally {
            executor.shutdownNow();
        }
    }
}
