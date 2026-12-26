package com.example.demo.config;

import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration sécurisée du cookie HttpOnly portant le Refresh Token (SC-188 / SC-190).
 * {@code HttpOnly} est toujours activé côté serveur et n'est pas désactivable.
 */
@ConfigurationProperties(prefix = "smartcampus.security.cookie")
public record AuthCookieProperties(
        @DefaultValue("sc_refresh_token") String name,
        @DefaultValue("true") boolean secure,
        @DefaultValue("Strict") String sameSite,
        @DefaultValue("/api/auth") String path,
        @DefaultValue("") String domain
) {
    private static final Set<String> ALLOWED_SAME_SITE = Set.of("Strict", "Lax", "None");

    public AuthCookieProperties {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("smartcampus.security.cookie.name must not be blank");
        }
        name = name.trim();

        if (path == null || path.isBlank() || !path.trim().startsWith("/")) {
            throw new IllegalArgumentException("smartcampus.security.cookie.path must start with '/'");
        }
        path = path.trim();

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
    }

    public boolean hasDomain() {
        return !domain.isEmpty();
    }
}
