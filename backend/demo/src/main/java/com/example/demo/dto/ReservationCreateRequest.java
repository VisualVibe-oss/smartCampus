package com.example.demo.dto;

import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.UUID;

/**
 * Requête de création d'une réservation.
 * Seuls {@code roomId} et {@code startAt} sont acceptés : l'identité du titulaire est
 * exclusivement déduite du principal authentifié et les champs serveur ({@code userId},
 * {@code status}, {@code endAt}, {@code cancelledAt}, {@code revokedBy}, {@code revokedAt})
 * sont rejetés avec HTTP 400 par {@code fail-on-unknown-properties=true}.
 */
public record ReservationCreateRequest(
        @NotNull(message = "roomId est obligatoire.") UUID roomId,
        @NotNull(message = "startAt est obligatoire.") Instant startAt) {
}
