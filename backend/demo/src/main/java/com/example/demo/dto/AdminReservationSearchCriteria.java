package com.example.demo.dto;

import com.example.demo.entity.ReservationStatus;
import com.example.demo.exception.InvalidRequestException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.UUID;

/**
 * Critères validés et normalisés de filtrage pour {@code GET /api/admin/reservations} (SC-42 / SC-126).
 *
 * <p>Décisions contractuelles :
 * <ul>
 *   <li>Tous les filtres sont optionnels et combinés en logique AND directement en base.</li>
 *   <li>{@code from} et {@code to} doivent être des dates ISO 8601 avec fuseau horaire (ex. {@code 2027-01-01T00:00:00Z})
 *       définissant une fenêtre semi-ouverte {@code [from, to)} utilisée pour la recherche par chevauchement.</li>
 *   <li>Lorsque {@code from} et {@code to} sont tous deux fournis, {@code from} doit être strictement
 *       antérieur à {@code to} ({@code from < to}, sinon HTTP 400).</li>
 * </ul>
 */
public record AdminReservationSearchCriteria(
        UUID roomId,
        UUID userId,
        ReservationStatus status,
        ReservationDisplayStatus displayStatus,
        Instant from,
        Instant to) {

    public static AdminReservationSearchCriteria empty() {
        return new AdminReservationSearchCriteria(null, null, null, null, null, null);
    }

    public static AdminReservationSearchCriteria of(
            UUID roomId,
            UUID userId,
            ReservationStatus status,
            ReservationDisplayStatus displayStatus,
            String rawFrom,
            String rawTo) {
        Instant from = parseOptionalInstant(rawFrom, "from");
        Instant to = parseOptionalInstant(rawTo, "to");
        if (from != null && to != null && !from.isBefore(to)) {
            throw new InvalidRequestException(
                    "L'intervalle de dates est invalide : le paramètre « from » doit être strictement antérieur à « to ».");
        }
        return new AdminReservationSearchCriteria(roomId, userId, status, displayStatus, from, to);
    }

    private static Instant parseOptionalInstant(String raw, String paramName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(raw.trim()).toInstant();
        } catch (DateTimeParseException exception) {
            throw new InvalidRequestException(
                    "Le paramètre « " + paramName
                            + " » doit être une date ISO 8601 avec fuseau horaire (ex. 2027-01-01T00:00:00Z).");
        }
    }
}
