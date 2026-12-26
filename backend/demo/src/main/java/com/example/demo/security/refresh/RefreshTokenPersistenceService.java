package com.example.demo.security.refresh;

import com.example.demo.config.RefreshTokenProperties;
import com.example.demo.entity.AuthSession;
import com.example.demo.entity.RefreshToken;
import com.example.demo.entity.RefreshTokenFamily;
import com.example.demo.entity.User;
import com.example.demo.exception.UnauthorizedException;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.RefreshTokenFamilyRepository;
import com.example.demo.repository.RefreshTokenRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persistance transactionnelle des sessions JWT ({@code sid}), des familles de Refresh Tokens
 * et des générations successives (SC-187), préparant la rotation atomique (SC-188) et la
 * révocation immédiate (SC-189) sans exposer encore d'endpoint HTTP.
 */
@Service
@EnableConfigurationProperties(RefreshTokenProperties.class)
public class RefreshTokenPersistenceService {

    static final String INVALID_REFRESH_TOKEN =
            "Jeton de rafraîchissement invalide, expiré ou révoqué. Veuillez vous reconnecter.";

    private final AuthSessionRepository authSessionRepository;
    private final RefreshTokenFamilyRepository familyRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final RefreshTokenGenerator refreshTokenGenerator;
    private final RefreshTokenProperties properties;
    private final Clock clock;

    public RefreshTokenPersistenceService(
            AuthSessionRepository authSessionRepository,
            RefreshTokenFamilyRepository familyRepository,
            RefreshTokenRepository refreshTokenRepository,
            RefreshTokenGenerator refreshTokenGenerator,
            RefreshTokenProperties properties,
            Clock clock) {
        this.authSessionRepository = authSessionRepository;
        this.familyRepository = familyRepository;
        this.refreshTokenRepository = refreshTokenRepository;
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

        Instant now = Instant.now(clock);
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

    /**
     * Mécanisme transactionnel préparé pour la rotation atomique (mission 12 / SC-188).
     * Conserve l'ancien token consommé ({@code consumed_at}, {@code replaced_by}) pour permettre
     * la détection de réutilisation ; en cas de rejeu, révoque toute la famille et la session
     * sans rollback de la révocation.
     */
    @Transactional(noRollbackFor = UnauthorizedException.class)
    public IssuedRefreshTokenSession rotate(String rawRefreshToken) {
        return rotate(rawRefreshToken, properties.ttl());
    }

    @Transactional(noRollbackFor = UnauthorizedException.class)
    public IssuedRefreshTokenSession rotate(String rawRefreshToken, Duration refreshTokenTtl) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw new UnauthorizedException(INVALID_REFRESH_TOKEN);
        }
        if (refreshTokenTtl == null || refreshTokenTtl.isZero() || refreshTokenTtl.isNegative()) {
            throw new IllegalArgumentException("refreshTokenTtl must be positive");
        }

        String tokenHash = refreshTokenGenerator.hash(rawRefreshToken.trim());
        RefreshToken currentToken = refreshTokenRepository.findByTokenHashForUpdate(tokenHash)
                .orElseThrow(() -> new UnauthorizedException(INVALID_REFRESH_TOKEN));

        RefreshTokenFamily family = familyRepository.findByIdForUpdate(currentToken.getFamily().getId())
                .orElseThrow(() -> new UnauthorizedException(INVALID_REFRESH_TOKEN));

        Instant now = Instant.now(clock);

        // Détection de réutilisation : un jeton déjà consommé entraîne la révocation immédiate de toute la famille.
        if (currentToken.isConsumed()) {
            revokeFamilyAndSessionInternal(family.getId(), currentToken.getSessionId(), now);
            throw new UnauthorizedException(INVALID_REFRESH_TOKEN);
        }

        if (currentToken.isRevoked()
                || family.isRevoked()
                || currentToken.isExpiredAt(now)
                || family.isExpiredAt(now)) {
            throw new UnauthorizedException(INVALID_REFRESH_TOKEN);
        }

        User user = currentToken.getUser();
        if (!user.isActive()) {
            revokeFamilyAndSessionInternal(family.getId(), currentToken.getSessionId(), now);
            throw new UnauthorizedException(INVALID_REFRESH_TOKEN);
        }

        Instant familyExpiresAt = family.getExpiresAt();
        Instant replacementExpiresAt = clampExpiry(now.plus(refreshTokenTtl), familyExpiresAt);
        if (!replacementExpiresAt.isAfter(now)) {
            throw new UnauthorizedException(INVALID_REFRESH_TOKEN);
        }

        GeneratedRefreshToken generated = refreshTokenGenerator.generate();
        RefreshToken replacement = RefreshToken.issue(
                user,
                currentToken.getSessionId(),
                family,
                currentToken.getGeneration() + 1,
                generated.tokenHash(),
                now,
                replacementExpiresAt,
                familyExpiresAt);
        refreshTokenRepository.saveAndFlush(replacement);

        currentToken.consume(now, replacement.getId());
        refreshTokenRepository.saveAndFlush(currentToken);

        return new IssuedRefreshTokenSession(
                currentToken.getSessionId(),
                family.getId(),
                replacement.getId(),
                replacement.getGeneration(),
                generated.rawToken(),
                now,
                replacementExpiresAt,
                familyExpiresAt);
    }

    @Transactional
    public void revokeSession(UUID sessionId) {
        Objects.requireNonNull(sessionId, "sessionId is required");
        Instant now = Instant.now(clock);
        familyRepository.findBySessionIdForUpdate(sessionId).ifPresent(family -> {
            refreshTokenRepository.revokeActiveFamily(family.getId(), now);
            familyRepository.revokeFamily(family.getId(), now);
        });
        authSessionRepository.revokeBySessionId(sessionId, now);
    }

    @Transactional
    public void revokeAllForUser(UUID userId) {
        Objects.requireNonNull(userId, "userId is required");
        Instant now = Instant.now(clock);
        refreshTokenRepository.revokeAllActiveForUser(userId, now);
        familyRepository.revokeAllActiveForUser(userId, now);
        authSessionRepository.revokeAllActiveForUser(userId, now);
    }

    @Transactional(readOnly = true)
    public boolean isSessionActive(UUID sessionId, UUID userId) {
        Objects.requireNonNull(sessionId, "sessionId is required");
        Objects.requireNonNull(userId, "userId is required");
        return authSessionRepository.existsBySessionIdAndUser_IdAndRevokedAtIsNullAndExpiresAtAfter(
                sessionId, userId, Instant.now(clock));
    }

    private void revokeFamilyAndSessionInternal(UUID familyId, UUID sessionId, Instant now) {
        refreshTokenRepository.revokeActiveFamily(familyId, now);
        familyRepository.revokeFamily(familyId, now);
        authSessionRepository.revokeBySessionId(sessionId, now);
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
