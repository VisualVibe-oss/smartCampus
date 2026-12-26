package com.example.demo.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration du nettoyage planifié des sessions, familles et tentatives expirées (SC-190).
 */
@ConfigurationProperties(prefix = "smartcampus.security.cleanup")
public record AuthCleanupProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("PT1H") Duration interval,
        @DefaultValue("PT5M") Duration initialDelay,
        @DefaultValue("PT1H") Duration expiredGracePeriod,
        @DefaultValue("100") int batchSize
) {
    public AuthCleanupProperties {
        if (interval == null || interval.isZero() || interval.isNegative()) {
            throw new IllegalArgumentException("smartcampus.security.cleanup.interval must be positive");
        }
        if (initialDelay == null || initialDelay.isNegative()) {
            throw new IllegalArgumentException("smartcampus.security.cleanup.initial-delay must be non-negative");
        }
        if (expiredGracePeriod == null || expiredGracePeriod.isNegative()) {
            throw new IllegalArgumentException("smartcampus.security.cleanup.expired-grace-period must be non-negative");
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException("smartcampus.security.cleanup.batch-size must be >= 1");
        }
    }
}
