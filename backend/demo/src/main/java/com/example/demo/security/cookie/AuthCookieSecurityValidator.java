package com.example.demo.security.cookie;

import com.example.demo.config.AuthCookieProperties;
import com.example.demo.config.CorsProperties;
import com.example.demo.config.JwtProperties;
import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Validation fail-fast au démarrage de la configuration des cookies d'authentification en mode JWT.
 *
 * <p>Garantit que {@code Secure=true} est imposé hors développement HTTP local explicite :
 * toute configuration {@code secure=false} est refusée au démarrage à moins que
 * {@code smartcampus.security.cookie.allow-insecure-local-dev=true} ne soit explicitement activé,
 * qu'aucun profil production ({@code prod}/{@code production}) ne soit actif, et que toutes les
 * origines CORS configurées soient strictement des origines HTTP locales ({@code localhost} /
 * {@code 127.0.0.1} / {@code [::1]}).
 */
@Component
public class AuthCookieSecurityValidator {

    private static final Set<String> PRODUCTION_PROFILES = Set.of("prod", "production");
    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]", "::1");

    public AuthCookieSecurityValidator(
            JwtProperties jwtProperties,
            AuthCookieProperties cookieProperties,
            CorsProperties corsProperties,
            Environment environment) {
        Objects.requireNonNull(jwtProperties, "jwtProperties is required");
        Objects.requireNonNull(cookieProperties, "cookieProperties is required");
        Objects.requireNonNull(corsProperties, "corsProperties is required");
        Objects.requireNonNull(environment, "environment is required");

        if (!jwtProperties.enabled()) {
            return;
        }

        boolean productionProfileActive = Arrays.stream(environment.getActiveProfiles())
                .map(profile -> profile.trim().toLowerCase(Locale.ROOT))
                .anyMatch(PRODUCTION_PROFILES::contains);

        if (productionProfileActive && cookieProperties.allowInsecureLocalDev()) {
            throw new IllegalStateException(
                    "smartcampus.security.cookie.allow-insecure-local-dev=true is forbidden when a production profile is active.");
        }

        if (!cookieProperties.secure()) {
            if (productionProfileActive) {
                throw new IllegalStateException(
                        "smartcampus.security.cookie.secure=false is forbidden when a production profile is active.");
            }
            if (!cookieProperties.allowInsecureLocalDev()) {
                throw new IllegalStateException(
                        "smartcampus.security.cookie.secure=false is forbidden in JWT mode outside explicit local development "
                                + "(set smartcampus.security.cookie.allow-insecure-local-dev=true with local HTTP CORS origins only).");
            }
            if (corsProperties.allowedOrigins().isEmpty()) {
                throw new IllegalStateException(
                        "smartcampus.security.cookie.secure=false requires explicit local HTTP CORS origins (localhost / 127.0.0.1).");
            }
            for (String origin : corsProperties.allowedOrigins()) {
                if (!isExplicitLocalHttpOrigin(origin)) {
                    throw new IllegalStateException(
                            "smartcampus.security.cookie.secure=false is forbidden with non-local or HTTPS CORS origin: "
                                    + origin);
                }
            }
        }
    }

    static boolean isExplicitLocalHttpOrigin(String origin) {
        try {
            URI uri = URI.create(origin);
            if (!"http".equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            String host = uri.getHost();
            return host != null && LOCAL_HOSTS.contains(host.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }
}
