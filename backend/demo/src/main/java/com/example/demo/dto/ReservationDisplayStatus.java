package com.example.demo.dto;

import com.example.demo.entity.ReservationStatus;
import java.time.Instant;

/**
 * Statut métier dérivé pour l'API et l'affichage historique (SC-35 / SC-37).
 * {@code COMPLETED} n'est jamais persisté en base : il est calculé à la lecture lorsqu'une
 * réservation {@code CONFIRMED} a atteint ou dépassé sa date de fin ({@code endAt <= now}).
 */
public enum ReservationDisplayStatus {
    CONFIRMED,
    COMPLETED,
    CANCELLED,
    REVOKED;

    public static ReservationDisplayStatus from(ReservationStatus persistedStatus, Instant endAt, Instant now) {
        return switch (persistedStatus) {
            case CONFIRMED -> !now.isBefore(endAt) ? COMPLETED : CONFIRMED;
            case CANCELLED -> CANCELLED;
            case REVOKED -> REVOKED;
        };
    }
}
