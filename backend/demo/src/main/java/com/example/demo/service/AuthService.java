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
import com.example.demo.repository.UserRepository.UserLoginCandidate;
import com.example.demo.security.jwt.IssuedAccessToken;
import com.example.demo.security.jwt.JwtTokenService;
import com.example.demo.security.jwt.ValidatedAccessToken;
import com.example.demo.security.refresh.IssuedRefreshTokenSession;
import com.example.demo.security.refresh.RefreshTokenPersistenceService;
import com.example.demo.security.refresh.RefreshTokenPersistenceService.RotatedRefreshToken;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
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

    public record LogoutOutcome(boolean clearRefreshCookie) {
    }

    /**
     * Signal interne (mappé en HTTP 401 par {@code GlobalExceptionHandler}) indiquant que le
     * cookie Refresh Token présent appartient à une session différente de celle du JWT expiré :
     * le contrôleur ne doit donc pas effacer le cookie de cette autre session indépendante.
     */
    public static class SessionMismatchLogoutException extends UnauthorizedException {
        public SessionMismatchLogoutException(String message) {
            super(message);
        }
    }

    private final UserRepository userRepository;
    private final AuthSessionRepository sessionRepository;
    private final PasswordEncoder passwordEncoder;
    private final LoginAttemptService loginAttemptService;
    private final RefreshTokenPersistenceService refreshTokenPersistenceService;
    private final JwtProperties jwtProperties;
    private final JwtTokenService jwtTokenService;
    private final TransactionTemplate writeTransactionTemplate;
    private final EntityManager entityManager;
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
            PlatformTransactionManager transactionManager,
            EntityManager entityManager,
            @Value("${smartcampus.auth.session-ttl:PT8H}") Duration sessionTtl,
            @Value("${smartcampus.auth.institutional-domains:}") String institutionalDomains) {
        this.userRepository = userRepository;
        this.sessionRepository = sessionRepository;
        this.passwordEncoder = passwordEncoder;
        this.loginAttemptService = loginAttemptService;
        this.refreshTokenPersistenceService = refreshTokenPersistenceService;
        this.jwtProperties = Objects.requireNonNull(jwtProperties, "jwtProperties is required");
        this.jwtTokenService = jwtTokenServiceProvider.getIfAvailable();
        this.writeTransactionTemplate = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager is required"));
        this.entityManager = Objects.requireNonNull(entityManager, "entityManager is required");
        this.sessionTtl = sessionTtl;
        this.institutionalDomains = parseDomains(institutionalDomains);
        if (this.jwtProperties.enabled() && this.jwtTokenService == null) {
            throw new IllegalStateException(
                    "JWT mode is enabled (smartcampus.security.jwt.enabled=true) but JwtTokenService is missing.");
        }
    }

    public LoginResponse login(LoginRequest request) {
        return loginWithSession(request).response();
    }

    /**
     * Authentification en deux phases garantissant la cohérence transactionnelle avec les mutations
     * concurrentes du compte ({@code UserService.update} / {@code revokeAllForUser}) sans jamais
     * détenir de verrou SQL ni de transaction d'écriture pendant le calcul BCrypt coûteux :
     * <ol>
     *   <li>Phase 1 (sans verrou, projection scalaire sans cache L1) : vérification BCrypt du mot de passe.</li>
     *   <li>Phase 2 (transaction courte, verrou niveau 1 {@code users} via {@code FOR UPDATE}) :
     *       relecture fraîche de l'état verrouillé ({@code active}, {@code passwordHash}, {@code email}, {@code role})
     *       puis création atomique de la session (JWT RS256 ou opaque historique).</li>
     * </ol>
     */
    public AuthLoginOutcome loginWithSession(LoginRequest request) {
        String normalizedEmail = loginAttemptService.normalizeIdentifier(request.email());
        checkInstitutionalDomain(normalizedEmail);

        // Phase 1 : projection scalaire sans verrou (aucune entité User mise en cache L1 Hibernate) + BCrypt hors verrou.
        UserLoginCandidate candidate = userRepository.findLoginCandidateByEmailIgnoreCase(normalizedEmail).orElse(null);
        if (candidate == null
                || request.password().getBytes(StandardCharsets.UTF_8).length > 72
                || !passwordEncoder.matches(request.password(), candidate.getPasswordHash())) {
            loginAttemptService.recordFailure(normalizedEmail, LoginAttemptService.FailureReason.INVALID_CREDENTIALS);
            throw new UnauthorizedException(INVALID_CREDENTIALS);
        }

        if (!candidate.isActive()) {
            loginAttemptService.recordFailure(normalizedEmail, LoginAttemptService.FailureReason.ACCOUNT_DISABLED);
            throw new ForbiddenException(DISABLED_ACCOUNT);
        }

        UUID candidateId = candidate.getId();
        String verifiedPasswordHash = candidate.getPasswordHash();

        // Phase 2 : transaction d'écriture courte avec verrou pessimiste niveau 1 (users -> ...).
        return writeTransactionTemplate.execute(status -> {
            User user = lockAndLoadFreshUser(candidateId);
            if (user == null
                    || !Objects.equals(verifiedPasswordHash, user.getPasswordHash())
                    || !user.getEmail().trim().equalsIgnoreCase(normalizedEmail)) {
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

            Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
            sessionRepository.deleteByUser_IdAndSessionTypeAndExpiresAtBefore(
                    user.getId(), AuthSessionType.OPAQUE, now);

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
        });
    }

    private User lockAndLoadFreshUser(UUID userId) {
        User locked = userRepository.findByIdForUpdate(userId).orElse(null);
        if (locked != null && entityManager.contains(locked)) {
            // Défense contre le cache L1 Hibernate si une transaction englobante avait déjà chargé l'entité.
            entityManager.refresh(locked, LockModeType.PESSIMISTIC_WRITE);
        }
        return locked;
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

    @Transactional(readOnly = true)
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

    @Transactional(readOnly = true)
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
     * Déconnexion immédiate en mode JWT (SC-189) avec isolation stricte entre sessions :
     * <ul>
     *   <li>JWT valide : révoque immédiatement sa session ({@code sid}) ; si un cookie Refresh Token
     *       appartenant à une <em>autre</em> session est présent, cette autre session et son cookie
     *       sont strictement préservés.</li>
     *   <li>JWT expiré + cookie d'une autre session : rejette en 401 sans toucher à l'autre session
     *       ni effacer son cookie.</li>
     *   <li>JWT expiré (ou absent) + Refresh Token valide de la même session : révoque la session
     *       et efface le cookie.</li>
     *   <li>Refresh Token expiré, révoqué ou inconnu (sans JWT valide) : rejette en 401 et efface
     *       le cookie obsolète.</li>
     *   <li>Refresh Token déjà consommé (sans JWT valide) : détecte le rejeu, révoque toute la
     *       famille de manière persistante ({@code noRollbackFor = RefreshTokenReuseException.class})
     *       et rejette en 401.</li>
     * </ul>
     */
    @Transactional(noRollbackFor = RefreshTokenReuseException.class)
    public LogoutOutcome logoutJwtSession(
            ValidatedAccessToken validatedAccessToken,
            String rawBearerToken,
            String rawRefreshToken) {
        if (!jwtProperties.enabled()) {
            throw new UnauthorizedException(INVALID_SESSION);
        }

        Optional<UUID> cookieSessionId = refreshTokenPersistenceService.findSessionIdByRefreshToken(rawRefreshToken);

        if (validatedAccessToken != null) {
            UUID jwtSessionId = validatedAccessToken.sessionId();
            refreshTokenPersistenceService.revokeSession(jwtSessionId);
            if (cookieSessionId.isPresent() && !cookieSessionId.get().equals(jwtSessionId)) {
                SECURITY_LOGGER.warn(
                        "SECURITY_EVENT event=SESSION_LOGOUT_COOKIE_MISMATCH mode=ACCESS_TOKEN sessionId={}",
                        jwtSessionId);
                return new LogoutOutcome(false);
            }
            SECURITY_LOGGER.info("SECURITY_EVENT event=SESSION_LOGOUT mode=ACCESS_TOKEN sessionId={}",
                    jwtSessionId);
            return new LogoutOutcome(true);
        }

        Optional<UUID> expiredOrRevokedJwtSessionId =
                jwtTokenService.extractSessionIdFromSignatureVerifiedJwt(rawBearerToken);
        if (expiredOrRevokedJwtSessionId.isPresent()
                && cookieSessionId.isPresent()
                && !cookieSessionId.get().equals(expiredOrRevokedJwtSessionId.get())) {
            SECURITY_LOGGER.warn(
                    "SECURITY_EVENT event=SESSION_LOGOUT_COOKIE_MISMATCH mode=EXPIRED_ACCESS_TOKEN sessionId={}",
                    expiredOrRevokedJwtSessionId.get());
            throw new SessionMismatchLogoutException(INVALID_SESSION);
        }

        if (rawRefreshToken != null && !rawRefreshToken.isBlank()) {
            UUID revokedSessionId = refreshTokenPersistenceService.revokeSessionByRefreshToken(rawRefreshToken);
            SECURITY_LOGGER.info("SECURITY_EVENT event=SESSION_LOGOUT mode=REFRESH_COOKIE sessionId={}",
                    revokedSessionId);
            return new LogoutOutcome(true);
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
