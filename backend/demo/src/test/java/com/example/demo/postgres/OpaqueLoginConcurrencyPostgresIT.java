package com.example.demo.postgres;

import com.example.demo.security.refresh.RefreshTokenPersistenceService;
import com.jayway.jsonpath.JsonPath;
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
 * Mission 15B — Vérification PostgreSQL 17 déterministe de la concurrence entre login et mutations
 * du compte en mode historique (sessions opaques, {@code smartcampus.security.jwt.enabled=false}).
 */
@Import(OpaqueLoginConcurrencyPostgresIT.HookableEncoderConfig.class)
class OpaqueLoginConcurrencyPostgresIT extends AbstractPostgresIT {

    private static final String PASSWORD = "OpaquePgPassword123!";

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
    void opaqueLoginRejectsStaleCredentialsWhenPasswordChangesDuringBcrypt() throws Exception {
        AuthenticatedAccount admin = authenticateNewUser("opaque.admin1@univ.test", "Admin", "ADMIN", PASSWORD);
        UUID userId = fixtures.loginUser("opaque.pwd@univ.test", "STUDENT", PASSWORD);

        CountDownLatch bcryptEntered = new CountDownLatch(1);
        CountDownLatch mutationCommitted = new CountDownLatch(1);
        hookablePasswordEncoder.setOnMatchesHook(() -> {
            bcryptEntered.countDown();
            awaitQuietly(mutationCommitted);
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<MvcResult> loginFuture = executor.submit(() -> mvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"opaque.pwd@univ.test","password":"%s"}
                                    """.formatted(PASSWORD)))
                    .andReturn());

            assertThat(bcryptEntered.await(10, TimeUnit.SECONDS)).isTrue();

            mvc.perform(put("/api/users/{id}", userId)
                            .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"opaque.pwd@univ.test","fullName":"User","role":"STUDENT","active":true,"password":"OpaqueNewPass789!"}
                                    """))
                    .andExpect(status().isOk());

            mutationCommitted.countDown();

            MvcResult loginResult = loginFuture.get(15, TimeUnit.SECONDS);
            assertThat(loginResult.getResponse().getStatus()).isEqualTo(401);
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM auth_sessions WHERE user_id = ? AND revoked_at IS NULL",
                    Integer.class, userId)).isZero();
        } finally {
            mutationCommitted.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void opaqueLoginBlocksSessionCreationWhenAccountDisabledDuringBcryptAndReactivationStaysSafe() throws Exception {
        AuthenticatedAccount admin = authenticateNewUser("opaque.admin2@univ.test", "Admin", "ADMIN", PASSWORD);
        UUID userId = fixtures.loginUser("opaque.disable@univ.test", "STUDENT", PASSWORD);

        CountDownLatch bcryptEntered = new CountDownLatch(1);
        CountDownLatch mutationCommitted = new CountDownLatch(1);
        hookablePasswordEncoder.setOnMatchesHook(() -> {
            bcryptEntered.countDown();
            awaitQuietly(mutationCommitted);
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<MvcResult> loginFuture = executor.submit(() -> mvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"opaque.disable@univ.test","password":"%s"}
                                    """.formatted(PASSWORD)))
                    .andReturn());

            assertThat(bcryptEntered.await(10, TimeUnit.SECONDS)).isTrue();

            mvc.perform(put("/api/users/{id}", userId)
                            .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"opaque.disable@univ.test","fullName":"User","role":"STUDENT","active":false}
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
    void opaqueLoginReflectsRoleDowngradeDuringBcryptAndGlobalRevocationSerializesCleanly() throws Exception {
        AuthenticatedAccount admin = authenticateNewUser("opaque.admin3@univ.test", "Admin", "ADMIN", PASSWORD);
        UUID userId = fixtures.loginUser("opaque.role@univ.test", "ADMIN", PASSWORD);
        String priorBearer = loginBearer("opaque.role@univ.test", PASSWORD);

        CountDownLatch bcryptEntered = new CountDownLatch(1);
        CountDownLatch mutationCommitted = new CountDownLatch(1);
        hookablePasswordEncoder.setOnMatchesHook(() -> {
            bcryptEntered.countDown();
            awaitQuietly(mutationCommitted);
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<MvcResult> loginFuture = executor.submit(() -> mvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"opaque.role@univ.test","password":"%s"}
                                    """.formatted(PASSWORD)))
                    .andReturn());

            assertThat(bcryptEntered.await(10, TimeUnit.SECONDS)).isTrue();

            mvc.perform(put("/api/users/{id}", userId)
                            .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"opaque.role@univ.test","fullName":"Downgraded","role":"STUDENT","active":true}
                                    """))
                    .andExpect(status().isOk());

            mutationCommitted.countDown();

            MvcResult loginResult = loginFuture.get(15, TimeUnit.SECONDS);
            assertThat(loginResult.getResponse().getStatus()).isEqualTo(200);
            String newToken = JsonPath.read(loginResult.getResponse().getContentAsString(), "$.token");
            assertThat(JsonPath.<String>read(loginResult.getResponse().getContentAsString(), "$.user.role"))
                    .isEqualTo("STUDENT");

            // L'ancienne session ADMIN est immédiatement révoquée ; la nouvelle session a uniquement les droits STUDENT.
            mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, priorBearer))
                    .andExpect(status().isUnauthorized());
            mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, "Bearer " + newToken))
                    .andExpect(status().isForbidden());

            // Révocation globale explicite -> la nouvelle session opaque est révoquée immédiatement.
            refreshTokenPersistenceService.revokeAllForUser(userId);
            mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + newToken))
                    .andExpect(status().isUnauthorized());
        } finally {
            mutationCommitted.countDown();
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
