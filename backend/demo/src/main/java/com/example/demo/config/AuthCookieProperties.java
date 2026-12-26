package com.example.demo.config;

import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration sécurisée du cookie HttpOnly portant le Refresh Token (SC-188 / SC-190).
 * {@code HttpOnly} est toujours activé côté serveur et n'est pas désactivable.
 * {@code Secure=false} est refusé au démarrage en mode JWT hors développement HTTP local explicite
 * ({@code allow-insecure-local-dev=true} + origines locales uniquement, jamais en profil production).
 */
@ConfigurationProperties(prefix = "smartcampus.security.cookie")
public record AuthCookieProperties(
        @DefaultValue("sc_refresh_token") String name,
        @DefaultValue("true") boolean secure,
        @DefaultValue("Strict") String sameSite,
        @DefaultValue("/api/auth") String path,
        @DefaultValue("") String domain,
        @DefaultValue("false") boolean allowInsecureLocalDev
) {
    private static final Set<String> ALLOWED_SAME_SITE = Set.of("Strict", "Lax", "None");
    private static final Pattern COOKIE_NAME_PATTERN = Pattern.compile("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$");

    public AuthCookieProperties {
        if (name == null || name.isBlank() || !COOKIE_NAME_PATTERN.matcher(name.trim()).matches()) {
            throw new IllegalArgumentException(
                    "smartcampus.security.cookie.name must be a valid non-blank RFC 6265 cookie token");
        }
        name = name.trim();

        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("smartcampus.security.cookie.path must not be blank");
        }
        path = path.trim();
        if (!(path.equals("/api/auth") || path.startsWith("/api/auth/"))
                || path.contains("..")
                || path.contains(";")
                || path.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException(
                    "smartcampus.security.cookie.path must be scoped to /api/auth (or a sub-path)");
        }

        if (sameSite == null || !ALLOWED_SAME_SITE.contains(sameSite.trim())) {
            throw new IllegalArgumentException(
                    "smartcampus.security.cookie.same-site must be one of Strict, Lax, None");
        }
        sameSite = sameSite.trim();

        if ("None".equals(sameSite) && !secure) {
            throw new IllegalArgumentException(
                    "smartcampus.security.cookie.secure must be true when same-site is None");
        }

        domain = domain == null ? "" : domain.trim();
        if (domain.contains(";") || domain.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("smartcampus.security.cookie.domain contains invalid characters");
        }
    }

    public boolean hasDomain() {
        return !domain.isEmpty();
    }
}
