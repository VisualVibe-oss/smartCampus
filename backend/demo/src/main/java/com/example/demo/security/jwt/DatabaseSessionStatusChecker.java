package com.example.demo.security.jwt;

import com.example.demo.entity.AuthSessionType;
import com.example.demo.repository.AuthSessionRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Vérification obligatoire en base de l'état actif d'une session JWT ({@code sid}) :
 * la session doit exister, être de type {@link AuthSessionType#JWT}, appartenir à
 * l'utilisateur attendu, ne pas être révoquée et ne pas être expirée (SC-188 / SC-189).
 */
@Component
public class DatabaseSessionStatusChecker implements SessionStatusChecker {

    private final AuthSessionRepository authSessionRepository;
    private final Clock clock;

    public DatabaseSessionStatusChecker(AuthSessionRepository authSessionRepository, Clock clock) {
        this.authSessionRepository = Objects.requireNonNull(authSessionRepository, "authSessionRepository is required");
        this.clock = Objects.requireNonNull(clock, "clock is required");
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isSessionActive(UUID sessionId, UUID userId) {
        if (sessionId == null || userId == null) {
            return false;
        }
        return authSessionRepository.existsBySessionIdAndUser_IdAndSessionTypeAndRevokedAtIsNullAndExpiresAtAfter(
                sessionId,
                userId,
                AuthSessionType.JWT,
                Instant.now(clock));
    }
}
