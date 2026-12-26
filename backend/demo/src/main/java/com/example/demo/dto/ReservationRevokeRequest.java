package com.example.demo.dto;

import jakarta.validation.constraints.Size;

/**
 * Requête de révocation administrative (SC-43).
 * Seul le motif facultatif est accepté ; {@code revokedBy} et {@code revokedAt} sont
 * exclusivement déterminés côté serveur à partir du principal ADMIN authentifié.
 */
public record ReservationRevokeRequest(
        @Size(max = 1000, message = "Le motif ne doit pas dépasser 1000 caractères.") String reason) {
}
