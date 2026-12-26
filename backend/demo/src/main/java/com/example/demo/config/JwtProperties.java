package com.example.demo.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.core.io.Resource;

/**
 * Configuration externalisée des Access Tokens JWT RS256 (SC-186).
 * Aucune valeur secrète ni clé par défaut n'est définie : lorsque {@code enabled=true},
 * les clés RSA doivent être fournies depuis des fichiers externes sécurisés ou variables d'environnement.
 */
@ConfigurationProperties(prefix = "smartcampus.security.jwt")
public record JwtProperties(
        @DefaultValue("false") boolean enabled,
        String issuer,
        String audience,
        String keyId,
        Resource privateKeyLocation,
        Resource publicKeyLocation,
        String privateKeyPem,
        String publicKeyPem,
        @DefaultValue("PT15M") Duration accessTokenTtl,
        @DefaultValue("PT30S") Duration clockSkew
) {
    public void validateForActiveUse() {
        requireText(issuer, "smartcampus.security.jwt.issuer");
        requireText(audience, "smartcampus.security.jwt.audience");
        requireText(keyId, "smartcampus.security.jwt.key-id");

        if (accessTokenTtl == null || accessTokenTtl.isZero() || accessTokenTtl.isNegative()) {
            throw new IllegalArgumentException("smartcampus.security.jwt.access-token-ttl must be positive");
        }
        if (clockSkew == null || clockSkew.isNegative()) {
            throw new IllegalArgumentException("smartcampus.security.jwt.clock-skew must be non-negative");
        }

        boolean hasPrivateLocation = privateKeyLocation != null;
        boolean hasPrivatePem = privateKeyPem != null && !privateKeyPem.isBlank();
        if (hasPrivateLocation == hasPrivatePem) {
            throw new IllegalArgumentException(
                    "Exactly one of smartcampus.security.jwt.private-key-location or private-key-pem must be configured");
        }

        boolean hasPublicLocation = publicKeyLocation != null;
        boolean hasPublicPem = publicKeyPem != null && !publicKeyPem.isBlank();
        if (hasPublicLocation == hasPublicPem) {
            throw new IllegalArgumentException(
                    "Exactly one of smartcampus.security.jwt.public-key-location or public-key-pem must be configured");
        }
    }

    public String trimmedIssuer() {
        return issuer == null ? null : issuer.trim();
    }

    public String trimmedAudience() {
        return audience == null ? null : audience.trim();
    }

    public String trimmedKeyId() {
        return keyId == null ? null : keyId.trim();
    }

    private static void requireText(String value, String propertyName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(propertyName + " is required when JWT is enabled");
        }
    }

    @Override
    public String toString() {
        return "JwtProperties[enabled=" + enabled
                + ", issuer=" + issuer
                + ", audience=" + audience
                + ", keyId=" + keyId
                + ", privateKeyLocation=" + (privateKeyLocation != null ? privateKeyLocation.getDescription() : "null")
                + ", publicKeyLocation=" + (publicKeyLocation != null ? publicKeyLocation.getDescription() : "null")
                + ", privateKeyPem=" + (privateKeyPem != null && !privateKeyPem.isBlank() ? "<redacted>" : "null")
                + ", publicKeyPem=" + (publicKeyPem != null && !publicKeyPem.isBlank() ? "<redacted>" : "null")
                + ", accessTokenTtl=" + accessTokenTtl
                + ", clockSkew=" + clockSkew + "]";
    }
}
