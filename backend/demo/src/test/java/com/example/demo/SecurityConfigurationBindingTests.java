package com.example.demo;

import com.example.demo.config.AuthCleanupProperties;
import com.example.demo.config.AuthCookieProperties;
import com.example.demo.config.CorsProperties;
import com.example.demo.config.JwtConfig;
import com.example.demo.config.JwtProperties;
import com.example.demo.config.LoginAttemptProperties;
import com.example.demo.config.RefreshTokenProperties;
import com.example.demo.config.TimeConfig;
import com.example.demo.security.cookie.AuthCookieSecurityValidator;
import com.example.demo.security.cookie.RefreshTokenCookieService;
import com.example.demo.security.jwt.RsaKeyLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.http.ResponseCookie;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Mission 15B — Étapes 4 & 5 :
 * <ul>
 *   <li>Validation stricte de {@link AuthCookieProperties}, {@link RefreshTokenCookieService} et
 *       {@link AuthCookieSecurityValidator} (refus fail-fast au démarrage d'une configuration non sécurisée).</li>
 *   <li>Preuve réelle de binding Spring Boot des variables d'environnement (y compris propriétés kebab-case)
 *       via {@link SystemEnvironmentPropertySource} et {@link Binder}.</li>
 * </ul>
 */
class SecurityConfigurationBindingTests {

    @Configuration
    @EnableConfigurationProperties({
            JwtProperties.class,
            AuthCookieProperties.class,
            CorsProperties.class,
            RefreshTokenProperties.class,
            AuthCleanupProperties.class,
            LoginAttemptProperties.class
    })
    static class PropertiesOnlyConfig {
    }

    @Test
    void cookiePropertiesRejectBroadPathsInvalidNamesAndInsecureSameSiteNone() {
        assertThatThrownBy(() -> new AuthCookieProperties(
                "sc_refresh_token", true, "Strict", "/", "", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("/api/auth");

        assertThatThrownBy(() -> new AuthCookieProperties(
                "sc_refresh_token", true, "Strict", "/api", "", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("/api/auth");

        assertThatThrownBy(() -> new AuthCookieProperties(
                "sc_refresh_token", true, "Strict", "/api/auth/../admin", "", false))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new AuthCookieProperties(
                "bad;name", true, "Strict", "/api/auth", "", false))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new AuthCookieProperties(
                "sc_refresh_token", false, "None", "/api/auth", "", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("secure");

        // SameSite=None est accepté uniquement avec Secure=true
        AuthCookieProperties crossSite = new AuthCookieProperties(
                "sc_refresh_token", true, "None", "/api/auth", "auth.smartcampus.example", false);
        RefreshTokenCookieService cookieService = new RefreshTokenCookieService(crossSite);
        Instant now = Instant.parse("2026-12-26T15:00:00Z");
        Instant expiresAt = now.plus(Duration.ofHours(12));

        ResponseCookie issued = cookieService.createRefreshCookie("rt_sample_token", expiresAt, now);
        assertThat(issued.isHttpOnly()).isTrue();
        assertThat(issued.isSecure()).isTrue();
        assertThat(issued.getSameSite()).isEqualTo("None");
        assertThat(issued.getPath()).isEqualTo("/api/auth");
        assertThat(issued.getDomain()).isEqualTo("auth.smartcampus.example");
        assertThat(issued.getMaxAge()).isEqualTo(Duration.ofHours(12));

        ResponseCookie cleared = cookieService.clearRefreshCookie();
        assertThat(cleared.getName()).isEqualTo(issued.getName());
        assertThat(cleared.getValue()).isEmpty();
        assertThat(cleared.isHttpOnly()).isTrue();
        assertThat(cleared.isSecure()).isEqualTo(issued.isSecure());
        assertThat(cleared.getSameSite()).isEqualTo(issued.getSameSite());
        assertThat(cleared.getPath()).isEqualTo(issued.getPath());
        assertThat(cleared.getDomain()).isEqualTo(issued.getDomain());
        assertThat(cleared.getMaxAge()).isEqualTo(Duration.ZERO);
    }

    @Test
    void jwtModeStartupRefusesInsecureCookiesOutsideExplicitLocalDev() {
        ApplicationContextRunner baseRunner = new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class, AuthCookieSecurityValidator.class)
                .withPropertyValues("smartcampus.security.jwt.enabled=true");

        // 1. Par défaut (secure=true) -> démarre proprement même en profil prod / postgres
        baseRunner.withPropertyValues(
                        "spring.profiles.active=postgres,prod",
                        "smartcampus.security.cookie.secure=true",
                        "smartcampus.security.cors.allowed-origins=https://app.smartcampus.example")
                .run(ctx -> assertThat(ctx).hasNotFailed());

        // 2. secure=false sans allow-insecure-local-dev=true -> REFUSÉ au démarrage
        baseRunner.withPropertyValues(
                        "smartcampus.security.cookie.secure=false",
                        "smartcampus.security.cors.allowed-origins=http://localhost:3000")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasStackTraceContaining("allow-insecure-local-dev");
                });

        // 3. secure=false + allow-insecure-local-dev=true avec profil prod -> REFUSÉ au démarrage
        baseRunner.withPropertyValues(
                        "spring.profiles.active=prod",
                        "smartcampus.security.cookie.secure=false",
                        "smartcampus.security.cookie.allow-insecure-local-dev=true",
                        "smartcampus.security.cors.allowed-origins=http://localhost:3000")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasStackTraceContaining("production profile");
                });

        // 4. secure=false + allow-insecure-local-dev=true avec origine non locale / HTTPS -> REFUSÉ au démarrage
        baseRunner.withPropertyValues(
                        "smartcampus.security.cookie.secure=false",
                        "smartcampus.security.cookie.allow-insecure-local-dev=true",
                        "smartcampus.security.cors.allowed-origins=https://app.smartcampus.example")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasStackTraceContaining("non-local or HTTPS");
                });

        // 5. secure=false + allow-insecure-local-dev=true sans origine locale explicite -> REFUSÉ au démarrage
        baseRunner.withPropertyValues(
                        "smartcampus.security.cookie.secure=false",
                        "smartcampus.security.cookie.allow-insecure-local-dev=true",
                        "smartcampus.security.cors.allowed-origins=")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure())
                            .hasStackTraceContaining("explicit local HTTP CORS origins");
                });

        // 6. secure=false + allow-insecure-local-dev=true + origine http://localhost:3000 (hors prod) -> AUTORISÉ
        baseRunner.withPropertyValues(
                        "smartcampus.security.cookie.secure=false",
                        "smartcampus.security.cookie.allow-insecure-local-dev=true",
                        "smartcampus.security.cors.allowed-origins=http://localhost:3000,http://127.0.0.1:8080")
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    void documentedUnderscoreEnvironmentVariablesActuallyBindInSpringBoot(@TempDir Path tempDir) throws Exception {
        KeyPair keyPair = JwtAccessTokenTests.generateRsaKeyPair(2048);
        Path privFile = tempDir.resolve("jwt-private.pem");
        Path pubFile = tempDir.resolve("jwt-public.pem");
        Files.writeString(privFile, JwtAccessTokenTests.toPem("PRIVATE KEY", keyPair.getPrivate().getEncoded()),
                StandardCharsets.UTF_8);
        Files.writeString(pubFile, JwtAccessTokenTests.toPem("PUBLIC KEY", keyPair.getPublic().getEncoded()),
                StandardCharsets.UTF_8);

        Map<String, Object> env = new LinkedHashMap<>();
        env.put("SMARTCAMPUS_SECURITY_JWT_ENABLED", "true");
        env.put("SMARTCAMPUS_SECURITY_JWT_ISSUER", "smartcampus-env-issuer");
        env.put("SMARTCAMPUS_SECURITY_JWT_AUDIENCE", "smartcampus-env-aud");
        env.put("SMARTCAMPUS_SECURITY_JWT_KEY_ID", "env-key-2026");
        env.put("SMARTCAMPUS_SECURITY_JWT_PRIVATE_KEY_LOCATION", privFile.toUri().toString());
        env.put("SMARTCAMPUS_SECURITY_JWT_PUBLIC_KEY_LOCATION", pubFile.toUri().toString());
        env.put("SMARTCAMPUS_SECURITY_JWT_ACCESS_TOKEN_TTL", "PT10M");
        env.put("SMARTCAMPUS_SECURITY_JWT_CLOCK_SKEW", "PT15S");
        env.put("SMARTCAMPUS_SECURITY_REFRESH_TOKEN_TTL", "P5D");
        env.put("SMARTCAMPUS_SECURITY_REFRESH_TOKEN_FAMILY_MAX_TTL", "P20D");
        env.put("SMARTCAMPUS_SECURITY_COOKIE_NAME", "sc_env_rt");
        env.put("SMARTCAMPUS_SECURITY_COOKIE_SECURE", "true");
        env.put("SMARTCAMPUS_SECURITY_COOKIE_SAME_SITE", "Lax");
        env.put("SMARTCAMPUS_SECURITY_COOKIE_PATH", "/api/auth");
        env.put("SMARTCAMPUS_SECURITY_COOKIE_DOMAIN", "auth.env.example");
        env.put("SMARTCAMPUS_SECURITY_COOKIE_ALLOW_INSECURE_LOCAL_DEV", "false");
        env.put("SMARTCAMPUS_SECURITY_CORS_ALLOWED_ORIGINS", "https://env.smartcampus.example,http://localhost:3000");
        env.put("SMARTCAMPUS_SECURITY_CLEANUP_ENABLED", "false");
        env.put("SMARTCAMPUS_SECURITY_CLEANUP_INTERVAL", "PT2H");
        env.put("SMARTCAMPUS_SECURITY_CLEANUP_INITIAL_DELAY", "PT10M");
        env.put("SMARTCAMPUS_SECURITY_CLEANUP_EXPIRED_GRACE_PERIOD", "PT30M");
        env.put("SMARTCAMPUS_SECURITY_CLEANUP_BATCH_SIZE", "50");

        StandardEnvironment springEnv = new StandardEnvironment();
        springEnv.getPropertySources().addFirst(new SystemEnvironmentPropertySource("systemEnvironment", env));
        ConfigurationPropertySources.attach(springEnv);
        Binder binder = Binder.get(springEnv);

        JwtProperties jwt = binder.bind("smartcampus.security.jwt", JwtProperties.class).get();
        assertThat(jwt.enabled()).isTrue();
        assertThat(jwt.issuer()).isEqualTo("smartcampus-env-issuer");
        assertThat(jwt.audience()).isEqualTo("smartcampus-env-aud");
        assertThat(jwt.keyId()).isEqualTo("env-key-2026");
        assertThat(jwt.privateKeyLocation()).isNotNull();
        assertThat(jwt.publicKeyLocation()).isNotNull();
        assertThat(jwt.accessTokenTtl()).isEqualTo(Duration.ofMinutes(10));
        assertThat(jwt.clockSkew()).isEqualTo(Duration.ofSeconds(15));
        jwt.validateForActiveUse();

        RefreshTokenProperties refresh = binder.bind("smartcampus.security.refresh-token", RefreshTokenProperties.class)
                .get();
        assertThat(refresh.ttl()).isEqualTo(Duration.ofDays(5));
        assertThat(refresh.familyMaxTtl()).isEqualTo(Duration.ofDays(20));

        AuthCookieProperties cookie = binder.bind("smartcampus.security.cookie", AuthCookieProperties.class).get();
        assertThat(cookie.name()).isEqualTo("sc_env_rt");
        assertThat(cookie.secure()).isTrue();
        assertThat(cookie.sameSite()).isEqualTo("Lax");
        assertThat(cookie.path()).isEqualTo("/api/auth");
        assertThat(cookie.domain()).isEqualTo("auth.env.example");
        assertThat(cookie.allowInsecureLocalDev()).isFalse();

        CorsProperties cors = binder.bind("smartcampus.security.cors", CorsProperties.class).get();
        assertThat(cors.allowedOrigins()).containsExactly("https://env.smartcampus.example", "http://localhost:3000");

        AuthCleanupProperties cleanup = binder.bind("smartcampus.security.cleanup", AuthCleanupProperties.class).get();
        assertThat(cleanup.enabled()).isFalse();
        assertThat(cleanup.interval()).isEqualTo(Duration.ofHours(2));
        assertThat(cleanup.initialDelay()).isEqualTo(Duration.ofMinutes(10));
        assertThat(cleanup.expiredGracePeriod()).isEqualTo(Duration.ofMinutes(30));
        assertThat(cleanup.batchSize()).isEqualTo(50);

        // Vérifie aussi la résolution des placeholders @Scheduled via StandardEnvironment !
        assertThat(springEnv.resolvePlaceholders("${smartcampus.security.cleanup.interval:PT1H}"))
                .isEqualTo("PT2H");
        assertThat(springEnv.resolvePlaceholders("${smartcampus.security.cleanup.initial-delay:PT5M}"))
                .isEqualTo("PT10M");
    }

    @Test
    void environmentVariablesOverrideApplicationAndPostgresPropertiesAndLoadRealTempRsaKeys(@TempDir Path tempDir)
            throws Exception {
        KeyPair keyPair = JwtAccessTokenTests.generateRsaKeyPair(2048);
        Path privFile = tempDir.resolve("jwt-private.pem");
        Path pubFile = tempDir.resolve("jwt-public.pem");
        Files.writeString(privFile, JwtAccessTokenTests.toPem("PRIVATE KEY", keyPair.getPrivate().getEncoded()),
                StandardCharsets.UTF_8);
        Files.writeString(pubFile, JwtAccessTokenTests.toPem("PUBLIC KEY", keyPair.getPublic().getEncoded()),
                StandardCharsets.UTF_8);

        // Vérifie le chargement réel dans un ApplicationContext Spring Boot qui charge application.properties
        // + application-postgres.properties, surchargés par de vraies variables d'environnement (SystemEnvironmentPropertySource).
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("SMARTCAMPUS_SECURITY_JWT_ENABLED", "true");
        env.put("SMARTCAMPUS_SECURITY_JWT_ISSUER", "smartcampus-live-env");
        env.put("SMARTCAMPUS_SECURITY_JWT_AUDIENCE", "smartcampus-live-aud");
        env.put("SMARTCAMPUS_SECURITY_JWT_KEY_ID", "live-env-kid");
        env.put("SMARTCAMPUS_SECURITY_JWT_PRIVATE_KEY_LOCATION", privFile.toUri().toString());
        env.put("SMARTCAMPUS_SECURITY_JWT_PUBLIC_KEY_LOCATION", pubFile.toUri().toString());
        env.put("SMARTCAMPUS_SECURITY_JWT_ACCESS_TOKEN_TTL", "PT12M");
        env.put("SMARTCAMPUS_SECURITY_JWT_CLOCK_SKEW", "PT20S");
        env.put("SMARTCAMPUS_SECURITY_REFRESH_TOKEN_TTL", "P6D");
        env.put("SMARTCAMPUS_SECURITY_REFRESH_TOKEN_FAMILY_MAX_TTL", "P25D");
        env.put("SMARTCAMPUS_SECURITY_COOKIE_NAME", "sc_override_rt");
        env.put("SMARTCAMPUS_SECURITY_COOKIE_SECURE", "true");
        env.put("SMARTCAMPUS_SECURITY_COOKIE_SAME_SITE", "Lax");
        env.put("SMARTCAMPUS_SECURITY_COOKIE_PATH", "/api/auth");
        env.put("SMARTCAMPUS_SECURITY_COOKIE_ALLOW_INSECURE_LOCAL_DEV", "false");
        env.put("SMARTCAMPUS_SECURITY_CORS_ALLOWED_ORIGINS", "https://portal.smartcampus.example");
        env.put("SMARTCAMPUS_SECURITY_CLEANUP_ENABLED", "true");
        env.put("SMARTCAMPUS_SECURITY_CLEANUP_INTERVAL", "PT3H");
        env.put("SMARTCAMPUS_SECURITY_CLEANUP_INITIAL_DELAY", "PT8M");
        env.put("SMARTCAMPUS_SECURITY_CLEANUP_EXPIRED_GRACE_PERIOD", "PT45M");
        env.put("SMARTCAMPUS_SECURITY_CLEANUP_BATCH_SIZE", "250");
        env.put("SMARTCAMPUS_AUTH_LOGIN_ATTEMPTS_SECURITY_LOG_THRESHOLD", "4");
        env.put("SMARTCAMPUS_AUTH_LOGIN_ATTEMPTS_RETENTION", "PT12H");
        env.put("SMARTCAMPUS_AUTH_LOGIN_ATTEMPTS_MAX_ENTRIES", "5000");

        ResourcePropertySource appProps = new ResourcePropertySource(new ClassPathResource("application.properties"));
        ResourcePropertySource pgProps = new ResourcePropertySource(
                new ClassPathResource("application-postgres.properties"));

        new ApplicationContextRunner()
                .withInitializer(ctx -> {
                    ctx.getEnvironment().getPropertySources().addLast(pgProps);
                    ctx.getEnvironment().getPropertySources().addLast(appProps);
                    ctx.getEnvironment().getPropertySources()
                            .addFirst(new SystemEnvironmentPropertySource("systemEnvironment", env));
                    ConfigurationPropertySources.attach(ctx.getEnvironment());
                })
                .withUserConfiguration(
                        PropertiesOnlyConfig.class,
                        TimeConfig.class,
                        JwtConfig.class,
                        AuthCookieSecurityValidator.class)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();

                    JwtProperties jwt = ctx.getBean(JwtProperties.class);
                    assertThat(jwt.enabled()).isTrue();
                    assertThat(jwt.issuer()).isEqualTo("smartcampus-live-env");
                    assertThat(jwt.audience()).isEqualTo("smartcampus-live-aud");
                    assertThat(jwt.keyId()).isEqualTo("live-env-kid");
                    assertThat(jwt.accessTokenTtl()).isEqualTo(Duration.ofMinutes(12));
                    assertThat(jwt.clockSkew()).isEqualTo(Duration.ofSeconds(20));

                    // Vérifie que JwtConfig a réellement chargé et validé la paire RSA depuis les fichiers temporaires.
                    RsaKeyLoader.RsaKeyMaterial keys = ctx.getBean(RsaKeyLoader.RsaKeyMaterial.class);
                    assertThat(keys.publicKey().getModulus().bitLength()).isEqualTo(2048);

                    RefreshTokenProperties refresh = ctx.getBean(RefreshTokenProperties.class);
                    assertThat(refresh.ttl()).isEqualTo(Duration.ofDays(6));
                    assertThat(refresh.familyMaxTtl()).isEqualTo(Duration.ofDays(25));

                    AuthCookieProperties cookie = ctx.getBean(AuthCookieProperties.class);
                    assertThat(cookie.name()).isEqualTo("sc_override_rt");
                    assertThat(cookie.secure()).isTrue();
                    assertThat(cookie.sameSite()).isEqualTo("Lax");
                    assertThat(cookie.path()).isEqualTo("/api/auth");

                    CorsProperties cors = ctx.getBean(CorsProperties.class);
                    assertThat(cors.allowedOrigins()).containsExactly("https://portal.smartcampus.example");

                    AuthCleanupProperties cleanup = ctx.getBean(AuthCleanupProperties.class);
                    assertThat(cleanup.enabled()).isTrue();
                    assertThat(cleanup.interval()).isEqualTo(Duration.ofHours(3));
                    assertThat(cleanup.initialDelay()).isEqualTo(Duration.ofMinutes(8));
                    assertThat(cleanup.expiredGracePeriod()).isEqualTo(Duration.ofMinutes(45));
                    assertThat(cleanup.batchSize()).isEqualTo(250);

                    LoginAttemptProperties loginAttempts = ctx.getBean(LoginAttemptProperties.class);
                    assertThat(loginAttempts.securityLogThreshold()).isEqualTo(4);
                    assertThat(loginAttempts.retention()).isEqualTo(Duration.ofHours(12));
                    assertThat(loginAttempts.maxEntries()).isEqualTo(5000);
                });
    }
}
