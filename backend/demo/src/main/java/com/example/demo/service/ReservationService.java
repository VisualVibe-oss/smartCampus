package com.example.demo.service;

import com.example.demo.dto.ReservationCreateRequest;
import com.example.demo.dto.ReservationDisplayStatus;
import com.example.demo.dto.ReservationRequest;
import com.example.demo.dto.ReservationResponse;
import com.example.demo.entity.Reservation;
import com.example.demo.entity.ReservationStatus;
import com.example.demo.entity.Role;
import com.example.demo.entity.Room;
import com.example.demo.entity.User;
import com.example.demo.exception.ConflictException;
import com.example.demo.exception.ForbiddenException;
import com.example.demo.exception.InvalidRequestException;
import com.example.demo.exception.ResourceNotFoundException;
import com.example.demo.exception.UnauthorizedException;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class ReservationService {

    /** RG-01 : une réservation dure exactement 168 heures (7 jours). */
    public static final Duration RESERVATION_DURATION = Duration.ofHours(168);

    private final ReservationRepository reservationRepository;
    private final RoomRepository roomRepository;
    private final UserRepository userRepository;
    private final Clock clock;

    public ReservationService(ReservationRepository reservationRepository, RoomRepository roomRepository,
                              UserRepository userRepository, Clock clock) {
        this.reservationRepository = reservationRepository;
        this.roomRepository = roomRepository;
        this.userRepository = userRepository;
        this.clock = clock;
    }

    public List<ReservationResponse> findAll(User currentUser) {
        User principal = requirePrincipal(currentUser);
        Instant now = Instant.now(clock);
        List<Reservation> reservations = principal.getRole() == Role.ADMIN
                ? reservationRepository.findAllWithRoomOrdered()
                : reservationRepository.findAllByUserIdWithRoomOrdered(principal.getId());
        return reservations.stream().map(reservation -> toResponse(reservation, now)).toList();
    }

    public List<ReservationResponse> findMine(User currentUser) {
        User principal = requirePrincipal(currentUser);
        Instant now = Instant.now(clock);
        return reservationRepository.findAllByUserIdWithRoomOrdered(principal.getId()).stream()
                .map(reservation -> toResponse(reservation, now))
                .toList();
    }

    public ReservationResponse findById(UUID id, User currentUser) {
        User principal = requirePrincipal(currentUser);
        Reservation reservation = reservationRepository.findByIdWithRoom(id)
                .orElseThrow(() -> new ResourceNotFoundException("Réservation introuvable : " + id));
        if (principal.getRole() != Role.ADMIN && !reservation.getUser().getId().equals(principal.getId())) {
            throw new ForbiddenException("Accès refusé : vous ne pouvez consulter que vos propres réservations.");
        }
        return toResponse(reservation, Instant.now(clock));
    }

    @Transactional
    public ReservationResponse create(ReservationCreateRequest request, User currentUser) {
        User principal = requirePrincipal(currentUser);
        Instant now = Instant.now(clock);
        Instant startAt = request.startAt();
        if (startAt.isBefore(now)) {
            throw new InvalidRequestException("La date de début ne peut pas être dans le passé.");
        }
        Instant endAt = startAt.plus(RESERVATION_DURATION);

        User holder = userRepository.findById(principal.getId())
                .orElseThrow(() -> new UnauthorizedException("Utilisateur authentifié introuvable."));
        if (!holder.isActive()) {
            throw new InvalidRequestException("Ce compte est désactivé et ne peut pas réserver.");
        }

        Room room = roomRepository.findByIdForUpdate(request.roomId())
                .orElseThrow(() -> new ResourceNotFoundException("Salle introuvable : " + request.roomId()));
        if (!room.isActive()) {
            throw new InvalidRequestException("Cette salle est désactivée et n'accepte plus de réservation.");
        }

        if (reservationRepository.existsOverlap(room.getId(), ReservationStatus.CONFIRMED, startAt, endAt, null)) {
            throw new ConflictException("Cette salle est déjà réservée sur une période qui se chevauche.");
        }

        Reservation reservation = new Reservation();
        reservation.setRoom(room);
        reservation.setUser(holder);
        reservation.setStartAt(startAt);
        reservation.setEndAt(endAt);
        reservation.setStatus(ReservationStatus.CONFIRMED);
        reservation.setCreatedAt(now);
        return toResponse(reservationRepository.saveAndFlush(reservation), now);
    }

    @Transactional
    public ReservationResponse update(UUID id, ReservationRequest request) {
        Reservation reservation = findReservation(id);
        Instant now = Instant.now(clock);
        applyLegacyUpdate(reservation, request, id, now);
        return toResponse(reservationRepository.saveAndFlush(reservation), now);
    }

    @Transactional
    public void delete(UUID id) {
        Reservation reservation = findReservation(id);
        reservationRepository.delete(reservation);
        reservationRepository.flush();
    }

    private Reservation findReservation(UUID id) {
        return reservationRepository.findByIdWithRoom(id)
                .orElseThrow(() -> new ResourceNotFoundException("Réservation introuvable : " + id));
    }

    private User requirePrincipal(User currentUser) {
        if (currentUser == null || currentUser.getId() == null) {
            throw new UnauthorizedException("Authentification requise : fournissez un jeton Bearer valide.");
        }
        return currentUser;
    }

    private void applyLegacyUpdate(Reservation reservation, ReservationRequest request, UUID currentId, Instant now) {
        Instant startAt = request.startAt();
        if (startAt.isBefore(now)) {
            throw new InvalidRequestException("La date de début ne peut pas être dans le passé.");
        }
        Instant endAt = startAt.plus(RESERVATION_DURATION);

        Room room = roomRepository.findById(request.roomId())
                .orElseThrow(() -> new ResourceNotFoundException("Salle introuvable : " + request.roomId()));
        if (!room.isActive()) {
            throw new InvalidRequestException("Cette salle est désactivée et n'accepte plus de réservation.");
        }
        User user = userRepository.findById(request.userId())
                .orElseThrow(() -> new ResourceNotFoundException("Utilisateur introuvable : " + request.userId()));
        if (!user.isActive()) {
            throw new InvalidRequestException("Ce compte est désactivé et ne peut pas réserver.");
        }

        ReservationStatus status = request.status() == null ? ReservationStatus.CONFIRMED : request.status();
        if (status == ReservationStatus.CONFIRMED
                && reservationRepository.existsOverlap(room.getId(), ReservationStatus.CONFIRMED,
                        startAt, endAt, currentId)) {
            throw new ConflictException("Cette salle est déjà réservée sur une période qui se chevauche.");
        }

        reservation.setRoom(room);
        reservation.setUser(user);
        reservation.setStartAt(startAt);
        reservation.setEndAt(endAt);
        reservation.setStatus(status);
        switch (status) {
            case CONFIRMED -> {
                reservation.setCancelledAt(null);
                reservation.setRevokedBy(null);
                reservation.setRevokedAt(null);
                reservation.setRevocationReason(null);
            }
            case CANCELLED -> {
                reservation.setCancelledAt(now);
                reservation.setRevokedBy(null);
                reservation.setRevokedAt(null);
                reservation.setRevocationReason(null);
            }
            case REVOKED -> {
                if (request.revokedBy() == null) {
                    throw new InvalidRequestException("revokedBy est obligatoire pour une révocation.");
                }
                User admin = userRepository.findById(request.revokedBy())
                        .orElseThrow(() -> new ResourceNotFoundException(
                                "Administrateur introuvable : " + request.revokedBy()));
                reservation.setRevokedBy(admin);
                reservation.setRevokedAt(now);
                reservation.setRevocationReason(
                        request.revocationReason() == null ? null : request.revocationReason().trim());
            }
        }
    }

    private ReservationResponse toResponse(Reservation reservation, Instant now) {
        UUID revokedById = reservation.getRevokedBy() == null ? null : reservation.getRevokedBy().getId();
        Room room = reservation.getRoom();
        ReservationDisplayStatus displayStatus =
                ReservationDisplayStatus.from(reservation.getStatus(), reservation.getEndAt(), now);
        return new ReservationResponse(
                reservation.getId(),
                room.getId(),
                room.getCode(),
                room.getName(),
                room.getBuilding(),
                reservation.getUser().getId(),
                reservation.getStartAt(),
                reservation.getEndAt(),
                reservation.getStatus(),
                displayStatus,
                reservation.getCreatedAt(),
                reservation.getCancelledAt(),
                revokedById,
                reservation.getRevokedAt(),
                reservation.getRevocationReason());
    }
}
