package com.example.demo.security.jwt;

import com.example.demo.config.JwtProperties;
import com.example.demo.entity.Role;
import com.example.demo.entity.User;
import com.example.demo.exception.UnauthorizedException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.stereotype.Service;

/**
 * Service d'émission et de validation stricte des Access Tokens JWT RS256 (SC-186).
 * Ne journalise jamais le jeton brut ni aucune clé privée.
 */
@Service
@ConditionalOnProperty(prefix = "smartcampus.security.jwt", name = "enabled", havingValue = "true")
public class JwtTokenService {

    static final String INVALID_ACCESS_TOKEN_MESSAGE =
            "Jeton d'accès invalide ou expiré. Veuillez vous reconnecter.";

    private static final Logger LOGGER = LoggerFactory.getLogger(JwtTokenService.class);

    private final JwtEncoder jwtEncoder;
    private final JwtDecoder jwtDecoder;
    private final JwtProperties properties;
    private final Clock clock;

    public JwtTokenService(JwtEncoder jwtEncoder, JwtDecoder jwtDecoder, JwtProperties properties, Clock clock) {
        this.jwtEncoder = Objects.requireNonNull(jwtEncoder, "jwtEncoder is required");
        this.jwtDecoder = Objects.requireNonNull(jwtDecoder, "jwtDecoder is required");
        this.properties = Objects.requireNonNull(properties, "properties is required");
        this.clock = Objects.requireNonNull(clock, "clock is required");
    }

    public IssuedAccessToken issueAccessToken(User user, UUID sessionId) {
        Objects.requireNonNull(user, "user is required");
        UUID userId = Objects.requireNonNull(user.getId(), "user must be persisted before issuing a JWT");
        Role role = Objects.requireNonNull(user.getRole(), "user role is required");
        Objects.requireNonNull(sessionId, "sessionId is required");

        Instant issuedAt = Instant.now(clock);
        Instant expiresAt = issuedAt.plus(properties.accessTokenTtl());
        UUID tokenId = UUID.randomUUID();

        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256)
                .keyId(properties.trimmedKeyId())
                .type("JWT")
                .build();

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(properties.trimmedIssuer())
                .audience(List.of(properties.trimmedAudience()))
                .subject(userId.toString())
                .claim(SmartCampusJwtClaimsValidator.ROLE_CLAIM, role.name())
                .claim(SmartCampusJwtClaimsValidator.SESSION_ID_CLAIM, sessionId.toString())
                .id(tokenId.toString())
                .issuedAt(issuedAt)
                .expiresAt(expiresAt)
                .build();

        Jwt encodedJwt = jwtEncoder.encode(JwtEncoderParameters.from(header, claims));
        return new IssuedAccessToken(encodedJwt.getTokenValue(), tokenId, sessionId, issuedAt, expiresAt);
    }

    public ValidatedAccessToken validateAccessToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new UnauthorizedException(INVALID_ACCESS_TOKEN_MESSAGE);
        }

        Jwt jwt;
        try {
            jwt = jwtDecoder.decode(rawToken.trim());
        } catch (JwtException exception) {
            LOGGER.debug("JWT access token validation failed ({})", exception.getClass().getSimpleName());
            throw new UnauthorizedException(INVALID_ACCESS_TOKEN_MESSAGE);
        }

        try {
            UUID userId = UUID.fromString(jwt.getSubject());
            Role role = Role.valueOf(jwt.getClaimAsString(SmartCampusJwtClaimsValidator.ROLE_CLAIM));
            UUID sessionId = UUID.fromString(jwt.getClaimAsString(SmartCampusJwtClaimsValidator.SESSION_ID_CLAIM));
            UUID tokenId = UUID.fromString(jwt.getId());
            Instant issuedAt = Objects.requireNonNull(jwt.getIssuedAt(), "iat");
            Instant expiresAt = Objects.requireNonNull(jwt.getExpiresAt(), "exp");
            return new ValidatedAccessToken(userId, role, sessionId, tokenId, issuedAt, expiresAt);
        } catch (RuntimeException exception) {
            LOGGER.debug("JWT claims parsing failed ({})", exception.getClass().getSimpleName());
            throw new UnauthorizedException(INVALID_ACCESS_TOKEN_MESSAGE);
        }
    }
}
