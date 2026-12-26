package com.example.demo.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "smartcampus.auth.login-attempts")
public record LoginAttemptProperties(
        @DefaultValue("3") int securityLogThreshold,
        @DefaultValue("PT24H") Duration retention,
        @DefaultValue("10000") int maxEntries
) {
    public LoginAttemptProperties {
        if (securityLogThreshold < 1) {
            throw new IllegalArgumentException("smartcampus.auth.login-attempts.security-log-threshold must be >= 1");
        }
        if (retention == null || retention.isZero() || retention.isNegative()) {
            throw new IllegalArgumentException("smartcampus.auth.login-attempts.retention must be positive");
        }
        if (maxEntries < 1) {
            throw new IllegalArgumentException("smartcampus.auth.login-attempts.max-entries must be >= 1");
        }
    }
}
