package com.example.demo;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.demo.dto.LoginRequest;
import com.example.demo.entity.Role;
import com.example.demo.exception.UnauthorizedException;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.LoginAttemptRepository;
import com.example.demo.repository.UserRepository;
import com.example.demo.service.AuthService;
import com.example.demo.service.LoginAttemptService;
import com.jayway.jsonpath.JsonPath;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Tests complets du suivi des échecs consécutifs de connexion (SC-4, SC-8, SC-9).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-login-attempts-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "smartcampus.auth.login-attempts.security-log-threshold=3",
        "smartcampus.auth.login-attempts.retention=PT1H",
        "smartcampus.auth.login-attempts.max-entries=5"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LoginAttemptTrackingTests {

    private static final Instant INITIAL_INSTANT = Instant.parse("2026-12-26T10:00:00Z");
    private static final String GENERIC_ERROR = "Adresse e-mail ou mot de passe incorrect.";
    private static final String DISABLED_ERROR = "Ce compte est désactivé. Contactez l'administration.";

    @TestConfiguration
    static class ClockTestConfig {
        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(INITIAL_INSTANT);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired AuthService authService;
    @Autowired LoginAttemptService loginAttemptService;
    @Autowired LoginAttemptRepository loginAttemptRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired UserRepository userRepository;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired MutableClock mutableClock;
    @Autowired Clock injectedClock;

    private SecurityTestSupport security;
    private Logger securityAuditLogger;
    private Logger rootLogger;
    private ListAppender<ILoggingEvent> securityAppender;
    private ListAppender<ILoggingEvent> rootAppender;

    @BeforeEach
    void setUp() {
        mutableClock.setInstant(INITIAL_INSTANT);
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        loginAttemptRepository.deleteAll();
        authSessionRepository.deleteAll();
        userRepository.deleteAll();

        securityAuditLogger = (Logger) LoggerFactory.getLogger(LoginAttemptService.SECURITY_AUDIT_LOGGER_NAME);
        securityAppender = new ListAppender<>();
        securityAppender.start();
        securityAuditLogger.addAppender(securityAppender);

        rootLogger = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        rootAppender = new ListAppender<>();
        rootAppender.start();
        rootLogger.addAppender(rootAppender);
    }

    @AfterEach
    void tearDown() {
        securityAuditLogger.detachAppender(securityAppender);
        securityAppender.stop();
        rootLogger.detachAppender(rootAppender);
        rootAppender.stop();
    }

    @Test
    void firstFailureRecordsOneAndEmitsNoSecurityEvent() throws Exception {
        security.seedUser("amina@univ.test", "ValidPass123!", "Amina Benali", Role.STUDENT, true);

        postLogin("amina@univ.test", "WrongPass1!")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value(GENERIC_ERROR));

        assertThat(loginAttemptService.getConsecutiveFailures("amina@univ.test")).isEqualTo(1);
        assertThat(securityWarnEvents()).isEmpty();
    }

    @Test
    void secondFailureRecordsTwoAcrossNormalizedVariantsAndEmitsNoSecurityEvent() throws Exception {
        security.seedUser("amina@univ.test", "ValidPass123!", "Amina Benali", Role.STUDENT, true);

        postLogin("amina@univ.test", "WrongPass1!").andExpect(status().isUnauthorized());
        postLogin("  AMINA@UNIV.TEST  ", "WrongPass2!")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value(GENERIC_ERROR));

        assertThat(loginAttemptService.getConsecutiveFailures("amina@univ.test")).isEqualTo(2);
        assertThat(loginAttemptRepository.count()).isEqualTo(1);
        assertThat(securityWarnEvents()).isEmpty();
    }

    @Test
    void thirdConsecutiveFailureLogsSecurityEventWithGenericResponse() throws Exception {
        security.seedUser("amina@univ.test", "ValidPass123!", "Amina Benali", Role.STUDENT, true);

        postLogin("amina@univ.test", "WrongPass1!").andExpect(status().isUnauthorized());
        postLogin("AMINA@univ.test", "WrongPass2!").andExpect(status().isUnauthorized());
        postLogin("  amina@UNIV.test ", "WrongPass3!")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value(GENERIC_ERROR));

        assertThat(loginAttemptService.getConsecutiveFailures("amina@univ.test")).isEqualTo(3);
        List<ILoggingEvent> warnings = securityWarnEvents();
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0).getFormattedMessage())
                .contains("SECURITY_EVENT")
                .contains("event=CONSECUTIVE_LOGIN_FAILURES")
                .contains("consecutiveFailures=3")
                .contains("threshold=3")
                .contains("reason=INVALID_CREDENTIALS")
                .contains("identifierRef=sha256:");
    }

    @Test
    void successfulLoginAfterMultipleFailuresStillSucceedsWithoutLockout() throws Exception {
        security.seedUser("amina@univ.test", "ValidPass123!", "Amina Benali", Role.STUDENT, true);

        for (int i = 0; i < 4; i++) {
            postLogin("amina@univ.test", "WrongPass" + i + "!")
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.message").value(GENERIC_ERROR));
        }
        assertThat(loginAttemptService.getConsecutiveFailures("amina@univ.test")).isEqualTo(4);

        postLogin("amina@univ.test", "ValidPass123!")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isString())
                .andExpect(jsonPath("$.user.email").value("amina@univ.test"));

        assertThat(loginAttemptService.getConsecutiveFailures("amina@univ.test")).isZero();
    }

    @Test
    void counterResetsAfterSuccessSoThreeNewFailuresAreRequiredForNextSecurityEvent() throws Exception {
        security.seedUser("amina@univ.test", "ValidPass123!", "Amina Benali", Role.STUDENT, true);

        postLogin("amina@univ.test", "Wrong1!").andExpect(status().isUnauthorized());
        postLogin("amina@univ.test", "Wrong2!").andExpect(status().isUnauthorized());
        assertThat(loginAttemptService.getConsecutiveFailures("amina@univ.test")).isEqualTo(2);

        postLogin("amina@univ.test", "ValidPass123!").andExpect(status().isOk());
        assertThat(loginAttemptService.getConsecutiveFailures("amina@univ.test")).isZero();
        assertThat(securityWarnEvents()).isEmpty();

        postLogin("amina@univ.test", "Wrong3!").andExpect(status().isUnauthorized());
        postLogin("amina@univ.test", "Wrong4!").andExpect(status().isUnauthorized());
        assertThat(loginAttemptService.getConsecutiveFailures("amina@univ.test")).isEqualTo(2);
        assertThat(securityWarnEvents()).isEmpty();

        postLogin("amina@univ.test", "Wrong5!").andExpect(status().isUnauthorized());
        assertThat(loginAttemptService.getConsecutiveFailures("amina@univ.test")).isEqualTo(3);
        assertThat(securityWarnEvents()).hasSize(1);
    }

    @Test
    void unknownAccountReturnsSameGenericErrorAndLogsOnThirdFailure() throws Exception {
        String unknownEmail = "ghost.account@univ.test";

        for (int i = 1; i <= 3; i++) {
            postLogin(unknownEmail, "SomeSecret" + i + "!")
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.message").value(GENERIC_ERROR));
        }

        assertThat(loginAttemptService.getConsecutiveFailures(unknownEmail)).isEqualTo(3);
        assertThat(securityWarnEvents()).hasSize(1);
        assertThat(securityWarnEvents().get(0).getFormattedMessage())
                .contains("consecutiveFailures=3")
                .doesNotContain(unknownEmail);
    }

    @Test
    void disabledAccountTracksFailuresAndPreservesContract() throws Exception {
        security.seedUser("disabled@univ.test", "ValidPass123!", "Compte Desactive", Role.STUDENT, false);

        // Mauvais mot de passe sur compte désactivé : message générique 401 (ne révèle pas l'état du compte).
        postLogin("disabled@univ.test", "WrongPass1!")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value(GENERIC_ERROR));
        assertThat(loginAttemptService.getConsecutiveFailures("disabled@univ.test")).isEqualTo(1);

        // Bon mot de passe sur compte désactivé : 403 explicite, compteur incrémenté (jamais réinitialisé).
        postLogin("disabled@univ.test", "ValidPass123!")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(DISABLED_ERROR));
        assertThat(loginAttemptService.getConsecutiveFailures("disabled@univ.test")).isEqualTo(2);
        assertThat(securityWarnEvents()).isEmpty();

        postLogin("disabled@univ.test", "ValidPass123!")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(DISABLED_ERROR));
        assertThat(loginAttemptService.getConsecutiveFailures("disabled@univ.test")).isEqualTo(3);
        assertThat(securityWarnEvents()).hasSize(1);
        assertThat(securityWarnEvents().get(0).getFormattedMessage())
                .contains("reason=ACCOUNT_DISABLED")
                .contains("consecutiveFailures=3");
    }

    @Test
    void concurrentFailedAttemptsPreserveExactFailureCountWithoutLostUpdates() throws Exception {
        String email = "concurrent@univ.test";
        security.seedUser(email, "ValidPass123!", "Concurrent User", Role.STUDENT, true);

        int threads = 8;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                int index = i;
                Callable<Integer> task = () -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    return loginAttemptService.recordFailure(
                            index % 2 == 0 ? email : "  " + email.toUpperCase() + " ",
                            LoginAttemptService.FailureReason.INVALID_CREDENTIALS);
                };
                futures.add(executor.submit(task));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Integer> counts = new ArrayList<>();
            for (Future<Integer> future : futures) {
                counts.add(future.get(15, TimeUnit.SECONDS));
            }
            assertThat(counts).containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6, 7, 8);
        } finally {
            executor.shutdownNow();
        }

        assertThat(loginAttemptService.getConsecutiveFailures(email)).isEqualTo(threads);
        assertThat(loginAttemptRepository.count()).isEqualTo(1);
    }

    @Test
    void failureCounterPersistsEvenWhenOuterAuthenticationTransactionRollsBack() {
        String email = "rollback@univ.test";
        security.seedUser(email, "ValidPass123!", "Rollback User", Role.STUDENT, true);

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.executeWithoutResult(status -> {
            assertThatThrownBy(() -> authService.login(new LoginRequest(email, "BadSecret99!")))
                    .isInstanceOf(UnauthorizedException.class);
            status.setRollbackOnly();
        });

        // Vérifie aussi quand l'exception elle-même provoque le rollback de la transaction englobante.
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status ->
                authService.login(new LoginRequest(email, "BadSecret99!"))))
                .isInstanceOf(UnauthorizedException.class);

        assertThat(loginAttemptService.getConsecutiveFailures(email)).isEqualTo(2);
        assertThat(loginAttemptRepository.count()).isEqualTo(1);
    }

    @Test
    void logsNeverExposePasswordTokenOrFullEmail() throws Exception {
        String email = "sensitive.student@univ.test";
        String wrongPassword = "SuperSecretWrongPassword!987";
        String validPassword = "SuperSecretValidPassword!123";
        security.seedUser(email, validPassword, "Sensitive Student", Role.STUDENT, true);

        for (int i = 0; i < 3; i++) {
            postLogin(email, wrongPassword).andExpect(status().isUnauthorized());
        }
        MvcResult success = postLogin(email, validPassword)
                .andExpect(status().isOk())
                .andReturn();
        String bearerToken = JsonPath.read(success.getResponse().getContentAsString(), "$.token");

        assertThat(securityWarnEvents()).hasSize(1);
        List<String> allLogs = rootAppender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
        assertThat(allLogs)
                .noneMatch(msg -> msg.contains(wrongPassword))
                .noneMatch(msg -> msg.contains(validPassword))
                .noneMatch(msg -> msg.contains(bearerToken))
                .noneMatch(msg -> msg.contains(email))
                .noneMatch(msg -> msg.contains("sensitive.student"));
        // Vérifie aussi qu'aucun mot de passe ni e-mail en clair n'est stocké en base login_attempts.
        assertThat(loginAttemptRepository.findAll())
                .noneMatch(attempt -> attempt.getIdentifierHash().contains("@"));
    }

    @Test
    void retentionWindowAndBoundedMaxEntriesPreventUncontrolledGrowth() {
        assertThat(injectedClock).isSameAs(mutableClock);

        // Insère 5 identifiants distincts (capacité max configurée = 5).
        for (int i = 1; i <= 5; i++) {
            mutableClock.advance(Duration.ofSeconds(1));
            loginAttemptService.recordFailure("user" + i + "@univ.test",
                    LoginAttemptService.FailureReason.INVALID_CREDENTIALS);
        }
        assertThat(loginAttemptRepository.count()).isEqualTo(5);

        // Un 6e identifiant évince le plus ancien et maintient la table bornée à maxEntries=5.
        mutableClock.advance(Duration.ofSeconds(1));
        loginAttemptService.recordFailure("user6@univ.test",
                LoginAttemptService.FailureReason.INVALID_CREDENTIALS);
        assertThat(loginAttemptRepository.count()).isLessThanOrEqualTo(5);
        assertThat(loginAttemptService.getConsecutiveFailures("user1@univ.test")).isZero();
        assertThat(loginAttemptService.getConsecutiveFailures("user6@univ.test")).isEqualTo(1);

        // Après expiration de la fenêtre de rétention (PT1H), le compteur repart à zéro.
        mutableClock.advance(Duration.ofHours(2));
        assertThat(loginAttemptService.getConsecutiveFailures("user6@univ.test")).isZero();
        assertThat(loginAttemptService.recordFailure("user6@univ.test",
                LoginAttemptService.FailureReason.INVALID_CREDENTIALS)).isEqualTo(1);
    }

    private List<ILoggingEvent> securityWarnEvents() {
        return securityAppender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .toList();
    }

    private org.springframework.test.web.servlet.ResultActions postLogin(String email, String password)
            throws Exception {
        return mvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password)));
    }
}
