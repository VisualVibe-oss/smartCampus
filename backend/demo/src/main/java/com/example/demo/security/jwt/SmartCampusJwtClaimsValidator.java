package com.example.demo.security.jwt;

import com.example.demo.entity.Role;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Validateur strict des claims obligatoires et de la cohérence temporelle des JWT RS256 SmartCampus (SC-186).
 * N'inclut jamais le jeton brut dans les erreurs retournées.
 */
public class SmartCampusJwtClaimsValidator implements OAuth2TokenValidator<Jwt> {

    public static final String ROLE_CLAIM = "role";
    public static final String SESSION_ID_CLAIM = "sid";

    private static final String REQUIRED_ALGORITHM = "RS256";

    private final Clock clock;
    private final Duration clockSkew;

    public SmartCampusJwtClaimsValidator(Clock clock, Duration clockSkew) {
        this.clock = Objects.requireNonNull(clock, "clock is required");
        this.clockSkew = Objects.requireNonNull(clockSkew, "clockSkew is required");
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        if (jwt == null) {
            return failure("JWT is missing");
        }

        Object algorithm = jwt.getHeaders().get("alg");
        if (!REQUIRED_ALGORITHM.equals(algorithm)) {
            return failure("JWT algorithm must be RS256");
        }

        if (!isValidUuid(jwt.getSubject())) {
            return failure("JWT claim 'sub' must be a valid UUID");
        }

        if (!isValidRole(jwt.getClaimAsString(ROLE_CLAIM))) {
            return failure("JWT claim 'role' must be a valid SmartCampus role");
        }

        if (!isValidUuid(jwt.getClaimAsString(SESSION_ID_CLAIM))) {
            return failure("JWT claim 'sid' must be a valid UUID");
        }

        if (!isValidUuid(jwt.getId())) {
            return failure("JWT claim 'jti' must be a valid UUID");
        }

        Instant issuedAt = jwt.getIssuedAt();
        Instant expiresAt = jwt.getExpiresAt();
        if (issuedAt == null) {
            return failure("JWT claim 'iat' is required");
        }
        if (expiresAt == null) {
            return failure("JWT claim 'exp' is required");
        }
        if (!expiresAt.isAfter(issuedAt)) {
            return failure("JWT claim 'exp' must be strictly after 'iat'");
        }

        Instant latestAllowedIssuedAt = Instant.now(clock).plus(clockSkew);
        if (issuedAt.isAfter(latestAllowedIssuedAt)) {
            return failure("JWT claim 'iat' is in the future");
        }

        return OAuth2TokenValidatorResult.success();
    }

    private static boolean isValidUuid(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        try {
            UUID.fromString(value.trim());
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static boolean isValidRole(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        try {
            Role.valueOf(value.trim());
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static OAuth2TokenValidatorResult failure(String description) {
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", description, null));
    }
}
