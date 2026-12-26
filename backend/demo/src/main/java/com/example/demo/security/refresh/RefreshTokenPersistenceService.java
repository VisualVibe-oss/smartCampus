package com.example.demo.security.refresh;

import com.example.demo.config.RefreshTokenProperties;
import com.example.demo.entity.AuthSession;
import com.example.demo.entity.AuthSessionType;
import com.example.demo.entity.RefreshToken;
import com.example.demo.entity.RefreshTokenFamily;
import com.example.demo.entity.User;
import com.example.demo.exception.RefreshTokenReuseException;
import com.example.demo.exception.UnauthorizedException;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.RefreshTokenFamilyRepository;
import com.example.demo.repository.RefreshTokenRepository;
import com.example.demo.repository.UserRepository;
import com.example.demo.service.LoginAttemptService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persistance transactionnelle des sessions JWT ({@code sid}), des familles de Refresh Tokens
 * et des générations successives (SC-187, SC-188, SC-189).
 *
 * <h3>Ordre canonique d'acquisition des verrous (anti-deadlock PostgreSQL)</h3>
 * Toutes les opérations concurrentes acquièrent systématiquement les verrous pessimistes
 * ({@code SELECT ... FOR UPDATE}) dans l'ordre descendant strict :
 * <ol>
 *   <li>{@code users} (par {@code id ASC}, uniquement lors des mutations utilisateur dans {@code UserService}) ;</li>
 *   <li>{@code auth_sessions} (par {@code session_id} ou par {@code user_id ORDER BY id ASC}) ;</li>
 *   <li>{@code refresh_token_families} (par {@code id} ou par {@code user_id ORDER BY id ASC}) ;</li>
 *   <li>{@code refresh_tokens} (par {@code id} ou par {@code family_id}).</li>
 * </ol>
 * Les vérifications d'état (session, famille, token, utilisateur) sont toujours effectuées
 * <strong>après</strong> l'acquisition des verrous.
 */
@Service
@EnableConfigurationProperties(RefreshTokenProperties.class)
public class RefreshTokenPersistenceService {

    static final String INVALID_REFRESH_TOKEN =
            "Jeton de rafraîchissement invalide, expiré ou révoqué. Veuillez vous reconnecter.";

    private static final Logger SECURITY_LOGGER = LoggerFactory.getLogger(
            LoginAttemptService.SECURITY_AUDIT_LOGGER_NAME);

    public record RotatedRefreshToken(IssuedRefreshTokenSession session, User user) {
        public RotatedRefreshToken {
            Objects.requireNonNull(session, "session is required");
            Objects.requireNonNull(user, "user is required");
        }
    }

    private final AuthSessionRepository authSessionRepository;
    private final RefreshTokenFamilyRepository familyRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final UserRepository userRepository;
    private final RefreshTokenGenerator refreshTokenGenerator;
    private final RefreshTokenProperties properties;
    private final Clock clock;

    public RefreshTokenPersistenceService(
            AuthSessionRepository authSessionRepository,
            RefreshTokenFamilyRepository familyRepository,
            RefreshTokenRepository refreshTokenRepository,
            UserRepository userRepository,
            RefreshTokenGenerator refreshTokenGenerator,
            RefreshTokenProperties properties,
            Clock clock) {
        this.authSessionRepository = authSessionRepository;
        this.familyRepository = familyRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.userRepository = userRepository;
        this.refreshTokenGenerator = refreshTokenGenerator;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional
    public IssuedRefreshTokenSession issueSessionAndFamily(User user) {
        return issueSessionAndFamily(user, properties.ttl(), properties.familyMaxTtl());
    }

    @Transactional
    public IssuedRefreshTokenSession issueSessionAndFamily(
            User user,
            Duration refreshTokenTtl,
            Duration familyMaxTtl) {
        Objects.requireNonNull(user, "user is required");
        Objects.requireNonNull(user.getId(), "user must be persisted");
        validateDurations(refreshTokenTtl, familyMaxTtl);

        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Instant familyExpiresAt = now.plus(familyMaxTtl);
        Instant tokenExpiresAt = clampExpiry(now.plus(refreshTokenTtl), familyExpiresAt);

        UUID sessionId = UUID.randomUUID();
        AuthSession session = AuthSession.jwtSession(user, sessionId, now, familyExpiresAt);
        authSessionRepository.saveAndFlush(session);

        RefreshTokenFamily family = RefreshTokenFamily.open(user, sessionId, now, familyExpiresAt);
        familyRepository.saveAndFlush(family);

        GeneratedRefreshToken generated = refreshTokenGenerator.generate();
        RefreshToken initialToken = RefreshToken.issue(
                user,
                sessionId,
                family,
                1,
                generated.tokenHash(),
                now,
                tokenExpiresAt,
                familyExpiresAt);
        refreshTokenRepository.saveAndFlush(initialToken);

        return new IssuedRefreshTokenSession(
                sessionId,
                family.getId(),
                initialToken.getId(),
                initialToken.getGeneration(),
                generated.rawToken(),
                now,
                tokenExpiresAt,
                familyExpiresAt);
    }

    @Transactional(noRollbackFor = RefreshTokenReuseException.class)
    public IssuedRefreshTokenSession rotate(String rawRefreshToken) {
        return rotateWithUser(rawRefreshToken, properties.ttl()).session();
    }

    @Transactional(noRollbackFor = RefreshTokenReuseException.class)
    public IssuedRefreshTokenSession rotate(String rawRefreshToken, Duration refreshTokenTtl) {
        return rotateWithUser(rawRefreshToken, refreshTokenTtl).session();
    }

    /**
     * Rotation atomique à usage unique respectant l'ordre canonique des verrous
     * ({@code auth_sessions -> refresh_token_families -> refresh_tokens}).
     *
     * <p>Toute présentation d'un token déjà consommé ou révoqué déclenche la révocation
     * persistante de toute la famille et de la session associée (sans affecter les autres
     * sessions indépendantes du compte), journalise un événement de sécurité sans secret
     * et lève {@link RefreshTokenReuseException} (marquée {@code noRollbackFor}).
     */
    @Transactional(noRollbackFor = RefreshTokenReuseException.class)
    public RotatedRefreshToken rotateWithUser(String rawRefreshToken, Duration refreshTokenTtl) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw new UnauthorizedException(INVALID_REFRESH_TOKEN);
        }
        if (refreshTokenTtl == null || refreshTokenTtl.isZero() || refreshTokenTtl.isNegative()) {
            throw new IllegalArgumentException("refreshTokenTtl must be positive");
        }

        String tokenHash = refreshTokenGenerator.hash(rawRefreshToken.trim());

        // Projection scalaire (aucune entité chargée en cache L1 Hibernate) pour acquérir les verrous dans l'ordre canonique.
        RefreshTokenRepository.RefreshTokenCoordinates coordinates =
                refreshTokenRepository.findCoordinatesByTokenHash(tokenHash)
                        .orElseThrow(() -> new UnauthorizedException(INVALID_REFRESH_TOKEN));
        UUID sessionId = coordinates.getSessionId();
        UUID familyId = coordinates.getFamilyId();
        UUID tokenId = coordinates.getId();

        // Verrou niveau 2 : auth_sessions
        AuthSession session = authSessionRepository.findBySessionIdForUpdate(sessionId)
                .orElseThrow(() -> new UnauthorizedException(INVALID_REFRESH_TOKEN));
        // Verrou niveau 3 : refresh_token_families
        RefreshTokenFamily family = familyRepository.findByIdForUpdate(familyId)
                .orElseThrow(() -> new UnauthorizedException(INVALID_REFRESH_TOKEN));
        // Verrou niveau 4 : refresh_tokens
        RefreshToken currentToken = refreshTokenRepository.findByIdForUpdate(tokenId)
                .orElseThrow(() -> new UnauthorizedException(INVALID_REFRESH_TOKEN));

        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);

        // Rejeu / réutilisation d'un token déjà consommé ou révoqué -> révocation persistante de toute la famille.
        if (currentToken.isConsumed() || currentToken.isRevoked()) {
            String reason = currentToken.isConsumed() ? "CONSUMED_TOKEN_REUSE" : "REVOKED_TOKEN_REUSE";
            revokeLockedSessionAndFamily(session, family, now);
            SECURITY_LOGGER.warn(
                    "SECURITY_EVENT event=REFRESH_TOKEN_REUSE_DETECTED reason={} sessionId={} familyId={} "
                            + "tokenId={} generation={} occurredAt={}",
                    reason,
                    session.getSessionId(),
                    family.getId(),
                    currentToken.getId(),
                    currentToken.getGeneration(),
                    now);
            throw new RefreshTokenReuseException(INVALID_REFRESH_TOKEN);
        }

        if (session.getSessionType() != AuthSessionType.JWT
                || !session.isActiveAt(now)
                || family.isRevoked()
                || family.isExpiredAt(now)
                || currentToken.isExpiredAt(now)) {
            throw new UnauthorizedException(INVALID_REFRESH_TOKEN);
        }

        User user = userRepository.findById(currentToken.getUser().getId())
                .orElseThrow(() -> new UnauthorizedException(INVALID_REFRESH_TOKEN));
        if (!user.isActive()) {
            revokeLockedSessionAndFamily(session, family, now);
            throw new RefreshTokenReuseException(INVALID_REFRESH_TOKEN);
        }

        Instant familyExpiresAt = family.getExpiresAt();
        Instant replacementExpiresAt = clampExpiry(now.plus(refreshTokenTtl), familyExpiresAt);
        if (!replacementExpiresAt.isAfter(now)) {
            throw new UnauthorizedException(INVALID_REFRESH_TOKEN);
        }

        GeneratedRefreshToken generated = refreshTokenGenerator.generate();
        RefreshToken replacement = RefreshToken.issue(
                user,
                session.getSessionId(),
                family,
                currentToken.getGeneration() + 1,
                generated.tokenHash(),
                now,
                replacementExpiresAt,
                familyExpiresAt);
        refreshTokenRepository.saveAndFlush(replacement);

        currentToken.consume(now, replacement.getId());
        refreshTokenRepository.saveAndFlush(currentToken);

        IssuedRefreshTokenSession issued = new IssuedRefreshTokenSession(
                session.getSessionId(),
                family.getId(),
                replacement.getId(),
                replacement.getGeneration(),
                generated.rawToken(),
                now,
                replacementExpiresAt,
                familyExpiresAt);
        return new RotatedRefreshToken(issued, user);
    }

    /**
     * Révoque immédiatement une session ({@code sid}), sa famille et toutes ses générations actives
     * en respectant l'ordre canonique des verrous ({@code auth_sessions -> refresh_token_families -> refresh_tokens}).
     */
    @Transactional
    public void revokeSession(UUID sessionId) {
        Objects.requireNonNull(sessionId, "sessionId is required");

        Optional<AuthSession> lockedSession = authSessionRepository.findBySessionIdForUpdate(sessionId);
        if (lockedSession.isEmpty()) {
            return;
        }
        AuthSession session = lockedSession.get();
        Optional<RefreshTokenFamily> lockedFamily = familyRepository.findBySessionIdForUpdate(sessionId);
        // Mesure l'horloge APRES acquisition des verrous pessimistes pour garantir revoked_at >= created_at.
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        if (lockedFamily.isPresent()) {
            revokeLockedSessionAndFamily(session, lockedFamily.get(), now);
        } else {
            session.revoke(clampNotBefore(now, session.getCreatedAt()));
            authSessionRepository.saveAndFlush(session);
        }
    }

    @Transactional(readOnly = true)
    public Optional<UUID> findSessionIdByRefreshToken(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            return Optional.empty();
        }
        String tokenHash = refreshTokenGenerator.hash(rawRefreshToken.trim());
        return refreshTokenRepository.findCoordinatesByTokenHash(tokenHash)
                .map(RefreshTokenRepository.RefreshTokenCoordinates::getSessionId);
    }

    /**
     * Révoque la session identifiée par un Refresh Token brut actif (ex. déconnexion alors que
     * l'Access Token JWT est déjà expiré) dans l'ordre canonique des verrous
     * ({@code auth_sessions -> refresh_token_families -> refresh_tokens}).
     *
     * <ul>
     *   <li>Jeton déjà consommé : détecte le rejeu, révoque de façon persistante toute la famille
     *       ({@code noRollbackFor = RefreshTokenReuseException.class}), journalise l'audit et rejette en 401.</li>
     *   <li>Jeton expiré, déjà révoqué ou inconnu : rejette en 401 sans accorder un faux 204.</li>
     *   <li>Jeton actif et valide : révoque la session et sa famille et retourne le {@code sessionId}.</li>
     * </ul>
     */
    @Transactional(noRollbackFor = RefreshTokenReuseException.class)
    public UUID revokeSessionByRefreshToken(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw new UnauthorizedException(INVALID_REFRESH_TOKEN);
        }
        String tokenHash = refreshTokenGenerator.hash(rawRefreshToken.trim());
        RefreshTokenRepository.RefreshTokenCoordinates coordinates =
                refreshTokenRepository.findCoordinatesByTokenHash(tokenHash)
                        .orElseThrow(() -> new UnauthorizedException(INVALID_REFRESH_TOKEN));

        // Ordre canonique des verrous : auth_sessions -> refresh_token_families -> refresh_tokens.
        AuthSession session = authSessionRepository.findBySessionIdForUpdate(coordinates.getSessionId())
                .orElseThrow(() -> new UnauthorizedException(INVALID_REFRESH_TOKEN));
        RefreshTokenFamily family = familyRepository.findByIdForUpdate(coordinates.getFamilyId())
                .orElseThrow(() -> new UnauthorizedException(INVALID_REFRESH_TOKEN));
        RefreshToken currentToken = refreshTokenRepository.findByIdForUpdate(coordinates.getId())
                .orElseThrow(() -> new UnauthorizedException(INVALID_REFRESH_TOKEN));

        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);

        if (currentToken.isConsumed()) {
            revokeLockedSessionAndFamily(session, family, now);
            SECURITY_LOGGER.warn(
                    "SECURITY_EVENT event=REFRESH_TOKEN_REUSE_DETECTED reason=CONSUMED_TOKEN_LOGOUT_REUSE "
                            + "sessionId={} familyId={} tokenId={} generation={} occurredAt={}",
                    session.getSessionId(),
                    family.getId(),
                    currentToken.getId(),
                    currentToken.getGeneration(),
                    now);
            throw new RefreshTokenReuseException(INVALID_REFRESH_TOKEN);
        }

        if (currentToken.isRevoked()
                || session.getSessionType() != AuthSessionType.JWT
                || !session.isActiveAt(now)
                || family.isRevoked()
                || family.isExpiredAt(now)
                || currentToken.isExpiredAt(now)) {
            throw new UnauthorizedException(INVALID_REFRESH_TOKEN);
        }

        revokeLockedSessionAndFamily(session, family, now);
        return session.getSessionId();
    }

    /**
     * Révoque toutes les sessions actives (JWT et opaques), familles et Refresh Tokens d'un utilisateur
     * dans l'ordre canonique des verrous ({@code users -> auth_sessions -> refresh_token_families -> refresh_tokens}).
     * Acquiert systématiquement le verrou niveau 1 ({@code users}) afin de sérialiser strictement toute
     * révocation globale avec les créations de sessions concurrentes dans {@code AuthService.loginWithSession}.
     */
    @Transactional
    public void revokeAllForUser(UUID userId) {
        Objects.requireNonNull(userId, "userId is required");

        // Verrou niveau 1 : users (réentrant dans PostgreSQL si déjà détenu par UserService.update/delete).
        userRepository.findByIdForUpdate(userId);
        // Verrou niveau 2 : auth_sessions actives triées par id ASC
        List<AuthSession> activeSessions = authSessionRepository.findActiveByUserIdForUpdateOrdered(userId);
        // Verrou niveau 3 : refresh_token_families actives triées par id ASC
        List<RefreshTokenFamily> activeFamilies = familyRepository.findActiveByUserIdForUpdateOrdered(userId);

        // Mesure l'horloge APRES acquisition des verrous niveaux 1, 2 et 3 pour garantir revoked_at >= created_at.
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);

        for (AuthSession session : activeSessions) {
            session.revoke(clampNotBefore(now, session.getCreatedAt()));
        }
        if (!activeSessions.isEmpty()) {
            authSessionRepository.saveAllAndFlush(activeSessions);
        }

        for (RefreshTokenFamily family : activeFamilies) {
            family.revoke(clampNotBefore(now, family.getCreatedAt()));
        }
        if (!activeFamilies.isEmpty()) {
            familyRepository.saveAllAndFlush(activeFamilies);
        }

        // Verrou niveau 4 : refresh_tokens actifs de l'utilisateur
        refreshTokenRepository.revokeAllActiveForUser(userId, now);
    }

    @Transactional(readOnly = true)
    public boolean isSessionActive(UUID sessionId, UUID userId) {
        Objects.requireNonNull(sessionId, "sessionId is required");
        Objects.requireNonNull(userId, "userId is required");
        return authSessionRepository.existsBySessionIdAndUser_IdAndSessionTypeAndRevokedAtIsNullAndExpiresAtAfter(
                sessionId, userId, AuthSessionType.JWT, Instant.now(clock));
    }

    public RefreshTokenProperties properties() {
        return properties;
    }

    private void revokeLockedSessionAndFamily(AuthSession session, RefreshTokenFamily family, Instant now) {
        Instant sessionRevokedAt = clampNotBefore(now, session.getCreatedAt());
        session.revoke(sessionRevokedAt);
        authSessionRepository.saveAndFlush(session);

        Instant familyRevokedAt = clampNotBefore(now, family.getCreatedAt());
        family.revoke(familyRevokedAt);
        familyRepository.saveAndFlush(family);

        refreshTokenRepository.revokeActiveFamily(family.getId(), familyRevokedAt);
    }

    private static Instant clampNotBefore(Instant candidate, Instant lowerBound) {
        if (lowerBound != null && candidate.isBefore(lowerBound)) {
            return lowerBound;
        }
        return candidate;
    }

    private static Instant clampExpiry(Instant candidate, Instant familyExpiresAt) {
        return candidate.isAfter(familyExpiresAt) ? familyExpiresAt : candidate;
    }

    private static void validateDurations(Duration refreshTokenTtl, Duration familyMaxTtl) {
        if (refreshTokenTtl == null || refreshTokenTtl.isZero() || refreshTokenTtl.isNegative()) {
            throw new IllegalArgumentException("refreshTokenTtl must be positive");
        }
        if (familyMaxTtl == null || familyMaxTtl.isZero() || familyMaxTtl.isNegative()) {
            throw new IllegalArgumentException("familyMaxTtl must be positive");
        }
        if (refreshTokenTtl.compareTo(familyMaxTtl) > 0) {
            throw new IllegalArgumentException("refreshTokenTtl must not exceed familyMaxTtl");
        }
    }
}
