package com.example.demo;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.demo.config.JwtConfig;
import com.example.demo.config.JwtProperties;
import com.example.demo.config.TimeConfig;
import com.example.demo.entity.Role;
import com.example.demo.entity.User;
import com.example.demo.exception.UnauthorizedException;
import com.example.demo.security.jwt.IssuedAccessToken;
import com.example.demo.security.jwt.JwtTokenService;
import com.example.demo.security.jwt.RsaKeyLoader;
import com.example.demo.security.jwt.RsaKeyLoader.RsaKeyMaterial;
import com.example.demo.security.jwt.SmartCampusJwtClaimsValidator;
import com.example.demo.security.jwt.ValidatedAccessToken;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.PlainHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests unitaires complets des Access Tokens JWT RS256 et de la configuration des clés (SC-186).
 * Toutes les paires RSA sont éphémères et générées uniquement en mémoire pour les tests.
 */
class JwtAccessTokenTests {

    private static final Instant NOW = Instant.parse("2026-12-26T12:00:00Z");
    private static final String ISSUER = "smartcampus-api-test";
    private static final String AUDIENCE = "smartcampus-clients-test";
    private static final String KEY_ID = "test-rsa-2026-01";

    private static KeyPair primaryRsaPair;
    private static KeyPair foreignRsaPair;
    private static String primaryPrivatePem;
    private static String primaryPublicPem;
    private static String foreignPublicPem;

    private MutableClock clock;
    private JwtProperties properties;
    private JwtTokenService jwtTokenService;

    @BeforeAll
    static void generateEphemeralTestKeys() throws Exception {
        primaryRsaPair = generateRsaKeyPair(2048);
        foreignRsaPair = generateRsaKeyPair(2048);
        primaryPrivatePem = toPem("PRIVATE KEY", primaryRsaPair.getPrivate().getEncoded());
        primaryPublicPem = toPem("PUBLIC KEY", primaryRsaPair.getPublic().getEncoded());
        foreignPublicPem = toPem("PUBLIC KEY", foreignRsaPair.getPublic().getEncoded());
    }

    @BeforeEach
    void setUp() {
        clock = new MutableClock(NOW);
        properties = new JwtProperties(
                true,
                ISSUER,
                AUDIENCE,
                KEY_ID,
                null,
                null,
                primaryPrivatePem,
                primaryPublicPem,
                Duration.ofMinutes(15),
                Duration.ofSeconds(30));

        RsaKeyMaterial keys = RsaKeyLoader.loadAndValidate(properties);
        RSAKey rsaKey = new RSAKey.Builder(keys.publicKey())
                .privateKey(keys.privateKey())
                .keyID(KEY_ID)
                .algorithm(JWSAlgorithm.RS256)
                .build();
        JwtEncoder encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(rsaKey)));
        JwtDecoder decoder = JwtConfig.buildStrictRs256Decoder(keys.publicKey(), properties, clock);
        jwtTokenService = new JwtTokenService(encoder, decoder, properties, clock);
    }

    @Test
    void validJwtContainsAllMandatoryClaimsAndValidatesCleanly() throws Exception {
        User user = user(UUID.randomUUID(), Role.STAFF);
        UUID sessionId = UUID.randomUUID();

        IssuedAccessToken issued = jwtTokenService.issueAccessToken(user, sessionId);

        assertThat(issued.issuedAt()).isEqualTo(NOW);
        assertThat(issued.expiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(15)));
        assertThat(issued.expiresInSeconds()).isEqualTo(900L);
        assertThat(issued.sessionId()).isEqualTo(sessionId);
        assertThat(issued.tokenId()).isNotNull();

        SignedJWT parsed = SignedJWT.parse(issued.tokenValue());
        assertThat(parsed.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.RS256);
        assertThat(parsed.getHeader().getKeyID()).isEqualTo(KEY_ID);
        assertThat(parsed.getHeader().getType()).isEqualTo(JOSEObjectType.JWT);
        assertThat(parsed.getJWTClaimsSet().getIssuer()).isEqualTo(ISSUER);
        assertThat(parsed.getJWTClaimsSet().getAudience()).containsExactly(AUDIENCE);
        assertThat(parsed.getJWTClaimsSet().getSubject()).isEqualTo(user.getId().toString());
        assertThat(parsed.getJWTClaimsSet().getStringClaim("role")).isEqualTo("STAFF");
        assertThat(parsed.getJWTClaimsSet().getStringClaim("sid")).isEqualTo(sessionId.toString());
        assertThat(parsed.getJWTClaimsSet().getJWTID()).isEqualTo(issued.tokenId().toString());

        ValidatedAccessToken validated = jwtTokenService.validateAccessToken(issued.tokenValue());
        assertThat(validated.userId()).isEqualTo(user.getId());
        assertThat(validated.role()).isEqualTo(Role.STAFF);
        assertThat(validated.sessionId()).isEqualTo(sessionId);
        assertThat(validated.tokenId()).isEqualTo(issued.tokenId());
        assertThat(validated.issuedAt()).isEqualTo(NOW);
        assertThat(validated.expiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(15)));
    }

    @Test
    void expiredJwtIsRejected() {
        IssuedAccessToken issued = jwtTokenService.issueAccessToken(user(UUID.randomUUID(), Role.STUDENT),
                UUID.randomUUID());

        clock.advance(Duration.ofMinutes(16));

        assertThatThrownBy(() -> jwtTokenService.validateAccessToken(issued.tokenValue()))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageNotContaining(issued.tokenValue());
    }

    @Test
    void invalidSignatureFromDifferentRsaKeyIsRejected() throws Exception {
        String foreignSigned = signWithRsa(validClaimsBuilder().build(), (RSAPrivateKey) foreignRsaPair.getPrivate(),
                JWSAlgorithm.RS256);

        assertThatThrownBy(() -> jwtTokenService.validateAccessToken(foreignSigned))
                .isInstanceOf(UnauthorizedException.class);

        // Charge utile altérée après signature
        IssuedAccessToken issued = jwtTokenService.issueAccessToken(user(UUID.randomUUID(), Role.STUDENT),
                UUID.randomUUID());
        String[] parts = issued.tokenValue().split("\\.");
        String tamperedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(parts[1].concat("x").getBytes(StandardCharsets.UTF_8));
        String tampered = parts[0] + "." + tamperedPayload + "." + parts[2];

        assertThatThrownBy(() -> jwtTokenService.validateAccessToken(tampered))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void disallowedAlgorithmsAreRejected() throws Exception {
        JWTClaimsSet claims = validClaimsBuilder().build();

        // alg=none
        String plainJwt = new PlainJWT(new PlainHeader.Builder().type(JOSEObjectType.JWT).build(), claims).serialize();
        assertThatThrownBy(() -> jwtTokenService.validateAccessToken(plainJwt))
                .isInstanceOf(UnauthorizedException.class);

        // alg=HS256 (attaque par confusion d'algorithme)
        SignedJWT hs256Jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build(),
                claims);
        hs256Jwt.sign(new MACSigner("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> jwtTokenService.validateAccessToken(hs256Jwt.serialize()))
                .isInstanceOf(UnauthorizedException.class);

        // alg=RS384 et alg=RS512 (seul RS256 est autorisé)
        String rs384 = signWithRsa(claims, (RSAPrivateKey) primaryRsaPair.getPrivate(), JWSAlgorithm.RS384);
        String rs512 = signWithRsa(claims, (RSAPrivateKey) primaryRsaPair.getPrivate(), JWSAlgorithm.RS512);
        assertThatThrownBy(() -> jwtTokenService.validateAccessToken(rs384))
                .isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> jwtTokenService.validateAccessToken(rs512))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void wrongIssuerIsRejected() throws Exception {
        String token = signPrimaryRs256(validClaimsBuilder().issuer("untrusted-issuer").build());
        assertThatThrownBy(() -> jwtTokenService.validateAccessToken(token))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void wrongAudienceIsRejected() throws Exception {
        String token = signPrimaryRs256(validClaimsBuilder().audience("other-service").build());
        assertThatThrownBy(() -> jwtTokenService.validateAccessToken(token))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void missingMandatoryClaimsAndIncoherentDatesAreRejected() throws Exception {
        List<JWTClaimsSet> invalidClaimsSets = List.of(
                validClaimsBuilder().issuer(null).build(),
                validClaimsBuilder().audience((List<String>) null).build(),
                validClaimsBuilder().subject(null).build(),
                validClaimsBuilder().claim("role", null).build(),
                validClaimsBuilder().claim("sid", null).build(),
                validClaimsBuilder().jwtID(null).build(),
                validClaimsBuilder().issueTime(null).build(),
                validClaimsBuilder().expirationTime(null).build(),
                // exp <= iat
                validClaimsBuilder().issueTime(Date.from(NOW)).expirationTime(Date.from(NOW)).build(),
                // iat dans le futur au-delà du skew
                validClaimsBuilder()
                        .issueTime(Date.from(NOW.plusSeconds(120)))
                        .expirationTime(Date.from(NOW.plusSeconds(900)))
                        .build()
        );

        for (JWTClaimsSet claims : invalidClaimsSets) {
            String token = signPrimaryRs256(claims);
            assertThatThrownBy(() -> jwtTokenService.validateAccessToken(token))
                    .isInstanceOf(UnauthorizedException.class);
        }
    }

    @Test
    void invalidSessionIdIsRejected() throws Exception {
        String nonUuidSid = signPrimaryRs256(validClaimsBuilder().claim("sid", "not-a-uuid").build());
        String blankSid = signPrimaryRs256(validClaimsBuilder().claim("sid", "   ").build());

        assertThatThrownBy(() -> jwtTokenService.validateAccessToken(nonUuidSid))
                .isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> jwtTokenService.validateAccessToken(blankSid))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void invalidRoleIsRejected() throws Exception {
        String unknownRole = signPrimaryRs256(validClaimsBuilder().claim("role", "SUPERADMIN").build());
        String nonUuidSub = signPrimaryRs256(validClaimsBuilder().subject("not-a-uuid").build());

        assertThatThrownBy(() -> jwtTokenService.validateAccessToken(unknownRole))
                .isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> jwtTokenService.validateAccessToken(nonUuidSub))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void invalidKeyConfigurationFailsFastWithoutGeneratingKeys() throws Exception {
        // Clés absentes
        JwtProperties missingKeys = new JwtProperties(
                true, ISSUER, AUDIENCE, KEY_ID, null, null, null, null, Duration.ofMinutes(15), Duration.ofSeconds(30));
        assertThatThrownBy(() -> RsaKeyLoader.loadAndValidate(missingKeys))
                .isInstanceOf(IllegalArgumentException.class);

        // Paire incohérente (clé privée 1 + clé publique 2)
        JwtProperties mismatched = new JwtProperties(
                true, ISSUER, AUDIENCE, KEY_ID, null, null, primaryPrivatePem, foreignPublicPem,
                Duration.ofMinutes(15), Duration.ofSeconds(30));
        assertThatThrownBy(() -> RsaKeyLoader.loadAndValidate(mismatched))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("same key pair");

        // PEM corrompu
        JwtProperties malformed = new JwtProperties(
                true, ISSUER, AUDIENCE, KEY_ID,
                new ByteArrayResource("not-a-pem".getBytes(StandardCharsets.UTF_8)),
                new ByteArrayResource("not-a-pem".getBytes(StandardCharsets.UTF_8)),
                null, null, Duration.ofMinutes(15), Duration.ofSeconds(30));
        assertThatThrownBy(() -> RsaKeyLoader.loadAndValidate(malformed))
                .isInstanceOf(IllegalStateException.class);

        // Fichier inexistant
        JwtProperties missingFile = new JwtProperties(
                true, ISSUER, AUDIENCE, KEY_ID,
                new FileSystemResource("/path/does/not/exist/private.pem"),
                new FileSystemResource("/path/does/not/exist/public.pem"),
                null, null, Duration.ofMinutes(15), Duration.ofSeconds(30));
        assertThatThrownBy(() -> RsaKeyLoader.loadAndValidate(missingFile))
                .isInstanceOf(IllegalStateException.class);

        // Clé RSA trop faible (< 2048 bits)
        KeyPair weakPair = generateRsaKeyPair(1024);
        JwtProperties weakKeys = new JwtProperties(
                true, ISSUER, AUDIENCE, KEY_ID, null, null,
                toPem("PRIVATE KEY", weakPair.getPrivate().getEncoded()),
                toPem("PUBLIC KEY", weakPair.getPublic().getEncoded()),
                Duration.ofMinutes(15), Duration.ofSeconds(30));
        assertThatThrownBy(() -> RsaKeyLoader.loadAndValidate(weakKeys))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("2048");

        // Contexte Spring : démarre sans erreur quand enabled=false (aucune clé générée) et échoue si enabled=true sans clés
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(TimeConfig.class, JwtConfig.class);

        runner.withPropertyValues("smartcampus.security.jwt.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(JwtEncoder.class);
                    assertThat(context).doesNotHaveBean(JwtDecoder.class);
                });

        runner.withPropertyValues(
                        "smartcampus.security.jwt.enabled=true",
                        "smartcampus.security.jwt.issuer=" + ISSUER,
                        "smartcampus.security.jwt.audience=" + AUDIENCE,
                        "smartcampus.security.jwt.key-id=" + KEY_ID)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void rawTokenAndPrivateKeyNeverAppearInLogsOrToString() {
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
        try {
            IssuedAccessToken issued = jwtTokenService.issueAccessToken(
                    user(UUID.randomUUID(), Role.ADMIN), UUID.randomUUID());

            assertThat(issued.toString()).doesNotContain(issued.tokenValue()).contains("<redacted>");
            assertThat(properties.toString()).doesNotContain(primaryPrivatePem).contains("<redacted>");

            jwtTokenService.validateAccessToken(issued.tokenValue());

            clock.advance(Duration.ofMinutes(20));
            assertThatThrownBy(() -> jwtTokenService.validateAccessToken(issued.tokenValue()))
                    .isInstanceOf(UnauthorizedException.class)
                    .hasMessageNotContaining(issued.tokenValue());

            String malformedToken = "eyJhbGciOiJSUzI1NiJ9.malformed.secretSignatureFragment12345";
            assertThatThrownBy(() -> jwtTokenService.validateAccessToken(malformedToken))
                    .isInstanceOf(UnauthorizedException.class)
                    .hasMessageNotContaining(malformedToken);

            List<String> logMessages = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();
            assertThat(logMessages)
                    .noneMatch(msg -> msg.contains(issued.tokenValue()))
                    .noneMatch(msg -> msg.contains(malformedToken))
                    .noneMatch(msg -> msg.contains("BEGIN PRIVATE KEY"));
        } finally {
            root.detachAppender(appender);
            appender.stop();
        }
    }

    private JWTClaimsSet.Builder validClaimsBuilder() {
        return new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .subject(UUID.randomUUID().toString())
                .claim(SmartCampusJwtClaimsValidator.ROLE_CLAIM, Role.STUDENT.name())
                .claim(SmartCampusJwtClaimsValidator.SESSION_ID_CLAIM, UUID.randomUUID().toString())
                .jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(NOW))
                .expirationTime(Date.from(NOW.plus(Duration.ofMinutes(15))));
    }

    private String signPrimaryRs256(JWTClaimsSet claims) throws Exception {
        return signWithRsa(claims, (RSAPrivateKey) primaryRsaPair.getPrivate(), JWSAlgorithm.RS256);
    }

    private static String signWithRsa(JWTClaimsSet claims, RSAPrivateKey privateKey, JWSAlgorithm algorithm)
            throws Exception {
        JWSHeader header = new JWSHeader.Builder(algorithm)
                .keyID(KEY_ID)
                .type(JOSEObjectType.JWT)
                .build();
        SignedJWT signedJWT = new SignedJWT(header, claims);
        signedJWT.sign(new RSASSASigner(privateKey));
        return signedJWT.serialize();
    }

    private static User user(UUID id, Role role) {
        User user = new User();
        user.setId(id);
        user.setEmail("user@univ.test");
        user.setFullName("Test User");
        user.setPasswordHash("unused");
        user.setRole(role);
        user.setActive(true);
        return user;
    }

    static KeyPair generateRsaKeyPair(int bits) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(bits);
        return generator.generateKeyPair();
    }

    static String toPem(String type, byte[] encoded) {
        String base64 = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8)).encodeToString(encoded);
        return "-----BEGIN " + type + "-----\n" + base64 + "\n-----END " + type + "-----\n";
    }
}
