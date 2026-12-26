package com.example.demo;

import com.example.demo.entity.AuthSession;
import com.example.demo.entity.AuthSessionType;
import com.example.demo.entity.Role;
import com.example.demo.entity.User;
import com.example.demo.exception.ForbiddenException;
import com.example.demo.exception.UnauthorizedException;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.LoginAttemptRepository;
import com.example.demo.repository.RefreshTokenFamilyRepository;
import com.example.demo.repository.RefreshTokenRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import com.example.demo.security.jwt.IssuedAccessToken;
import com.example.demo.security.jwt.JwtAuthenticationResolver;
import com.example.demo.security.jwt.JwtTokenService;
import com.example.demo.security.jwt.ValidatedAccessToken;
import com.example.demo.security.refresh.IssuedRefreshTokenSession;
import com.example.demo.security.refresh.RefreshTokenPersistenceService;
import com.example.demo.service.ReservationService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Test d'intégration Spring en mode JWT activé vérifiant :
 * - le chargement des clés RSA depuis des fichiers externes temporaires ;
 * - la réutilisation du bean {@link Clock} unique de {@code TimeConfig} ;
 * - la vérification obligatoire de l'état de session ({@code sid}) en mode JWT ;
 * - la préservation du contrat RBAC et du principal {@link User} utilisé par {@link ReservationService} ;
 * - le rejet strict d'une session opaque présentée sur les endpoints en mode JWT (aucun fallback ambigu).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-jwt-context-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class JwtSpringContextIntegrationTests {

    private static Path tempKeyDir;
    private static Path privateKeyFile;
    private static Path publicKeyFile;

    @DynamicPropertySource
    static void registerEphemeralKeyFiles(DynamicPropertyRegistry registry) throws Exception {
        KeyPair keyPair = JwtAccessTokenTests.generateRsaKeyPair(2048);
        tempKeyDir = Files.createTempDirectory("smartcampus-jwt-test-keys");
        privateKeyFile = tempKeyDir.resolve("private.pem");
        publicKeyFile = tempKeyDir.resolve("public.pem");
        Files.writeString(privateKeyFile,
                JwtAccessTokenTests.toPem("PRIVATE KEY", keyPair.getPrivate().getEncoded()),
                StandardCharsets.UTF_8);
        Files.writeString(publicKeyFile,
                JwtAccessTokenTests.toPem("PUBLIC KEY", keyPair.getPublic().getEncoded()),
                StandardCharsets.UTF_8);

        registry.add("smartcampus.security.jwt.enabled", () -> "true");
        registry.add("smartcampus.security.jwt.issuer", () -> "smartcampus-api");
        registry.add("smartcampus.security.jwt.audience", () -> "smartcampus-clients");
        registry.add("smartcampus.security.jwt.key-id", () -> "ephemeral-it-key");
        registry.add("smartcampus.security.jwt.access-token-ttl", () -> "PT15M");
        registry.add("smartcampus.security.jwt.private-key-location", () -> privateKeyFile.toUri().toString());
        registry.add("smartcampus.security.jwt.public-key-location", () -> publicKeyFile.toUri().toString());
    }

    @AfterAll
    static void cleanupKeyFiles() throws Exception {
        if (privateKeyFile != null) {
            Files.deleteIfExists(privateKeyFile);
        }
        if (publicKeyFile != null) {
            Files.deleteIfExists(publicKeyFile);
        }
        if (tempKeyDir != null) {
            Files.deleteIfExists(tempKeyDir);
        }
    }

    @Autowired ApplicationContext applicationContext;
    @Autowired MockMvc mvc;
    @Autowired JwtTokenService jwtTokenService;
    @Autowired JwtAuthenticationResolver jwtAuthenticationResolver;
    @Autowired RefreshTokenPersistenceService refreshTokenPersistenceService;
    @Autowired ReservationService reservationService;
    @Autowired ReservationRepository reservationRepository;
    @Autowired RoomRepository roomRepository;
    @Autowired RefreshTokenRepository refreshTokenRepository;
    @Autowired RefreshTokenFamilyRepository refreshTokenFamilyRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired LoginAttemptRepository loginAttemptRepository;
    @Autowired UserRepository userRepository;
    @Autowired PasswordEncoder passwordEncoder;

    private SecurityTestSupport security;

    @BeforeEach
    void resetDatabase() {
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        refreshTokenRepository.deleteAll();
        refreshTokenFamilyRepository.deleteAll();
        loginAttemptRepository.deleteAll();
        authSessionRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    void reusesSingleClockBeanFromTimeConfig() {
        assertThat(applicationContext.getBeansOfType(Clock.class))
                .containsOnlyKeys("systemClock");
    }

    @Test
    void jwtPrincipalEnforcesMandatorySessionCheckPreservesRbacAndReservationContract() throws Exception {
        User student = security.seedUser("jwt.student@univ.test", "ValidPass123!", "Student Jwt", Role.STUDENT, true);

        // Un JWT dont le sid n'existe pas en base est obligatoirement rejeté en mode JWT.
        IssuedAccessToken orphanJwt = jwtTokenService.issueAccessToken(student, UUID.randomUUID());
        assertThatThrownBy(() -> jwtAuthenticationResolver.authenticate(orphanJwt.tokenValue()))
                .isInstanceOf(UnauthorizedException.class);

        // Avec une session JWT persistée active : authentification et /api/auth/me réussissent.
        IssuedRefreshTokenSession session = refreshTokenPersistenceService.issueSessionAndFamily(student);
        IssuedAccessToken issued = jwtTokenService.issueAccessToken(student, session.sessionId());

        Authentication auth = jwtAuthenticationResolver.authenticate(issued.tokenValue());
        assertThat(auth.getPrincipal()).isInstanceOf(User.class);
        User principal = (User) auth.getPrincipal();
        assertThat(principal.getId()).isEqualTo(student.getId());
        assertThat(principal.getRole()).isEqualTo(Role.STUDENT);
        assertThat(auth.getAuthorities())
                .extracting("authority")
                .containsExactly("ROLE_STUDENT");
        assertThat(auth.getDetails()).isInstanceOf(ValidatedAccessToken.class);
        assertThat(((ValidatedAccessToken) auth.getDetails()).sessionId()).isEqualTo(session.sessionId());

        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + issued.tokenValue()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("jwt.student@univ.test"))
                .andExpect(jsonPath("$.role").value("STUDENT"));

        // Contrat ReservationService préservé avec le principal résolu depuis le JWT.
        assertThat(reservationService.findMine(principal)).isEmpty();

        // Rôle modifié en base -> rejeté (pas d'escalade ou de rôle périmé).
        student.setRole(Role.STAFF);
        userRepository.saveAndFlush(student);
        assertThatThrownBy(() -> jwtAuthenticationResolver.authenticate(issued.tokenValue()))
                .isInstanceOf(UnauthorizedException.class);

        // Compte désactivé -> 403 Forbidden.
        student.setRole(Role.STUDENT);
        student.setActive(false);
        userRepository.saveAndFlush(student);
        assertThatThrownBy(() -> jwtAuthenticationResolver.authenticate(issued.tokenValue()))
                .isInstanceOf(ForbiddenException.class);

        // Session révoquée par sid -> rejetée immédiatement même si JWT non expiré et compte réactivé.
        student.setActive(true);
        userRepository.saveAndFlush(student);
        refreshTokenPersistenceService.revokeSession(session.sessionId());
        assertThatThrownBy(() -> jwtAuthenticationResolver.authenticate(issued.tokenValue()))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void jwtModeRejectsOpaqueSessionTokenWithoutAmbiguousFallback() throws Exception {
        User student = security.seedUser("opaque.rejected@univ.test", "ValidPass123!", "Opaque Rejected",
                Role.STUDENT, true);

        AuthSession opaqueSession = new AuthSession();
        opaqueSession.setSessionType(AuthSessionType.OPAQUE);
        opaqueSession.setTokenHash("a".repeat(64));
        opaqueSession.setUser(student);
        opaqueSession.setCreatedAt(Instant.now());
        opaqueSession.setExpiresAt(Instant.now().plusSeconds(3600));
        authSessionRepository.saveAndFlush(opaqueSession);

        // Même si une session opaque existe en base, un JWT forgé sur son sid est refusé (type OPAQUE != JWT)
        IssuedAccessToken jwtOnOpaqueSid = jwtTokenService.issueAccessToken(student, opaqueSession.getSessionId());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtOnOpaqueSid.tokenValue()))
                .andExpect(status().isUnauthorized());

        // Et un jeton opaque brut est également refusé en mode JWT (aucun fallback silencieux).
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Bearer some-opaque-token"))
                .andExpect(status().isUnauthorized());
    }
}
