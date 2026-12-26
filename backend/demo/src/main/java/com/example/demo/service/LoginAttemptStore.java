package com.example.demo.service;

import com.example.demo.entity.LoginAttempt;
import com.example.demo.repository.LoginAttemptRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Service Spring dédié à la persistance transactionnelle des tentatives de connexion.
 * L'enregistrement d'un échec s'exécute dans une transaction indépendante ({@code REQUIRES_NEW})
 * afin de survivre au rollback de la transaction d'authentification.
 */
@Service
public class LoginAttemptStore {

    private final LoginAttemptRepository repository;
    private final EntityManager entityManager;

    public LoginAttemptStore(LoginAttemptRepository repository, EntityManager entityManager) {
        this.repository = repository;
        this.entityManager = entityManager;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int incrementFailure(String identifierHash, Instant now, Duration retention, int maxEntries) {
        Instant expiresAt = now.plus(retention);
        Optional<LoginAttempt> existing = repository.findByIdentifierHashForUpdate(identifierHash);
        if (existing.isPresent()) {
            LoginAttempt attempt = existing.get();
            int failures = attempt.recordFailureAt(now, expiresAt);
            repository.saveAndFlush(attempt);
            return failures;
        }

        enforceCapacity(now, maxEntries);
        LoginAttempt created = new LoginAttempt(identifierHash, 1, now, expiresAt);
        // persist() force un INSERT strict (jamais de merge silencieux sur clé primaire assignée).
        entityManager.persist(created);
        entityManager.flush();
        return 1;
    }

    @Transactional
    public void reset(String identifierHash) {
        repository.deleteByIdentifierHash(identifierHash);
    }

    @Transactional(readOnly = true)
    public int getActiveConsecutiveFailures(String identifierHash, Instant now) {
        return repository.findByIdentifierHash(identifierHash)
                .filter(attempt -> !attempt.isExpiredAt(now))
                .map(LoginAttempt::getConsecutiveFailures)
                .orElse(0);
    }

    private void enforceCapacity(Instant now, int maxEntries) {
        long currentCount = repository.count();
        if (currentCount < maxEntries) {
            return;
        }
        repository.deleteExpiredAt(now);
        long remaining = repository.count();
        if (remaining < maxEntries) {
            return;
        }
        int excess = (int) Math.min(Integer.MAX_VALUE, (remaining - maxEntries) + 1);
        List<String> oldest = repository.findOldestIdentifierHashes(PageRequest.of(0, excess));
        if (!oldest.isEmpty()) {
            repository.deleteByIdentifierHashIn(oldest);
        }
    }
}
