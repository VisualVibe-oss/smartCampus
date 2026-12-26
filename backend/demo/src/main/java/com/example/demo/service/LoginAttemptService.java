package com.example.demo.service;

import com.example.demo.config.LoginAttemptProperties;
import jakarta.persistence.PersistenceException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;

/**
 * Gestion des échecs consécutifs de connexion (SC-4, SC-8, SC-9).
 *
 * <p>Journalise un événement de sécurité dès le seuil configuré (3 échecs consécutifs par défaut)
 * sans jamais enregistrer de mot de passe, de jeton ni d'adresse e-mail complète.
 */
@Service
@EnableConfigurationProperties(LoginAttemptProperties.class)
public class LoginAttemptService {

    public static final String SECURITY_AUDIT_LOGGER_NAME = "com.example.demo.security.SecurityAudit";

    private static final Logger SECURITY_LOGGER = LoggerFactory.getLogger(SECURITY_AUDIT_LOGGER_NAME);
    private static final int MAX_CONCURRENCY_RETRIES = 16;

    public enum FailureReason {
        INVALID_CREDENTIALS,
        ACCOUNT_DISABLED,
        DISALLOWED_DOMAIN
    }

    private final LoginAttemptStore store;
    private final LoginAttemptProperties properties;
    private final Clock clock;

    public LoginAttemptService(LoginAttemptStore store, LoginAttemptProperties properties, Clock clock) {
        this.store = store;
        this.properties = properties;
        this.clock = clock;
    }

    public String normalizeIdentifier(String rawIdentifier) {
        if (rawIdentifier == null) {
            return "";
        }
        return rawIdentifier.trim().toLowerCase(Locale.ROOT);
    }

    public int recordFailure(String rawIdentifier, FailureReason reason) {
        String normalized = normalizeIdentifier(rawIdentifier);
        if (normalized.isEmpty()) {
            return 0;
        }
        String identifierHash = hashIdentifier(normalized);
        Instant now = Instant.now(clock);

        int consecutiveFailures = incrementWithRetry(identifierHash, now);
        if (consecutiveFailures >= properties.securityLogThreshold()) {
            SECURITY_LOGGER.warn(
                    "SECURITY_EVENT event=CONSECUTIVE_LOGIN_FAILURES consecutiveFailures={} threshold={} "
                            + "identifierRef=sha256:{} reason={} occurredAt={}",
                    consecutiveFailures,
                    properties.securityLogThreshold(),
                    identifierHash.substring(0, 12),
                    reason.name(),
                    now);
        }
        return consecutiveFailures;
    }

    public void recordSuccess(String rawIdentifier) {
        String normalized = normalizeIdentifier(rawIdentifier);
        if (normalized.isEmpty()) {
            return;
        }
        store.reset(hashIdentifier(normalized));
    }

    public int getConsecutiveFailures(String rawIdentifier) {
        String normalized = normalizeIdentifier(rawIdentifier);
        if (normalized.isEmpty()) {
            return 0;
        }
        return store.getActiveConsecutiveFailures(hashIdentifier(normalized), Instant.now(clock));
    }

    String hashIdentifier(String normalizedIdentifier) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(normalizedIdentifier.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Algorithme SHA-256 indisponible.", exception);
        }
    }

    private int incrementWithRetry(String identifierHash, Instant now) {
        RuntimeException lastFailure = null;
        for (int attempt = 1; attempt <= MAX_CONCURRENCY_RETRIES; attempt++) {
            try {
                return store.incrementFailure(
                        identifierHash,
                        now,
                        properties.retention(),
                        properties.maxEntries());
            } catch (DataIntegrityViolationException
                    | PessimisticLockingFailureException
                    | ObjectOptimisticLockingFailureException
                    | PersistenceException exception) {
                lastFailure = exception;
            }
        }
        throw new IllegalStateException(
                "Impossible d'enregistrer l'échec de connexion après plusieurs tentatives concurrentes.",
                lastFailure);
    }
}
