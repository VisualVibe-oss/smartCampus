package com.example.demo.dto;

import com.example.demo.entity.ReservationStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * Réponse administrative dédiée à la consultation globale des réservations (SC-42 / SC-126).
 * Limite strictement les informations personnelles du titulaire aux données nécessaires à
 * l'administration ({@code userId}, {@code userFullName}, {@code userEmail}).
 */
public record AdminReservationResponse(
        UUID id,
        UUID roomId,
        String roomCode,
        String roomName,
        String roomBuilding,
        UUID userId,
        String userFullName,
        String userEmail,
        Instant startAt,
        Instant endAt,
        ReservationStatus status,
        ReservationDisplayStatus displayStatus,
        Instant createdAt,
        Instant cancelledAt,
        Instant revokedAt,
        UUID revokedBy,
        String revocationReason) {
}
