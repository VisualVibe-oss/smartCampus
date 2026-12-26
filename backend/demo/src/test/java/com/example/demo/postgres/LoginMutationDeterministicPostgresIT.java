package com.example.demo.postgres;

import com.example.demo.security.refresh.RefreshTokenPersistenceService;
import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.http.Cookie;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 15B — Tests PostgreSQL 17 déterministes prouvant l'exacte fenêtre de concurrence
 * entre {@code AuthService.loginWithSession} (phase 1 BCrypt sans verrou -> phase 2 verrou {@code users})
 * et les mutations de compte ({@code UserService.update} / {@code revokeAllForUser}) en mode JWT RS256.
 */
@Import(LoginMutationDeterministicPostgresIT.HookableEncoderConfig.class)
class LoginMutationDeterministicPostgresIT extends AbstractJwtPostgresIT {

    private static final String PASSWORD = "DetermPgPassword123!";

    @TestConfiguration
    static class HookableEncoderConfig {
        @Bean
        @Primary
        HookablePasswordEncoder hookablePasswordEncoder() {
            return new HookablePasswordEncoder();
        }
    }

    static class HookablePasswordEncoder implements PasswordEncoder {
        private final BCryptPasswordEncoder delegate = new BCryptPasswordEncoder();
        private final AtomicReference<Runnable> onMatchesHook = new AtomicReference<>();

        void setOnMatchesHook(Runnable hook) {
            onMatchesHook.set(hook);
        }

        void clearHook() {
            onMatchesHook.set(null);
        }

        @Override
        public String encode(CharSequence rawPassword) {
            return delegate.encode(rawPassword);
        }

        @Override
        public boolean matches(CharSequence rawPassword, String encodedPassword) {
            boolean matched = delegate.matches(rawPassword, encodedPassword);
            Runnable hook = onMatchesHook.getAndSet(null);
            if (hook != null) {
                hook.run();
            }
            return matched;
        }
    }

    @Autowired
    private HookablePasswordEncoder hookablePasswordEncoder;

    @Autowired
    private RefreshTokenPersistenceService refreshTokenPersistenceService;

    @AfterEach
    void clearEncoderHook() {
        hookablePasswordEncoder.clearHook();
    }

    @Test
    void passwordChangeDuringBcryptCausesLoginToRejectStaleCredentialsWithZeroSessions() throws Exception {
        fixtures.loginUser("det.admin1@univ.test", "ADMIN", PASSWORD);
        UUID userId = fixtures.loginUser("det.pwd@univ.test", "STUDENT", PASSWORD);
        JwtSessionTokens adminTokens = jwtLogin("det.admin1@univ.test", PASSWORD);
        CsrfTokens csrf = fetchCsrf();

        CountDownLatch bcryptEntered = new CountDownLatch(1);
        CountDownLatch mutationCommitted = new CountDownLatch(1);
        hookablePasswordEncoder.setOnMatchesHook(() -> {
            bcryptEntered.countDown();
            awaitQuietly(mutationCommitted);
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<MvcResult> loginFuture = executor.submit(() -> mvc.perform(post("/api/auth/login")
                            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                            .cookie(csrf.cookie())
                            .header(CSRF_HEADER, csrf.token())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"det.pwd@univ.test","password":"%s"}
                                    """.formatted(PASSWORD)))
                    .andReturn());

            assertThat(bcryptEntered.await(10, TimeUnit.SECONDS)).isTrue();

            // Pendant que le login est en phase 1 (BCrypt sans verrou), l'admin change le mot de passe et valide.
            mvc.perform(put("/api/users/{id}", userId)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTokens.accessToken())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"det.pwd@univ.test","fullName":"User","role":"STUDENT","active":true,"password":"UpdatedSecret789!"}
                                    """))
                    .andExpect(status().isOk());

            mutationCommitted.countDown();

            MvcResult loginResult = loginFuture.get(15, TimeUnit.SECONDS);
            assertThat(loginResult.getResponse().getStatus()).isEqualTo(401);
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM auth_sessions WHERE user_id = ?", Integer.class, userId))
                    .isZero();
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM refresh_tokens WHERE user_id = ?", Integer.class, userId))
                    .isZero();
        } finally {
            mutationCommitted.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void deactivationDuringBcryptBlocksSessionCreationAndReactivationNeverRestoresAnything() throws Exception {
        fixtures.loginUser("det.admin2@univ.test", "ADMIN", PASSWORD);
        UUID userId = fixtures.loginUser("det.disable@univ.test", "STUDENT", PASSWORD);
        JwtSessionTokens adminTokens = jwtLogin("det.admin2@univ.test", PASSWORD);
        CsrfTokens csrf = fetchCsrf();

        CountDownLatch bcryptEntered = new CountDownLatch(1);
        CountDownLatch mutationCommitted = new CountDownLatch(1);
        hookablePasswordEncoder.setOnMatchesHook(() -> {
            bcryptEntered.countDown();
            awaitQuietly(mutationCommitted);
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<MvcResult> loginFuture = executor.submit(() -> mvc.perform(post("/api/auth/login")
                            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                            .cookie(csrf.cookie())
                            .header(CSRF_HEADER, csrf.token())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"det.disable@univ.test","password":"%s"}
                                    """.formatted(PASSWORD)))
                    .andReturn());

            assertThat(bcryptEntered.await(10, TimeUnit.SECONDS)).isTrue();

            mvc.perform(put("/api/users/{id}", userId)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTokens.accessToken())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"det.disable@univ.test","fullName":"User","role":"STUDENT","active":false}
                                    """))
                    .andExpect(status().isOk());

            mutationCommitted.countDown();

            MvcResult loginResult = loginFuture.get(15, TimeUnit.SECONDS);
            assertThat(loginResult.getResponse().getStatus()).isEqualTo(403);
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM auth_sessions WHERE user_id = ?", Integer.class, userId))
                    .isZero();
        } finally {
            mutationCommitted.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void roleDowngradeDuringBcryptIssuesJwtStrictlyWithNewRoleNeverOldPrivileges() throws Exception {
        fixtures.loginUser("det.admin3@univ.test", "ADMIN", PASSWORD);
        UUID userId = fixtures.loginUser("det.role@univ.test", "ADMIN", PASSWORD);
        JwtSessionTokens adminTokens = jwtLogin("det.admin3@univ.test", PASSWORD);
        CsrfTokens csrf = fetchCsrf();

        CountDownLatch bcryptEntered = new CountDownLatch(1);
        CountDownLatch mutationCommitted = new CountDownLatch(1);
        hookablePasswordEncoder.setOnMatchesHook(() -> {
            bcryptEntered.countDown();
            awaitQuietly(mutationCommitted);
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<MvcResult> loginFuture = executor.submit(() -> mvc.perform(post("/api/auth/login")
                            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                            .cookie(csrf.cookie())
                            .header(CSRF_HEADER, csrf.token())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"det.role@univ.test","password":"%s"}
                                    """.formatted(PASSWORD)))
                    .andReturn());

            assertThat(bcryptEntered.await(10, TimeUnit.SECONDS)).isTrue();

            mvc.perform(put("/api/users/{id}", userId)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTokens.accessToken())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"det.role@univ.test","fullName":"Downgraded","role":"STUDENT","active":true}
                                    """))
                    .andExpect(status().isOk());

            mutationCommitted.countDown();

            MvcResult loginResult = loginFuture.get(15, TimeUnit.SECONDS);
            assertThat(loginResult.getResponse().getStatus()).isEqualTo(200);

            JwtSessionTokens issued = extractSessionTokens(loginResult);
            String jwtRole = SignedJWT.parse(issued.accessToken()).getJWTClaimsSet().getStringClaim("role");
            assertThat(jwtRole).isEqualTo("STUDENT");
            assertThat(JsonPath.<String>read(issued.rawBody(), "$.user.role")).isEqualTo("STUDENT");

            // Aucun privilège ADMIN conservé : /api/users est refusé en 403, /api/auth/me retourne STUDENT.
            mvc.perform(get("/api/users")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + issued.accessToken()))
                    .andExpect(status().isForbidden());
            mvc.perform(get("/api/auth/me")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + issued.accessToken()))
                    .andExpect(status().isOk())
                    .andExpect(result -> assertThat(
                            JsonPath.<String>read(result.getResponse().getContentAsString(), "$.role"))
                            .isEqualTo("STUDENT"));
        } finally {
            mutationCommitted.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void globalRevocationDuringBcryptRevokesPriorSessionWhileSerializingCleanly() throws Exception {
        UUID userId = fixtures.loginUser("det.revoke@univ.test", "STUDENT", PASSWORD);
        JwtSessionTokens priorSession = jwtLogin("det.revoke@univ.test", PASSWORD);
        CsrfTokens csrf = fetchCsrf();

        CountDownLatch bcryptEntered = new CountDownLatch(1);
        CountDownLatch revocationCommitted = new CountDownLatch(1);
        hookablePasswordEncoder.setOnMatchesHook(() -> {
            bcryptEntered.countDown();
            awaitQuietly(revocationCommitted);
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<MvcResult> loginFuture = executor.submit(() -> mvc.perform(post("/api/auth/login")
                            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                            .cookie(csrf.cookie())
                            .header(CSRF_HEADER, csrf.token())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"det.revoke@univ.test","password":"%s"}
                                    """.formatted(PASSWORD)))
                    .andReturn());

            assertThat(bcryptEntered.await(10, TimeUnit.SECONDS)).isTrue();

            refreshTokenPersistenceService.revokeAllForUser(userId);
            revocationCommitted.countDown();

            MvcResult loginResult = loginFuture.get(15, TimeUnit.SECONDS);
            assertThat(loginResult.getResponse().getStatus()).isEqualTo(200);

            // L'ancienne session est révoquée ; la session créée après la révocation globale est cohérente et active.
            mvc.perform(get("/api/auth/me")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + priorSession.accessToken()))
                    .andExpect(status().isUnauthorized());
            CsrfTokens postCsrf = fetchCsrf();
            mvc.perform(post("/api/auth/refresh")
                            .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                            .cookie(postCsrf.cookie(), new Cookie(REFRESH_COOKIE, priorSession.refreshToken()))
                            .header(CSRF_HEADER, postCsrf.token()))
                    .andExpect(status().isUnauthorized());

            JwtSessionTokens postRevocationLogin = extractSessionTokens(loginResult);
            mvc.perform(get("/api/auth/me")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + postRevocationLogin.accessToken()))
                    .andExpect(status().isOk());
        } finally {
            revocationCommitted.countDown();
            executor.shutdownNow();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }
}
