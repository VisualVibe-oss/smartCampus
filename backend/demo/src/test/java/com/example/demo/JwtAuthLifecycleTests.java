package com.example.demo;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.demo.config.JwtConfig;
import com.example.demo.config.TimeConfig;
import com.example.demo.dto.LoginRequest;
import com.example.demo.dto.LoginResponse;
import com.example.demo.dto.UserCreateRequest;
import com.example.demo.dto.UserResponse;
import com.example.demo.dto.UserUpdateRequest;
import com.example.demo.entity.AuthSession;
import com.example.demo.entity.AuthSessionType;
import com.example.demo.entity.RefreshToken;
import com.example.demo.entity.Role;
import com.example.demo.entity.User;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.LoginAttemptRepository;
import com.example.demo.repository.RefreshTokenFamilyRepository;
import com.example.demo.repository.RefreshTokenRepository;
import com.example.demo.repository.UserRepository;
import com.example.demo.security.cleanup.AuthCleanupService;
import com.example.demo.security.cleanup.AuthCleanupService.CleanupSummary;
import com.example.demo.security.jwt.JwtAuthenticationResolver;
import com.example.demo.security.jwt.JwtTokenService;
import com.example.demo.security.refresh.RefreshTokenGenerator;
import com.example.demo.security.refresh.RefreshTokenPersistenceService;
import com.example.demo.service.AuthService;
import com.example.demo.service.LoginAttemptService;
import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.http.Cookie;
import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncodingException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 15 (SC-188, SC-189, SC-190, SC-191) — Cycle de vie complet JWT RS256 + Refresh Tokens sur H2 :
 * authentification, rotation, détection de réutilisation, révocation immédiate, atomicité et nettoyage.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-jwt-lifecycle-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "smartcampus.security.cors.allowed-origins=http://localhost:3000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class JwtAuthLifecycleTests {

    private static final Instant BASE_NOW = Instant.parse("2026-12-26T15:00:00Z");
    private static final String PASSWORD = "ValidPassword123!";
    private static final String REFRESH_COOKIE_NAME = "sc_refresh_token";
    private static final String CSRF_COOKIE_NAME = "XSRF-TOKEN";
    private static final String CSRF_HEADER_NAME = "X-XSRF-TOKEN";

    private static String privateKeyPem;
    private static String publicKeyPem;

    @BeforeAll
    static void generateEphemeralKeys() throws Exception {
        KeyPair pair = JwtAccessTokenTests.generateRsaKeyPair(2048);
        privateKeyPem = JwtAccessTokenTests.toPem("PRIVATE KEY", pair.getPrivate().getEncoded());
        publicKeyPem = JwtAccessTokenTests.toPem("PUBLIC KEY", pair.getPublic().getEncoded());
    }

    @DynamicPropertySource
    static void registerJwtProperties(DynamicPropertyRegistry registry) {
        registry.add("smartcampus.security.jwt.enabled", () -> "true");
        registry.add("smartcampus.security.jwt.issuer", () -> "smartcampus-api");
        registry.add("smartcampus.security.jwt.audience", () -> "smartcampus-clients");
        registry.add("smartcampus.security.jwt.key-id", () -> "lifecycle-test-key");
        registry.add("smartcampus.security.jwt.access-token-ttl", () -> "PT15M");
        registry.add("smartcampus.security.jwt.private-key-pem", () -> privateKeyPem);
        registry.add("smartcampus.security.jwt.public-key-pem", () -> publicKeyPem);
        registry.add("smartcampus.security.refresh-token.ttl", () -> "P7D");
        registry.add("smartcampus.security.refresh-token.family-max-ttl", () -> "P30D");
    }

    @TestConfiguration
    static class ClockTestConfig {
        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(BASE_NOW);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired MutableClock mutableClock;
    @Autowired UserRepository userRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired RefreshTokenFamilyRepository familyRepository;
    @Autowired RefreshTokenRepository refreshTokenRepository;
    @Autowired LoginAttemptRepository loginAttemptRepository;
    @Autowired RefreshTokenGenerator refreshTokenGenerator;
    @Autowired RefreshTokenPersistenceService refreshTokenPersistenceService;
    @Autowired JwtTokenService jwtTokenService;
    @Autowired AuthCleanupService cleanupService;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired LoginAttemptService loginAttemptService;
    @Autowired PlatformTransactionManager transactionManager;

    private SecurityTestSupport security;

    @BeforeEach
    void resetDatabase() {
        mutableClock.setInstant(BASE_NOW);
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        refreshTokenRepository.deleteAll();
        familyRepository.deleteAll();
        authSessionRepository.deleteAll();
        loginAttemptRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    void jwtLoginIssuesAccessTokenAndHttpOnlyRefreshCookieAndAuthenticatesMe() throws Exception {
        User student = security.seedUser("alice@univ.test", PASSWORD, "Alice Campus", Role.STUDENT, true);

        AuthTokens tokens = performJwtLogin("alice@univ.test", PASSWORD);

        // Le Refresh Token n'est jamais présent dans le JSON de réponse.
        assertThat(tokens.rawBody()).doesNotContain(tokens.refreshToken());
        assertThat(tokens.rawBody()).doesNotContain("rt_");
        assertThat(tokens.setCookieHeader()).contains("HttpOnly").contains("Path=/api/auth");

        SignedJWT parsed = SignedJWT.parse(tokens.accessToken());
        assertThat(parsed.getJWTClaimsSet().getSubject()).isEqualTo(student.getId().toString());
        assertThat(parsed.getJWTClaimsSet().getStringClaim("role")).isEqualTo("STUDENT");
        UUID sid = UUID.fromString(parsed.getJWTClaimsSet().getStringClaim("sid"));
        assertThat(parsed.getJWTClaimsSet().getJWTID()).isNotBlank();

        // /api/auth/me avec le JWT Bearer valide
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("alice@univ.test"))
                .andExpect(jsonPath("$.role").value("STUDENT"));

        // Vérifie l'absence du token brut en base et le type JWT de la session.
        assertThat(refreshTokenRepository.findAll()).hasSize(1);
        RefreshToken persisted = refreshTokenRepository.findAll().get(0);
        assertThat(persisted.getTokenHash()).isEqualTo(refreshTokenGenerator.hash(tokens.refreshToken()));
        assertThat(persisted.getTokenHash()).isNotEqualTo(tokens.refreshToken());
        assertThat(authSessionRepository.findBySessionId(sid).orElseThrow().getSessionType())
                .isEqualTo(AuthSessionType.JWT);

        // Identifiants invalides et compte désactivé
        CsrfPair csrf = fetchCsrf();
        mvc.perform(post("/api/auth/login")
                        .cookie(csrf.cookie())
                        .header(CSRF_HEADER_NAME, csrf.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"alice@univ.test\",\"password\":\"WrongPass!\"}"))
                .andExpect(status().isUnauthorized());
        assertThat(loginAttemptService.getConsecutiveFailures("alice@univ.test")).isEqualTo(1);

        security.seedUser("disabled@univ.test", PASSWORD, "Disabled", Role.STUDENT, false);
        mvc.perform(post("/api/auth/login")
                        .cookie(csrf.cookie())
                        .header(CSRF_HEADER_NAME, csrf.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"disabled@univ.test\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void jwtModeStartupFailsExplicitlyWhenSessionStatusCheckerIsMissing() {
        new ApplicationContextRunner()
                .withUserConfiguration(TimeConfig.class, JwtConfig.class, JwtTokenService.class,
                        JwtAuthenticationResolver.class)
                .withBean(UserRepository.class, () -> mock(UserRepository.class))
                .withPropertyValues(
                        "smartcampus.security.jwt.enabled=true",
                        "smartcampus.security.jwt.issuer=smartcampus-api",
                        "smartcampus.security.jwt.audience=smartcampus-clients",
                        "smartcampus.security.jwt.key-id=k1",
                        "smartcampus.security.jwt.private-key-pem=" + privateKeyPem,
                        "smartcampus.security.jwt.public-key-pem=" + publicKeyPem)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasStackTraceContaining("SessionStatusChecker");
                });
    }

    @Test
    void refreshWorksAfterAccessTokenExpiresRotatesTokensAndEnforcesAbsoluteFamilyMaxLifetime() throws Exception {
        security.seedUser("rotate@univ.test", PASSWORD, "Rotate User", Role.STAFF, true);
        AuthTokens gen1 = performJwtLogin("rotate@univ.test", PASSWORD);
        SignedJWT jwt1 = SignedJWT.parse(gen1.accessToken());
        String sid = jwt1.getJWTClaimsSet().getStringClaim("sid");
        String jti1 = jwt1.getJWTClaimsSet().getJWTID();

        // Access Token expiré (20 min > 15 min) : /me est rejeté en 401 mais /refresh réussit !
        mutableClock.advance(Duration.ofMinutes(20));
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + gen1.accessToken()))
                .andExpect(status().isUnauthorized());

        AuthTokens gen2 = performRefresh(gen1.refreshToken());
        SignedJWT jwt2 = SignedJWT.parse(gen2.accessToken());
        assertThat(jwt2.getJWTClaimsSet().getStringClaim("sid")).isEqualTo(sid);
        assertThat(jwt2.getJWTClaimsSet().getJWTID()).isNotEqualTo(jti1);
        assertThat(gen2.refreshToken()).isNotEqualTo(gen1.refreshToken());
        assertThat(gen2.rawBody()).doesNotContain(gen2.refreshToken());

        // /me fonctionne immédiatement avec le nouveau JWT
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + gen2.accessToken()))
                .andExpect(status().isOk());

        // Renouvellement successif à J+6 -> J+24 -> J+29 (plafonné à J+30)
        mutableClock.advance(Duration.ofDays(6));
        AuthTokens gen3 = performRefresh(gen2.refreshToken());
        mutableClock.advance(Duration.ofDays(6));
        AuthTokens gen4 = performRefresh(gen3.refreshToken());
        mutableClock.advance(Duration.ofDays(6));
        AuthTokens gen5 = performRefresh(gen4.refreshToken());
        mutableClock.advance(Duration.ofDays(6));
        AuthTokens gen6 = performRefresh(gen5.refreshToken());
        mutableClock.advance(Duration.ofDays(5));
        AuthTokens gen7 = performRefresh(gen6.refreshToken());

        List<RefreshToken> allTokens = refreshTokenRepository.findBySessionIdOrderByGenerationAsc(UUID.fromString(sid));
        assertThat(allTokens).hasSize(7);
        assertThat(allTokens.get(0).isConsumed()).isTrue();
        assertThat(allTokens.get(0).getReplacedBy()).isEqualTo(allTokens.get(1).getId());
        assertThat(allTokens.get(6).getExpiresAt()).isEqualTo(BASE_NOW.plus(Duration.ofDays(30)));

        // Dépassement du plafond absolu de 30 jours -> 401 et suppression cookie
        mutableClock.advance(Duration.ofDays(2));
        CsrfPair csrf = fetchCsrf();
        MvcResult expiredFamilyResult = mvc.perform(post("/api/auth/refresh")
                        .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE_NAME, gen7.refreshToken()))
                        .header(CSRF_HEADER_NAME, csrf.token()))
                .andExpect(status().isUnauthorized())
                .andReturn();
        assertThat(findRefreshSetCookie(expiredFamilyResult))
                .contains("Max-Age=0");
    }

    @Test
    void reuseOfConsumedTokenRevokesFamilyPersistsAcrossTransactionsAndPreservesIndependentSession() throws Exception {
        Logger securityLogger = (Logger) LoggerFactory.getLogger(LoginAttemptService.SECURITY_AUDIT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        securityLogger.addAppender(appender);

        try {
            security.seedUser("replay@univ.test", PASSWORD, "Replay User", Role.STUDENT, true);

            // Ouvre deux sessions indépendantes pour le même utilisateur
            AuthTokens sessionA1 = performJwtLogin("replay@univ.test", PASSWORD);
            AuthTokens sessionB = performJwtLogin("replay@univ.test", PASSWORD);

            // Rotation normale sur la session A
            mutableClock.advance(Duration.ofMinutes(2));
            AuthTokens sessionA2 = performRefresh(sessionA1.refreshToken());

            // Réutilisation du premier Refresh Token (sessionA1) -> 401 + suppression cookie + révocation famille A
            CsrfPair csrf = fetchCsrf();
            MvcResult replayResult = mvc.perform(post("/api/auth/refresh")
                            .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE_NAME, sessionA1.refreshToken()))
                            .header(CSRF_HEADER_NAME, csrf.token()))
                    .andExpect(status().isUnauthorized())
                    .andReturn();
            assertThat(findRefreshSetCookie(replayResult)).contains("Max-Age=0");

            // Vérification en base dans une NOUVELLE transaction indépendante (prouve noRollbackFor)
            UUID sidA = UUID.fromString(SignedJWT.parse(sessionA1.accessToken()).getJWTClaimsSet().getStringClaim("sid"));
            TransactionTemplate freshTx = new TransactionTemplate(transactionManager);
            freshTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            freshTx.executeWithoutResult(status -> {
                AuthSession persistedSessionA = authSessionRepository.findBySessionId(sidA).orElseThrow();
                assertThat(persistedSessionA.isRevoked()).isTrue();
                assertThat(familyRepository.findBySessionId(sidA).orElseThrow().isRevoked()).isTrue();
                assertThat(refreshTokenRepository.findBySessionIdOrderByGenerationAsc(sidA))
                        .allSatisfy(token -> assertThat(token.isRevoked()).isTrue());
            });

            // Le dernier Refresh Token émis (sessionA2) ET le JWT associé (non expiré) sont immédiatement rejetés !
            mvc.perform(post("/api/auth/refresh")
                            .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE_NAME, sessionA2.refreshToken()))
                            .header(CSRF_HEADER_NAME, csrf.token()))
                    .andExpect(status().isUnauthorized());
            mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionA2.accessToken()))
                    .andExpect(status().isUnauthorized());

            // La session indépendante B du même compte reste totalement active et utilisable !
            mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionB.accessToken()))
                    .andExpect(status().isOk());
            AuthTokens sessionB2 = performRefresh(sessionB.refreshToken());
            mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionB2.accessToken()))
                    .andExpect(status().isOk());

            // Journalisation sécurité sans secret
            List<String> warnLogs = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.WARN)
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();
            assertThat(warnLogs)
                    .anyMatch(msg -> msg.contains("REFRESH_TOKEN_REUSE_DETECTED"))
                    .noneMatch(msg -> msg.contains(sessionA1.refreshToken()))
                    .noneMatch(msg -> msg.contains(sessionA2.refreshToken()))
                    .noneMatch(msg -> msg.contains(sessionA1.accessToken()));
        } finally {
            securityLogger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void jwtEncodingFailureDuringRefreshRollsBackRotationAtomically() throws Exception {
        User student = security.seedUser("atomic@univ.test", PASSWORD, "Atomic User", Role.STUDENT, true);
        AuthTokens gen1 = performJwtLogin("atomic@univ.test", PASSWORD);

        // Simule un échec d'émission JWT pendant la transaction de refresh
        JwtEncoder failingEncoder = mock(JwtEncoder.class);
        when(failingEncoder.encode(any())).thenThrow(new JwtEncodingException("Simulated KMS failure"));
        JwtTokenService failingJwtService = new JwtTokenService(
                failingEncoder,
                mock(org.springframework.security.oauth2.jwt.JwtDecoder.class),
                new com.example.demo.config.JwtProperties(
                        true, "smartcampus-api", "smartcampus-clients", "k1",
                        null, null, privateKeyPem, publicKeyPem, Duration.ofMinutes(15), Duration.ofSeconds(30)),
                mutableClock);

        // Exécute la rotation + émission JWT dans une même transaction via TransactionTemplate
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            var rotated = refreshTokenPersistenceService.rotateWithUser(gen1.refreshToken(), Duration.ofDays(7));
            failingJwtService.issueAccessToken(rotated.user(), rotated.session().sessionId());
        })).isInstanceOf(JwtEncodingException.class);

        // Rollback complet : gen1 n'est PAS consommé, aucune génération 2 orpheline n'existe.
        List<RefreshToken> persisted = refreshTokenRepository.findAll();
        assertThat(persisted).hasSize(1);
        assertThat(persisted.get(0).isConsumed()).isFalse();
        assertThat(persisted.get(0).getReplacedBy()).isNull();

        // Le vrai refresh réussit toujours ensuite avec gen1 !
        AuthTokens gen2 = performRefresh(gen1.refreshToken());
        assertThat(gen2.accessToken()).isNotBlank();
    }

    @Test
    void logoutRevokesJwtImmediatelyAndWorksEvenWhenAccessTokenIsExpired() throws Exception {
        security.seedUser("logout@univ.test", PASSWORD, "Logout User", Role.STUDENT, true);

        // Cas 1 : logout avec Access Token encore valide -> JWT immédiatement invalidé
        AuthTokens s1 = performJwtLogin("logout@univ.test", PASSWORD);
        CsrfPair csrf = fetchCsrf();
        MvcResult logoutRes1 = mvc.perform(post("/api/auth/logout")
                        .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE_NAME, s1.refreshToken()))
                        .header(CSRF_HEADER_NAME, csrf.token())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + s1.accessToken()))
                .andExpect(status().isNoContent())
                .andReturn();
        assertThat(findRefreshSetCookie(logoutRes1))
                .contains("Max-Age=0")
                .contains("Path=/api/auth");

        // Même non expiré, le JWT s1 est immédiatement rejeté en 401
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + s1.accessToken()))
                .andExpect(status().isUnauthorized());
        // Et le Refresh Token s1 est rejeté en 401
        mvc.perform(post("/api/auth/refresh")
                        .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE_NAME, s1.refreshToken()))
                        .header(CSRF_HEADER_NAME, csrf.token()))
                .andExpect(status().isUnauthorized());

        // Cas 2 : Access Token expiré mais Refresh Token cookie valide -> logout réussit (204) et révoque la session
        AuthTokens s2 = performJwtLogin("logout@univ.test", PASSWORD);
        mutableClock.advance(Duration.ofMinutes(20));
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + s2.accessToken()))
                .andExpect(status().isUnauthorized());

        mvc.perform(post("/api/auth/logout")
                        .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE_NAME, s2.refreshToken()))
                        .header(CSRF_HEADER_NAME, csrf.token())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + s2.accessToken()))
                .andExpect(status().isNoContent());

        mvc.perform(post("/api/auth/refresh")
                        .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE_NAME, s2.refreshToken()))
                        .header(CSRF_HEADER_NAME, csrf.token()))
                .andExpect(status().isUnauthorized());

        // Cas 3 : aucun JWT ni cookie valide -> 401
        mvc.perform(post("/api/auth/logout")
                        .cookie(csrf.cookie())
                        .header(CSRF_HEADER_NAME, csrf.token()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void userDeactivationPasswordChangeAndRoleChangeRevokeAllSessionsWithoutAffectingOtherUsers() throws Exception {
        User admin = security.seedUser("admin@univ.test", PASSWORD, "Admin", Role.ADMIN, true);
        User victim = security.seedUser("victim@univ.test", PASSWORD, "Victim", Role.STAFF, true);
        User bystander = security.seedUser("bystander@univ.test", PASSWORD, "Bystander", Role.STUDENT, true);

        AuthTokens adminTokens = performJwtLogin(admin.getEmail(), PASSWORD);
        AuthTokens bystanderTokens = performJwtLogin(bystander.getEmail(), PASSWORD);

        // 1. Deux sessions pour victim -> désactivation révoque les deux ; réactivation ne les ressuscite pas !
        AuthTokens v1 = performJwtLogin(victim.getEmail(), PASSWORD);
        AuthTokens v2 = performJwtLogin(victim.getEmail(), PASSWORD);

        mvc.perform(put("/api/users/{id}", victim.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTokens.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"victim@univ.test","fullName":"Victim","role":"STAFF","active":false}
                                """))
                .andExpect(status().isOk());

        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + v1.accessToken()))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + v2.accessToken()))
                .andExpect(status().isUnauthorized());

        // Réactivation du compte -> les anciens JWT et Refresh Tokens restent définitivement révoqués !
        mvc.perform(put("/api/users/{id}", victim.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTokens.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"victim@univ.test","fullName":"Victim","role":"STAFF","active":true}
                                """))
                .andExpect(status().isOk());

        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + v1.accessToken()))
                .andExpect(status().isUnauthorized());
        CsrfPair csrf = fetchCsrf();
        mvc.perform(post("/api/auth/refresh")
                        .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE_NAME, v1.refreshToken()))
                        .header(CSRF_HEADER_NAME, csrf.token()))
                .andExpect(status().isUnauthorized());

        // 2. Changement de mot de passe -> révoque immédiatement les sessions
        AuthTokens v3 = performJwtLogin(victim.getEmail(), PASSWORD);
        mvc.perform(put("/api/users/{id}", victim.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTokens.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"victim@univ.test","fullName":"Victim","role":"STAFF","active":true,"password":"NewPassword456!"}
                                """))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + v3.accessToken()))
                .andExpect(status().isUnauthorized());

        // 3. Changement de rôle -> révoque immédiatement les anciens privilèges
        AuthTokens v4 = performJwtLogin(victim.getEmail(), "NewPassword456!");
        mvc.perform(put("/api/users/{id}", victim.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTokens.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"victim@univ.test","fullName":"Victim","role":"STUDENT","active":true}
                                """))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + v4.accessToken()))
                .andExpect(status().isUnauthorized());

        // 4. Les sessions d'un autre compte (bystander) et de l'admin sont totalement préservées
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + bystanderTokens.accessToken()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + adminTokens.accessToken()))
                .andExpect(status().isOk());
    }

    @Test
    void scheduledCleanupPurgesDefinitivelyExpiredDataWhilePreservingActiveReplayMarkers() throws Exception {
        security.seedUser("cleanup@univ.test", PASSWORD, "Cleanup User", Role.STUDENT, true);

        // Famille 1 : ouverte à T0 (expire absolument à T0 + 30j), rotée une fois (gen1 consommé + gen2 actif)
        AuthTokens f1Gen1 = performJwtLogin("cleanup@univ.test", PASSWORD);
        mutableClock.advance(Duration.ofHours(1));
        performRefresh(f1Gen1.refreshToken());

        // Tentative d'échec expirant à T0 + 25h
        loginAttemptService.recordFailure("old.failed@univ.test", LoginAttemptService.FailureReason.INVALID_CREDENTIALS);

        // À T0 + 10j : f1Gen1 est consommé (et expiré individuellement), mais sa famille est encore valide ->
        // le nettoyage NE DOIT PAS supprimer gen1 (nécessaire pour détecter un rejeu).
        mutableClock.advance(Duration.ofDays(10));
        AuthTokens f2 = performJwtLogin("cleanup@univ.test", PASSWORD); // Famille 2 expire à T0 + 40j

        CleanupSummary midCleanup = cleanupService.cleanupExpiredData();
        assertThat(midCleanup.expiredLoginAttemptsDeleted()).isEqualTo(1);
        assertThat(midCleanup.expiredJwtSessionsDeleted()).isZero();
        assertThat(refreshTokenRepository.count()).isEqualTo(3); // f1(gen1, gen2) + f2(gen1)

        // À T0 + 32j (> 30j + 1h de grâce) : Famille 1 est définitivement expirée -> purgée ; Famille 2 intacte !
        mutableClock.advance(Duration.ofDays(22));
        CleanupSummary lateCleanup = cleanupService.cleanupExpiredData();
        assertThat(lateCleanup.expiredJwtSessionsDeleted()).isEqualTo(1);
        assertThat(lateCleanup.expiredFamiliesDeleted()).isEqualTo(1);
        assertThat(lateCleanup.expiredRefreshTokensDeleted()).isEqualTo(2);

        assertThat(familyRepository.count()).isEqualTo(1);
        assertThat(refreshTokenRepository.count()).isEqualTo(1);
        assertThat(f2.accessToken()).isNotBlank();

        // Idempotence : un second appel immédiat ne supprime plus rien.
        CleanupSummary idempotent = cleanupService.cleanupExpiredData();
        assertThat(idempotent.expiredJwtSessionsDeleted()).isZero();
        assertThat(idempotent.expiredFamiliesDeleted()).isZero();
        assertThat(idempotent.expiredRefreshTokensDeleted()).isZero();
    }

    @Test
    void logoutHandlesExpiredAndConsumedRefreshTokensAndPreservesCrossSessionIsolation() throws Exception {
        Logger securityLogger = (Logger) LoggerFactory.getLogger(LoginAttemptService.SECURITY_AUDIT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        securityLogger.addAppender(appender);

        try {
            security.seedUser("iso@univ.test", PASSWORD, "Isolation User", Role.STUDENT, true);

            // 1. Plusieurs sessions indépendantes (A et B) d'un même utilisateur :
            //    logout avec JWT valide de A + cookie de B -> révoque UNIQUEMENT A, préserve B et son cookie !
            AuthTokens sessionA = performJwtLogin("iso@univ.test", PASSWORD);
            AuthTokens sessionB = performJwtLogin("iso@univ.test", PASSWORD);

            CsrfPair csrf = fetchCsrf();
            MvcResult mismatchValidJwt = mvc.perform(post("/api/auth/logout")
                            .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE_NAME, sessionB.refreshToken()))
                            .header(CSRF_HEADER_NAME, csrf.token())
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionA.accessToken()))
                    .andExpect(status().isNoContent())
                    .andReturn();

            // Le cookie de session B n'est PAS écrasé par Max-Age=0.
            assertThat(mismatchValidJwt.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                    .noneMatch(header -> header.startsWith(REFRESH_COOKIE_NAME + "="));
            // Session A est immédiatement révoquée.
            mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionA.accessToken()))
                    .andExpect(status().isUnauthorized());
            // Session B reste intégralement utilisable (JWT et Refresh Token).
            mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionB.accessToken()))
                    .andExpect(status().isOk());

            // 2. JWT expiré de C + cookie d'une autre session B -> 401, ne touche NI à B NI à son cookie !
            AuthTokens sessionC = performJwtLogin("iso@univ.test", PASSWORD);
            mutableClock.advance(Duration.ofMinutes(20)); // JWT de B et C expirés, Refresh Tokens toujours valides

            MvcResult mismatchExpiredJwt = mvc.perform(post("/api/auth/logout")
                            .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE_NAME, sessionB.refreshToken()))
                            .header(CSRF_HEADER_NAME, csrf.token())
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionC.accessToken()))
                    .andExpect(status().isUnauthorized())
                    .andReturn();
            assertThat(mismatchExpiredJwt.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                    .noneMatch(header -> header.startsWith(REFRESH_COOKIE_NAME + "="));

            // B est toujours renouvelable (prouve que B n'a pas été révoquée par le JWT expiré de C).
            AuthTokens sessionB2 = performRefresh(sessionB.refreshToken());
            mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionB2.accessToken()))
                    .andExpect(status().isOk());

            // 3. Déconnexion avec Refresh Token déjà consommé (sessionB gen1) -> 401 + détection de rejeu persistée !
            MvcResult consumedLogout = mvc.perform(post("/api/auth/logout")
                            .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE_NAME, sessionB.refreshToken()))
                            .header(CSRF_HEADER_NAME, csrf.token()))
                    .andExpect(status().isUnauthorized())
                    .andReturn();
            assertThat(findRefreshSetCookie(consumedLogout)).contains("Max-Age=0");

            // Toute la famille B (y compris B2 non expiré) est révoquée de manière persistante ; C reste intacte !
            mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionB2.accessToken()))
                    .andExpect(status().isUnauthorized());
            AuthTokens sessionC2 = performRefresh(sessionC.refreshToken());
            mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + sessionC2.accessToken()))
                    .andExpect(status().isOk());

            // 4. Déconnexion avec Refresh Token expiré (sans JWT valide) -> 401 + suppression cookie
            AuthTokens sessionD = performJwtLogin("iso@univ.test", PASSWORD);
            mutableClock.advance(Duration.ofDays(8)); // > 7 jours TTL refresh token
            MvcResult expiredRefreshLogout = mvc.perform(post("/api/auth/logout")
                            .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE_NAME, sessionD.refreshToken()))
                            .header(CSRF_HEADER_NAME, csrf.token()))
                    .andExpect(status().isUnauthorized())
                    .andReturn();
            assertThat(findRefreshSetCookie(expiredRefreshLogout)).contains("Max-Age=0");

            // Aucun jeton brut ni secret dans les journaux de sécurité
            List<String> allAuditLogs = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();
            assertThat(allAuditLogs)
                    .anyMatch(msg -> msg.contains("SESSION_LOGOUT_COOKIE_MISMATCH"))
                    .anyMatch(msg -> msg.contains("CONSUMED_TOKEN_LOGOUT_REUSE"))
                    .noneMatch(msg -> msg.contains(sessionA.accessToken()))
                    .noneMatch(msg -> msg.contains(sessionB.refreshToken()))
                    .noneMatch(msg -> msg.contains(sessionB2.accessToken()))
                    .noneMatch(msg -> msg.contains(sessionC.refreshToken()))
                    .noneMatch(msg -> msg.contains(sessionD.refreshToken()));
        } finally {
            securityLogger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void sensitiveDtosAndEntitiesRedactTokensAndPasswordsInToString() {
        String secretJwt = "eyJhbGciOiJSUzI1NiJ9.super-secret-payload.signature-value";
        String secretPassword = "UltraSecretPassword!987";
        String secretHash = "$2a$10$abcdef1234567890abcdef1234567890abcdef1234567890abcde";

        UserResponse userResp = new UserResponse(
                UUID.randomUUID(), "mask@univ.test", "Mask User", Role.STUDENT, true, BASE_NOW);
        LoginResponse loginResponse = new LoginResponse(secretJwt, "Bearer", BASE_NOW.plusSeconds(900), userResp);
        LoginRequest loginRequest = new LoginRequest("mask@univ.test", secretPassword);
        UserCreateRequest createReq = new UserCreateRequest(
                "mask@univ.test", secretPassword, "Mask User", Role.STUDENT, true);
        UserUpdateRequest updateReq = new UserUpdateRequest(
                "mask@univ.test", secretPassword, "Mask User", Role.STUDENT, true);
        User userEntity = new User();
        userEntity.setId(UUID.randomUUID());
        userEntity.setEmail("mask@univ.test");
        userEntity.setPasswordHash(secretHash);
        userEntity.setRole(Role.STUDENT);

        assertThat(loginResponse.toString()).doesNotContain(secretJwt).contains("<redacted>");
        assertThat(loginRequest.toString()).doesNotContain(secretPassword).contains("<redacted>");
        assertThat(createReq.toString()).doesNotContain(secretPassword).contains("<redacted>");
        assertThat(updateReq.toString()).doesNotContain(secretPassword).contains("<redacted>");
        assertThat(userEntity.toString()).doesNotContain(secretHash).contains("<redacted>");
    }

    private CsrfPair fetchCsrf() throws Exception {
        MvcResult result = mvc.perform(get("/api/auth/csrf"))
                .andExpect(status().isOk())
                .andReturn();
        String token = JsonPath.read(result.getResponse().getContentAsString(), "$.token");
        Cookie csrfCookie = result.getResponse().getCookie(CSRF_COOKIE_NAME);
        assertThat(csrfCookie).isNotNull();
        return new CsrfPair(token, csrfCookie);
    }

    private AuthTokens performJwtLogin(String email, String password) throws Exception {
        CsrfPair csrf = fetchCsrf();
        MvcResult result = mvc.perform(post("/api/auth/login")
                        .cookie(csrf.cookie())
                        .header(CSRF_HEADER_NAME, csrf.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password)))
                .andExpect(status().isOk())
                .andReturn();
        return extractTokens(result);
    }

    private AuthTokens performRefresh(String rawRefreshToken) throws Exception {
        CsrfPair csrf = fetchCsrf();
        MvcResult result = mvc.perform(post("/api/auth/refresh")
                        .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE_NAME, rawRefreshToken))
                        .header(CSRF_HEADER_NAME, csrf.token()))
                .andExpect(status().isOk())
                .andReturn();
        return extractTokens(result);
    }

    private static String findRefreshSetCookie(MvcResult result) {
        return result.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream()
                .filter(header -> header.startsWith(REFRESH_COOKIE_NAME + "="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing Set-Cookie header for " + REFRESH_COOKIE_NAME));
    }

    private static AuthTokens extractTokens(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        String accessToken = JsonPath.read(body, "$.token");
        String setCookie = findRefreshSetCookie(result);
        String refreshToken = setCookie.substring(setCookie.indexOf(REFRESH_COOKIE_NAME + "=")
                + REFRESH_COOKIE_NAME.length() + 1);
        int semi = refreshToken.indexOf(';');
        if (semi >= 0) {
            refreshToken = refreshToken.substring(0, semi);
        }
        return new AuthTokens(accessToken, refreshToken, setCookie, body);
    }

    private record CsrfPair(String token, Cookie cookie) {
    }

    private record AuthTokens(String accessToken, String refreshToken, String setCookieHeader, String rawBody) {
    }
}
