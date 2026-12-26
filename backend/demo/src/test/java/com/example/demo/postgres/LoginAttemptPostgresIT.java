package com.example.demo.postgres;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.demo.service.LoginAttemptService;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Validation PostgreSQL 17 du suivi persistant des échecs consécutifs de connexion (SC-4, SC-8, SC-9).
 */
class LoginAttemptPostgresIT extends AbstractPostgresIT {

    private static final String EMAIL = "attempts.pg@univ.test";
    private static final String PASSWORD = "ValidPasswordPg123!";
    private static final String GENERIC_ERROR = "Adresse e-mail ou mot de passe incorrect.";

    @Autowired
    private LoginAttemptService loginAttemptService;

    private Logger securityAuditLogger;
    private ListAppender<ILoggingEvent> securityAppender;

    @BeforeEach
    void attachSecurityAppender() {
        securityAuditLogger = (Logger) LoggerFactory.getLogger(LoginAttemptService.SECURITY_AUDIT_LOGGER_NAME);
        securityAppender = new ListAppender<>();
        securityAppender.start();
        securityAuditLogger.addAppender(securityAppender);
    }

    @AfterEach
    void detachSecurityAppender() {
        securityAuditLogger.detachAppender(securityAppender);
        securityAppender.stop();
    }

    @Test
    void threeConsecutiveFailuresPersistAcrossRollbacksLogSecurityEventAndResetOnSuccess() throws Exception {
        fixtures.loginUser(EMAIL, "STUDENT", PASSWORD);

        for (int attempt = 1; attempt <= 3; attempt++) {
            mvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"%s\",\"password\":\"WrongPassword%d!\"}".formatted(EMAIL, attempt)))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.message").value(GENERIC_ERROR));
        }

        Integer persistedFailures = jdbc.queryForObject(
                "SELECT consecutive_failures FROM login_attempts", Integer.class);
        assertThat(persistedFailures).isEqualTo(3);

        List<ILoggingEvent> warnings = securityAppender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .toList();
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0).getFormattedMessage())
                .contains("consecutiveFailures=3")
                .doesNotContain(EMAIL)
                .doesNotContain("WrongPassword");

        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(EMAIL, PASSWORD)))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM login_attempts", Integer.class)).isZero();
    }

    @Test
    void concurrentFailedLoginsOnPostgresPreserveExactCount() throws Exception {
        fixtures.loginUser(EMAIL, "STUDENT", PASSWORD);

        int threads = 8;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                Callable<Integer> task = () -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    return loginAttemptService.recordFailure(EMAIL, LoginAttemptService.FailureReason.INVALID_CREDENTIALS);
                };
                futures.add(executor.submit(task));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Integer> results = new ArrayList<>();
            for (Future<Integer> future : futures) {
                results.add(future.get(15, TimeUnit.SECONDS));
            }
            assertThat(results).containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6, 7, 8);
        } finally {
            executor.shutdownNow();
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM login_attempts", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT consecutive_failures FROM login_attempts", Integer.class))
                .isEqualTo(threads);
    }
}
