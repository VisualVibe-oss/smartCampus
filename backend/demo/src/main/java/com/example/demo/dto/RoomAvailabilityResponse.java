package com.example.demo.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * Résultat en lecture seule de la consultation de disponibilité d'une salle (SC-25 / SC-88).
 * N'expose aucun détail personnel sur d'éventuelles réservations concurrentes.
 */
public record RoomAvailabilityResponse(
        UUID roomId,
        Instant startAt,
        Instant endAt,
        boolean available,
        RoomAvailabilityStatus status) {
}
