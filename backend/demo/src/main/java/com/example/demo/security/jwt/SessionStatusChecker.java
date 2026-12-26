package com.example.demo.security.jwt;

import java.util.UUID;

/**
 * Point d'extension préparé pour la mission 13 (SC-189) : vérification de l'état actif
 * d'une session identifiée par le claim {@code sid} afin de rendre la déconnexion et les
 * révocations immédiatement effectives pour les JWT non encore expirés.
 */
@FunctionalInterface
public interface SessionStatusChecker {

    boolean isSessionActive(UUID sessionId, UUID userId);
}
