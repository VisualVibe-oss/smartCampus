package com.example.demo.service;

import com.example.demo.dto.AdminReservationResponse;
import com.example.demo.dto.AdminReservationSearchCriteria;
import com.example.demo.dto.ReservationCreateRequest;
import com.example.demo.dto.ReservationDisplayStatus;
import com.example.demo.dto.ReservationResponse;
import com.example.demo.dto.ReservationRevokeRequest;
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
import com.example.demo.repository.ReservationSpecifications;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class ReservationService {

    /** RG-01 : une réservation dure exactement 168 heures (7 jours). */
    public static final Duration RESERVATION_DURATION = Duration.ofHours(168);
    private static final Sort ADMIN_RESERVATION_SORT = Sort.by(
            Sort.Order.desc("startAt"),
            Sort.Order.desc("createdAt"),
            Sort.Order.asc("id"));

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

    public List<AdminReservationResponse> findAllForAdmin(
            AdminReservationSearchCriteria criteria, User currentUser) {
        User principal = requirePrincipal(currentUser);
        if (principal.getRole() != Role.ADMIN) {
            throw new ForbiddenException(
                    "Accès refusé : seul un administrateur peut consulter toutes les réservations.");
        }
        Instant now = Instant.now(clock);
        AdminReservationSearchCriteria effective = criteria == null
                ? AdminReservationSearchCriteria.empty()
                : criteria;
        return reservationRepository
                .findAll(ReservationSpecifications.adminMatching(effective, now), ADMIN_RESERVATION_SORT)
                .stream()
                .map(reservation -> toAdminResponse(reservation, now))
                .toList();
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
        Instant startAt = request.startAt();
        if (startAt.isBefore(Instant.now(clock))) {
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

        // Réévalue l'horloge après acquisition du verrou pessimiste pour éviter toute validation sur un instant périmé.
        Instant now = Instant.now(clock);
        if (startAt.isBefore(now)) {
            throw new InvalidRequestException("La date de début ne peut pas être dans le passé.");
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
    public ReservationResponse cancel(UUID id, User currentUser) {
        User principal = requirePrincipal(currentUser);
        Reservation reservation = reservationRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Réservation introuvable : " + id));
        if (!reservation.getUser().getId().equals(principal.getId())) {
            throw new ForbiddenException("Accès refusé : seul le titulaire peut annuler sa réservation.");
        }
        if (reservation.getStatus() == ReservationStatus.CANCELLED) {
            throw new ConflictException("Cette réservation est déjà annulée.");
        }
        if (reservation.getStatus() == ReservationStatus.REVOKED) {
            throw new ConflictException("Cette réservation a déjà été révoquée et ne peut plus être annulée.");
        }
        // Mesure l'horloge après acquisition du verrou pessimiste : une réservation échue pendant l'attente reste non annulable.
        Instant now = Instant.now(clock);
        if (!now.isBefore(reservation.getEndAt())) {
            throw new ConflictException("Une réservation terminée ne peut plus être annulée.");
        }

        reservation.setStatus(ReservationStatus.CANCELLED);
        reservation.setCancelledAt(now);
        return toResponse(reservationRepository.saveAndFlush(reservation), now);
    }

    @Transactional
    public ReservationResponse revoke(UUID id, ReservationRevokeRequest request, User currentUser) {
        User principal = requirePrincipal(currentUser);
        if (principal.getRole() != Role.ADMIN) {
            throw new ForbiddenException("Accès refusé : seul un administrateur peut révoquer une réservation.");
        }
        User admin = userRepository.findById(principal.getId())
                .orElseThrow(() -> new UnauthorizedException("Administrateur authentifié introuvable."));
        if (!admin.isActive()) {
            throw new ForbiddenException("Ce compte administrateur est désactivé.");
        }

        Reservation reservation = reservationRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Réservation introuvable : " + id));
        if (reservation.getStatus() == ReservationStatus.REVOKED) {
            throw new ConflictException("Cette réservation est déjà révoquée.");
        }
        if (reservation.getStatus() == ReservationStatus.CANCELLED) {
            throw new ConflictException("Une réservation annulée ne peut plus être révoquée.");
        }
        // Mesure l'horloge après acquisition du verrou pessimiste : une réservation échue pendant l'attente reste non révocable.
        Instant now = Instant.now(clock);
        if (!now.isBefore(reservation.getEndAt())) {
            throw new ConflictException("Une réservation terminée ne peut plus être révoquée.");
        }

        String normalizedReason = (request == null || request.reason() == null || request.reason().isBlank())
                ? null
                : request.reason().trim();
        reservation.setStatus(ReservationStatus.REVOKED);
        reservation.setRevokedBy(admin);
        reservation.setRevokedAt(now);
        reservation.setRevocationReason(normalizedReason);
        return toResponse(reservationRepository.saveAndFlush(reservation), now);
    }

    private User requirePrincipal(User currentUser) {
        if (currentUser == null || currentUser.getId() == null) {
            throw new UnauthorizedException("Authentification requise : fournissez un jeton Bearer valide.");
        }
        return currentUser;
    }

    private AdminReservationResponse toAdminResponse(Reservation reservation, Instant now) {
        UUID revokedById = reservation.getRevokedBy() == null ? null : reservation.getRevokedBy().getId();
        Room room = reservation.getRoom();
        User holder = reservation.getUser();
        ReservationDisplayStatus displayStatus =
                ReservationDisplayStatus.from(reservation.getStatus(), reservation.getEndAt(), now);
        return new AdminReservationResponse(
                reservation.getId(),
                room.getId(),
                room.getCode(),
                room.getName(),
                room.getBuilding(),
                holder.getId(),
                holder.getFullName(),
                holder.getEmail(),
                reservation.getStartAt(),
                reservation.getEndAt(),
                reservation.getStatus(),
                displayStatus,
                reservation.getCreatedAt(),
                reservation.getCancelledAt(),
                reservation.getRevokedAt(),
                revokedById,
                reservation.getRevocationReason());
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
