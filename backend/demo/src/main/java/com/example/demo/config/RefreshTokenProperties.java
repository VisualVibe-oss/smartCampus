package com.example.demo.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Durées de vie configurables des Refresh Tokens et de leur famille absolue (SC-187).
 */
@ConfigurationProperties(prefix = "smartcampus.security.refresh-token")
public record RefreshTokenProperties(
        @DefaultValue("P7D") Duration ttl,
        @DefaultValue("P30D") Duration familyMaxTtl
) {
    public RefreshTokenProperties {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("smartcampus.security.refresh-token.ttl must be positive");
        }
        if (familyMaxTtl == null || familyMaxTtl.isZero() || familyMaxTtl.isNegative()) {
            throw new IllegalArgumentException("smartcampus.security.refresh-token.family-max-ttl must be positive");
        }
        if (ttl.compareTo(familyMaxTtl) > 0) {
            throw new IllegalArgumentException(
                    "smartcampus.security.refresh-token.ttl must not exceed family-max-ttl");
        }
    }
}
