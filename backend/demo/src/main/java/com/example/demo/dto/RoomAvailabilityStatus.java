package com.example.demo.dto;

/**
 * État de disponibilité d'une salle sur une fenêtre de 168 h (SC-25 / SC-88).
 */
public enum RoomAvailabilityStatus {
    /** Salle active sans réservation CONFIRMED qui chevauche la fenêtre [startAt, endAt). */
    AVAILABLE,
    /** Salle active mais au moins une réservation CONFIRMED chevauche la fenêtre [startAt, endAt). */
    OCCUPIED,
    /** Salle désactivée (isActive = false), donc non réservable. */
    UNAVAILABLE
}
