package com.example.demo.service;

import com.example.demo.config.JwtProperties;
import com.example.demo.dto.LoginRequest;
import com.example.demo.dto.LoginResponse;
import com.example.demo.dto.UserResponse;
import com.example.demo.entity.AuthSession;
import com.example.demo.entity.AuthSessionType;
import com.example.demo.entity.User;
import com.example.demo.exception.ForbiddenException;
import com.example.demo.exception.RefreshTokenReuseException;
import com.example.demo.exception.UnauthorizedException;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.UserRepository;
import com.example.demo.security.jwt.IssuedAccessToken;
import com.example.demo.security.jwt.JwtTokenService;
import com.example.demo.security.jwt.ValidatedAccessToken;
import com.example.demo.security.refresh.IssuedRefreshTokenSession;
import com.example.demo.security.refresh.RefreshTokenPersistenceService;
import com.example.demo.security.refresh.RefreshTokenPersistenceService.RotatedRefreshToken;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class AuthService {

    static final String INVALID_CREDENTIALS = "Adresse e-mail ou mot de passe incorrect.";
    static final String DISABLED_ACCOUNT = "Ce compte est désactivé. Contactez l'administration.";
    static final String SESSION_REQUIRED =
            "Authentification requise : fournissez un jeton Bearer valide.";
    static final String INVALID_SESSION =
            "Session invalide ou expirée. Veuillez vous reconnecter.";

    private static final Logger SECURITY_LOGGER = LoggerFactory.getLogger(
            LoginAttemptService.SECURITY_AUDIT_LOGGER_NAME);

    public record AuthLoginOutcome(
            LoginResponse response,
            String rawRefreshToken,
            Instant refreshExpiresAt,
            Instant issuedAt) {

        public boolean hasRefreshCookie() {
            return rawRefreshToken != null && !rawRefreshToken.isBlank() && refreshExpiresAt != null;
        }

        @Override
        public String toString() {
            return "AuthLoginOutcome[hasRefreshCookie=" + hasRefreshCookie()
                    + ", refreshExpiresAt=" + refreshExpiresAt + "]";
        }
    }

    private final UserRepository userRepository;
    private final AuthSessionRepository sessionRepository;
    private final PasswordEncoder passwordEncoder;
    private final LoginAttemptService loginAttemptService;
    private final RefreshTokenPersistenceService refreshTokenPersistenceService;
    private final JwtProperties jwtProperties;
    private final JwtTokenService jwtTokenService;
    private final Duration sessionTtl;
    private final Set<String> institutionalDomains;
    private final SecureRandom secureRandom = new SecureRandom();

    public AuthService(
            UserRepository userRepository,
            AuthSessionRepository sessionRepository,
            PasswordEncoder passwordEncoder,
            LoginAttemptService loginAttemptService,
            RefreshTokenPersistenceService refreshTokenPersistenceService,
            JwtProperties jwtProperties,
            ObjectProvider<JwtTokenService> jwtTokenServiceProvider,
            @Value("${smartcampus.auth.session-ttl:PT8H}") Duration sessionTtl,
            @Value("${smartcampus.auth.institutional-domains:}") String institutionalDomains) {
        this.userRepository = userRepository;
        this.sessionRepository = sessionRepository;
        this.passwordEncoder = passwordEncoder;
        this.loginAttemptService = loginAttemptService;
        this.refreshTokenPersistenceService = refreshTokenPersistenceService;
        this.jwtProperties = Objects.requireNonNull(jwtProperties, "jwtProperties is required");
        this.jwtTokenService = jwtTokenServiceProvider.getIfAvailable();
        this.sessionTtl = sessionTtl;
        this.institutionalDomains = parseDomains(institutionalDomains);
        if (this.jwtProperties.enabled() && this.jwtTokenService == null) {
            throw new IllegalStateException(
                    "JWT mode is enabled (smartcampus.security.jwt.enabled=true) but JwtTokenService is missing.");
        }
    }

    @Transactional
    public LoginResponse login(LoginRequest request) {
        return loginWithSession(request).response();
    }

    @Transactional
    public AuthLoginOutcome loginWithSession(LoginRequest request) {
        String normalizedEmail = loginAttemptService.normalizeIdentifier(request.email());
        checkInstitutionalDomain(normalizedEmail);

        User user = userRepository.findByEmailIgnoreCase(normalizedEmail).orElse(null);
        if (user == null
                || request.password().getBytes(StandardCharsets.UTF_8).length > 72
                || !passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            loginAttemptService.recordFailure(normalizedEmail, LoginAttemptService.FailureReason.INVALID_CREDENTIALS);
            throw new UnauthorizedException(INVALID_CREDENTIALS);
        }

        if (!user.isActive()) {
            loginAttemptService.recordFailure(normalizedEmail, LoginAttemptService.FailureReason.ACCOUNT_DISABLED);
            throw new ForbiddenException(DISABLED_ACCOUNT);
        }

        if (jwtProperties.enabled()) {
            // Persistance de la session JWT, famille, Refresh Token initial et émission du JWT dans une même transaction.
            IssuedRefreshTokenSession refreshSession = refreshTokenPersistenceService.issueSessionAndFamily(user);
            IssuedAccessToken accessToken = jwtTokenService.issueAccessToken(user, refreshSession.sessionId());
            loginAttemptService.recordSuccess(normalizedEmail);

            LoginResponse response = new LoginResponse(
                    accessToken.tokenValue(),
                    "Bearer",
                    accessToken.expiresAt(),
                    toResponse(user));
            return new AuthLoginOutcome(
                    response,
                    refreshSession.rawRefreshToken(),
                    refreshSession.expiresAt(),
                    refreshSession.createdAt());
        }

        Instant now = Instant.now();
        sessionRepository.deleteBySessionTypeAndExpiresAtBefore(AuthSessionType.OPAQUE, now);

        String token = generateToken();
        AuthSession session = new AuthSession();
        session.setSessionType(AuthSessionType.OPAQUE);
        session.setTokenHash(hashToken(token));
        session.setUser(user);
        session.setCreatedAt(now);
        session.setExpiresAt(now.plus(sessionTtl));
        sessionRepository.saveAndFlush(session);

        loginAttemptService.recordSuccess(normalizedEmail);

        LoginResponse response = new LoginResponse(token, "Bearer", session.getExpiresAt(), toResponse(user));
        return new AuthLoginOutcome(response, null, null, now);
    }

    /**
     * Renouvellement atomique d'une session JWT via son Refresh Token opaque (SC-188).
     * Si l'émission du nouveau JWT échoue, la rotation est intégralement annulée (rollback).
     * En cas de réutilisation d'un Refresh Token consommé ou révoqué, la révocation de toute
     * la famille est persistée ({@code noRollbackFor = RefreshTokenReuseException.class}).
     */
    @Transactional(noRollbackFor = RefreshTokenReuseException.class)
    public AuthLoginOutcome refreshJwtSession(String rawRefreshToken) {
        if (!jwtProperties.enabled()) {
            throw new UnauthorizedException(INVALID_SESSION);
        }
        RotatedRefreshToken rotated = refreshTokenPersistenceService.rotateWithUser(
                rawRefreshToken,
                refreshTokenPersistenceService.properties().ttl());
        IssuedAccessToken newAccessToken = jwtTokenService.issueAccessToken(
                rotated.user(),
                rotated.session().sessionId());

        LoginResponse response = new LoginResponse(
                newAccessToken.tokenValue(),
                "Bearer",
                newAccessToken.expiresAt(),
                toResponse(rotated.user()));
        return new AuthLoginOutcome(
                response,
                rotated.session().rawRefreshToken(),
                rotated.session().expiresAt(),
                rotated.session().createdAt());
    }

    public UserResponse currentUser(String bearerToken) {
        AuthSession session = findActiveSession(bearerToken);
        return toResponse(session.getUser());
    }

    public UserResponse currentUserFromPrincipal(User user) {
        if (user == null || user.getId() == null) {
            throw new UnauthorizedException(SESSION_REQUIRED);
        }
        return toResponse(user);
    }

    public User authenticateBearerToken(String bearerToken) {
        return findActiveSession(bearerToken).getUser();
    }

    @Transactional
    public void logout(String bearerToken) {
        AuthSession session = findActiveSession(bearerToken);
        sessionRepository.delete(session);
        sessionRepository.flush();
    }

    /**
     * Déconnexion immédiate en mode JWT (SC-189) :
     * révoque la session courante et sa famille de Refresh Tokens, que le client fournisse
     * un Access Token JWT valide ou (si l'Access Token est expiré) un cookie Refresh Token valide.
     */
    @Transactional
    public void logoutJwtSession(ValidatedAccessToken validatedAccessToken, String rawRefreshToken) {
        if (!jwtProperties.enabled()) {
            throw new UnauthorizedException(INVALID_SESSION);
        }
        if (validatedAccessToken != null) {
            refreshTokenPersistenceService.revokeSession(validatedAccessToken.sessionId());
            SECURITY_LOGGER.info("SECURITY_EVENT event=SESSION_LOGOUT mode=ACCESS_TOKEN sessionId={}",
                    validatedAccessToken.sessionId());
            return;
        }
        if (rawRefreshToken != null && !rawRefreshToken.isBlank()) {
            boolean revoked = refreshTokenPersistenceService.revokeSessionByRefreshToken(rawRefreshToken);
            if (revoked) {
                SECURITY_LOGGER.info("SECURITY_EVENT event=SESSION_LOGOUT mode=REFRESH_COOKIE");
                return;
            }
            throw new UnauthorizedException(INVALID_SESSION);
        }
        throw new UnauthorizedException(SESSION_REQUIRED);
    }

    public boolean isJwtModeEnabled() {
        return jwtProperties.enabled();
    }

    private AuthSession findActiveSession(String bearerToken) {
        if (bearerToken == null || bearerToken.isBlank()) {
            throw new UnauthorizedException(SESSION_REQUIRED);
        }
        AuthSession session = sessionRepository
                .findByTokenHashAndSessionTypeAndRevokedAtIsNullAndExpiresAtAfter(
                        hashToken(bearerToken.trim()), AuthSessionType.OPAQUE, Instant.now())
                .orElseThrow(() -> new UnauthorizedException(INVALID_SESSION));
        if (!session.getUser().isActive()) {
            throw new ForbiddenException(DISABLED_ACCOUNT);
        }
        return session;
    }

    private void checkInstitutionalDomain(String email) {
        if (institutionalDomains.isEmpty()) {
            return;
        }
        int at = email.lastIndexOf('@');
        String domain = at >= 0 ? email.substring(at + 1).toLowerCase(Locale.ROOT) : "";
        if (!institutionalDomains.contains(domain)) {
            loginAttemptService.recordFailure(email, LoginAttemptService.FailureReason.DISALLOWED_DOMAIN);
            throw new UnauthorizedException(
                    "Seules les adresses e-mail institutionnelles sont autorisées.");
        }
    }

    private String generateToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String hashToken(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Algorithme SHA-256 indisponible.", exception);
        }
    }

    private static Set<String> parseDomains(String rawDomains) {
        if (rawDomains == null || rawDomains.isBlank()) {
            return Set.of();
        }
        Set<String> domains = new LinkedHashSet<>();
        Arrays.stream(rawDomains.split(","))
                .map(String::trim)
                .map(domain -> domain.replaceFirst("^@", ""))
                .filter(domain -> !domain.isEmpty())
                .map(domain -> domain.toLowerCase(Locale.ROOT))
                .forEach(domains::add);
        return Set.copyOf(domains);
    }

    private UserResponse toResponse(User user) {
        return new UserResponse(user.getId(), user.getEmail(), user.getFullName(), user.getRole(),
                user.isActive(), user.getCreatedAt());
    }
}
