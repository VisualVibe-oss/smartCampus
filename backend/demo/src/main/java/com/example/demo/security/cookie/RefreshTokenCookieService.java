package com.example.demo.security.cookie;

import com.example.demo.config.AuthCookieProperties;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Service;

/**
 * Construction et extraction sécurisées du cookie HttpOnly de Refresh Token (SC-188 / SC-190).
 */
@Service
@EnableConfigurationProperties(AuthCookieProperties.class)
public class RefreshTokenCookieService {

    private final AuthCookieProperties properties;

    public RefreshTokenCookieService(AuthCookieProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties is required");
    }

    public ResponseCookie createRefreshCookie(String rawRefreshToken, Instant expiresAt, Instant now) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw new IllegalArgumentException("rawRefreshToken is required");
        }
        Objects.requireNonNull(expiresAt, "expiresAt is required");
        Objects.requireNonNull(now, "now is required");
        Duration maxAge = Duration.between(now, expiresAt);
        if (maxAge.isNegative()) {
            maxAge = Duration.ZERO;
        }
        return baseBuilder(rawRefreshToken, maxAge).build();
    }

    public ResponseCookie clearRefreshCookie() {
        return baseBuilder("", Duration.ZERO).build();
    }

    public Optional<String> extractRefreshToken(HttpServletRequest request) {
        if (request == null || request.getCookies() == null) {
            return Optional.empty();
        }
        for (Cookie cookie : request.getCookies()) {
            if (properties.name().equals(cookie.getName())) {
                String value = cookie.getValue();
                if (value != null && !value.isBlank()) {
                    return Optional.of(value.trim());
                }
            }
        }
        return Optional.empty();
    }

    public AuthCookieProperties properties() {
        return properties;
    }

    private ResponseCookie.ResponseCookieBuilder baseBuilder(String value, Duration maxAge) {
        ResponseCookie.ResponseCookieBuilder builder = ResponseCookie.from(properties.name(), value)
                .httpOnly(true)
                .secure(properties.secure())
                .sameSite(properties.sameSite())
                .path(properties.path())
                .maxAge(maxAge);
        if (properties.hasDomain()) {
            builder.domain(properties.domain());
        }
        return builder;
    }
}
