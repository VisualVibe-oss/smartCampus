package com.example.demo.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Liste blanche CORS externalisée (SC-190).
 * Interdit strictement les origines génériques ({@code *}) lorsque les credentials sont activés.
 */
@ConfigurationProperties(prefix = "smartcampus.security.cors")
public record CorsProperties(
        @DefaultValue List<String> allowedOrigins,
        @DefaultValue({"GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"}) List<String> allowedMethods,
        @DefaultValue({"Authorization", "Content-Type", "X-XSRF-TOKEN", "X-Requested-With"}) List<String> allowedHeaders,
        @DefaultValue({"Location"}) List<String> exposedHeaders,
        @DefaultValue("PT1H") Duration maxAge
) {
    public CorsProperties {
        allowedOrigins = sanitizeList(allowedOrigins);
        for (String origin : allowedOrigins) {
            if ("*".equals(origin) || origin.contains("*")) {
                throw new IllegalArgumentException(
                        "Wildcard CORS origins are forbidden when credentials are enabled: " + origin);
            }
            if (!origin.startsWith("http://") && !origin.startsWith("https://")) {
                throw new IllegalArgumentException(
                        "CORS allowed origin must specify http:// or https:// scheme: " + origin);
            }
        }
        allowedMethods = sanitizeList(allowedMethods);
        allowedHeaders = sanitizeList(allowedHeaders);
        exposedHeaders = sanitizeList(exposedHeaders);
        if (maxAge == null || maxAge.isNegative()) {
            throw new IllegalArgumentException("smartcampus.security.cors.max-age must be non-negative");
        }
    }

    public boolean isOriginAllowed(String origin) {
        if (origin == null || origin.isBlank()) {
            return false;
        }
        return allowedOrigins.contains(origin.trim());
    }

    private static List<String> sanitizeList(List<String> values) {
        if (values == null) {
            return List.of();
        }
        return values.stream()
                .filter(v -> v != null && !v.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
    }
}
