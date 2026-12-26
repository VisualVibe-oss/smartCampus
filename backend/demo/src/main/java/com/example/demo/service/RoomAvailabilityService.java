package com.example.demo.service;

import com.example.demo.dto.RoomAvailabilityResponse;
import com.example.demo.dto.RoomAvailabilityStatus;
import com.example.demo.entity.ReservationStatus;
import com.example.demo.entity.Room;
import com.example.demo.exception.InvalidRequestException;
import com.example.demo.exception.ResourceNotFoundException;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Service de vérification d'intervalle et de disponibilité d'une salle sur 168 h (SC-25 / SC-88).
 *
 * <p>Opération strictement en lecture seule : ne crée aucune réservation, ne pose aucun verrou
 * d'écriture et réutilise la même durée ({@link ReservationService#RESERVATION_DURATION}),
 * la même horloge ({@link Clock}) et la même requête de chevauchement semi-ouvert
 * {@code [startAt, endAt)} que la création de réservation.
 */
@Service
@Transactional(readOnly = true)
public class RoomAvailabilityService {

    private final RoomRepository roomRepository;
    private final ReservationRepository reservationRepository;
    private final Clock clock;

    public RoomAvailabilityService(RoomRepository roomRepository,
            ReservationRepository reservationRepository, Clock clock) {
        this.roomRepository = roomRepository;
        this.reservationRepository = reservationRepository;
        this.clock = clock;
    }

    public RoomAvailabilityResponse checkAvailability(UUID roomId, String rawStartAt) {
        Instant startAt = parseStartAt(rawStartAt);
        Instant now = Instant.now(clock);
        if (startAt.isBefore(now)) {
            throw new InvalidRequestException("La date de début ne peut pas être dans le passé.");
        }
        Instant endAt = computeEndAt(startAt);

        Room room = roomRepository.findById(roomId)
                .orElseThrow(() -> new ResourceNotFoundException("Salle introuvable : " + roomId));

        if (!room.isActive()) {
            return new RoomAvailabilityResponse(
                    room.getId(), startAt, endAt, false, RoomAvailabilityStatus.UNAVAILABLE);
        }

        boolean occupied = reservationRepository.existsOverlap(
                room.getId(), ReservationStatus.CONFIRMED, startAt, endAt, null);
        if (occupied) {
            return new RoomAvailabilityResponse(
                    room.getId(), startAt, endAt, false, RoomAvailabilityStatus.OCCUPIED);
        }
        return new RoomAvailabilityResponse(
                room.getId(), startAt, endAt, true, RoomAvailabilityStatus.AVAILABLE);
    }

    private Instant parseStartAt(String rawStartAt) {
        if (rawStartAt == null || rawStartAt.isBlank()) {
            throw new InvalidRequestException(
                    "Le paramètre startAt est obligatoire et doit être une date ISO 8601 avec fuseau horaire.");
        }
        try {
            return OffsetDateTime.parse(rawStartAt.trim()).toInstant();
        } catch (DateTimeParseException exception) {
            throw new InvalidRequestException(
                    "Le paramètre startAt doit être une date ISO 8601 avec fuseau horaire (ex. 2027-01-10T08:00:00Z).");
        }
    }

    private Instant computeEndAt(Instant startAt) {
        try {
            return startAt.plus(ReservationService.RESERVATION_DURATION);
        } catch (DateTimeException | ArithmeticException exception) {
            throw new InvalidRequestException("La date de début fournie est hors limites.");
        }
    }
}
