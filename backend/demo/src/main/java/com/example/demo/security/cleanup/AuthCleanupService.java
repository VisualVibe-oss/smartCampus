package com.example.demo.security.cleanup;

import com.example.demo.config.AuthCleanupProperties;
import com.example.demo.entity.AuthSession;
import com.example.demo.entity.AuthSessionType;
import com.example.demo.entity.RefreshTokenFamily;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.LoginAttemptRepository;
import com.example.demo.repository.RefreshTokenFamilyRepository;
import com.example.demo.repository.RefreshTokenRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Nettoyage automatique, idempotent et multi-instances des données d'authentification
 * définitivement expirées (SC-190).
 *
 * <p><strong>Garantie de détection de réutilisation :</strong> les Refresh Tokens consommés ou
 * révoqués d'une famille dont la durée maximale absolue ({@code family_expires_at} / {@code auth_sessions.expires_at})
 * augmentée de la période de grâce n'est pas encore dépassée ne sont <strong>jamais</strong> supprimés.
 *
 * <p><strong>Sûreté concurrentielle :</strong> respecte l'ordre canonique des verrous
 * ({@code auth_sessions} avec {@code SKIP LOCKED} -> {@code refresh_token_families} -> {@code refresh_tokens})
 * et annule d'abord {@code replaced_by} avant suppression afin de préserver l'intégrité référentielle.
 */
@Service
@EnableConfigurationProperties(AuthCleanupProperties.class)
public class AuthCleanupService {

    private static final Logger LOGGER = LoggerFactory.getLogger(AuthCleanupService.class);

    public record CleanupSummary(
            int expiredLoginAttemptsDeleted,
            int expiredOpaqueSessionsDeleted,
            int expiredJwtSessionsDeleted,
            int expiredFamiliesDeleted,
            long expiredRefreshTokensDeleted) {
    }

    private final LoginAttemptRepository loginAttemptRepository;
    private final AuthSessionRepository authSessionRepository;
    private final RefreshTokenFamilyRepository familyRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final AuthCleanupProperties properties;
    private final Clock clock;

    public AuthCleanupService(
            LoginAttemptRepository loginAttemptRepository,
            AuthSessionRepository authSessionRepository,
            RefreshTokenFamilyRepository familyRepository,
            RefreshTokenRepository refreshTokenRepository,
            AuthCleanupProperties properties,
            Clock clock) {
        this.loginAttemptRepository = loginAttemptRepository;
        this.authSessionRepository = authSessionRepository;
        this.familyRepository = familyRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(
            fixedDelayString = "${smartcampus.security.cleanup.interval:PT1H}",
            initialDelayString = "${smartcampus.security.cleanup.initial-delay:PT5M}")
    @Transactional
    public void scheduledCleanup() {
        CleanupSummary summary = cleanupExpiredData();
        if (summary.expiredLoginAttemptsDeleted() > 0
                || summary.expiredOpaqueSessionsDeleted() > 0
                || summary.expiredJwtSessionsDeleted() > 0) {
            LOGGER.info(
                    "Auth cleanup completed: loginAttempts={}, opaqueSessions={}, jwtSessions={}, families={}, refreshTokens={}",
                    summary.expiredLoginAttemptsDeleted(),
                    summary.expiredOpaqueSessionsDeleted(),
                    summary.expiredJwtSessionsDeleted(),
                    summary.expiredFamiliesDeleted(),
                    summary.expiredRefreshTokensDeleted());
        }
    }

    @Transactional
    public CleanupSummary cleanupExpiredData() {
        Instant now = Instant.now(clock);
        Instant sessionCutoff = now.minus(properties.expiredGracePeriod());
        int batchSize = properties.batchSize();

        int attemptsDeleted = loginAttemptRepository.deleteExpiredAt(now);
        int opaqueDeleted = cleanupExpiredOpaqueSessions(sessionCutoff, batchSize);
        JwtCleanupCounts jwtCounts = cleanupDefinitivelyExpiredJwtSessions(sessionCutoff, batchSize);

        return new CleanupSummary(
                attemptsDeleted,
                opaqueDeleted,
                jwtCounts.sessionsDeleted(),
                jwtCounts.familiesDeleted(),
                jwtCounts.tokensDeleted());
    }

    private int cleanupExpiredOpaqueSessions(Instant cutoff, int batchSize) {
        int totalDeleted = 0;
        while (true) {
            List<AuthSession> batch = authSessionRepository.findExpiredByTypeForCleanupSkipLocked(
                    AuthSessionType.OPAQUE, cutoff, PageRequest.of(0, batchSize));
            if (batch.isEmpty()) {
                break;
            }
            List<AuthSession> eligible = batch.stream()
                    .filter(session -> !session.getExpiresAt().isAfter(cutoff))
                    .toList();
            if (eligible.isEmpty()) {
                break;
            }
            authSessionRepository.deleteAllInBatch(eligible);
            authSessionRepository.flush();
            totalDeleted += eligible.size();
            if (batch.size() < batchSize) {
                break;
            }
        }
        return totalDeleted;
    }

    private JwtCleanupCounts cleanupDefinitivelyExpiredJwtSessions(Instant cutoff, int batchSize) {
        int sessionsDeleted = 0;
        int familiesDeleted = 0;
        long tokensDeleted = 0;

        while (true) {
            // Verrou niveau 2 avec SKIP LOCKED : sûr en multi-instances et sans deadlock avec rotate/revoke.
            List<AuthSession> batch = authSessionRepository.findExpiredByTypeForCleanupSkipLocked(
                    AuthSessionType.JWT, cutoff, PageRequest.of(0, batchSize));
            if (batch.isEmpty()) {
                break;
            }
            int deletedInBatch = 0;
            for (AuthSession session : batch) {
                if (session.getExpiresAt().isAfter(cutoff)) {
                    continue;
                }
                // Verrou niveau 3 : refresh_token_families
                Optional<RefreshTokenFamily> familyOpt =
                        familyRepository.findBySessionIdForUpdate(session.getSessionId());
                if (familyOpt.isPresent()) {
                    RefreshTokenFamily family = familyOpt.get();
                    // Ne jamais supprimer une famille encore valide (marqueurs de détection de rejeu préservés).
                    if (family.getExpiresAt().isAfter(cutoff)) {
                        continue;
                    }
                    // Niveau 4 : rupture propre de l'auto-FK replaced_by avant suppression.
                    refreshTokenRepository.clearReplacedByForFamily(family.getId());
                    tokensDeleted += refreshTokenRepository.deleteByFamily_Id(family.getId());
                    familyRepository.delete(family);
                    familyRepository.flush();
                    familiesDeleted++;
                }
                authSessionRepository.delete(session);
                authSessionRepository.flush();
                sessionsDeleted++;
                deletedInBatch++;
            }
            if (batch.size() < batchSize || deletedInBatch == 0) {
                break;
            }
        }

        return new JwtCleanupCounts(sessionsDeleted, familiesDeleted, tokensDeleted);
    }

    private record JwtCleanupCounts(int sessionsDeleted, int familiesDeleted, long tokensDeleted) {
    }
}
