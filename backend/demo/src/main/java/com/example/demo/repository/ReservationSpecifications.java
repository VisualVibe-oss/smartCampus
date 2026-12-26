package com.example.demo.repository;

import com.example.demo.dto.AdminReservationSearchCriteria;
import com.example.demo.entity.Reservation;
import com.example.demo.entity.ReservationStatus;
import jakarta.persistence.criteria.Predicate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.data.jpa.domain.Specification;

/**
 * Spécifications JPA Criteria pour la consultation administrative des réservations (SC-42 / SC-126).
 *
 * <p>Tous les filtres sont évalués directement en base en logique AND :
 * <ul>
 *   <li>{@code displayStatus} utilise exactement la même règle temporelle que
 *       {@link com.example.demo.dto.ReservationDisplayStatus#from(ReservationStatus, Instant, Instant)}
 *       avec une unique référence {@code now} par requête ({@code CONFIRMED} avec {@code endAt <= now}
 *       correspond à {@code COMPLETED} sans jamais persister {@code COMPLETED}).</li>
 *   <li>{@code from} et {@code to} filtrent par chevauchement avec l'intervalle semi-ouvert
 *       {@code [from, to)} : {@code endAt > from} et {@code startAt < to}.</li>
 * </ul>
 */
public final class ReservationSpecifications {

    private ReservationSpecifications() {
    }

    public static Specification<Reservation> adminMatching(
            AdminReservationSearchCriteria criteria, Instant now) {
        AdminReservationSearchCriteria effective = criteria == null
                ? AdminReservationSearchCriteria.empty()
                : criteria;
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();

            if (effective.roomId() != null) {
                predicates.add(cb.equal(root.get("room").get("id"), effective.roomId()));
            }
            if (effective.userId() != null) {
                predicates.add(cb.equal(root.get("user").get("id"), effective.userId()));
            }
            if (effective.status() != null) {
                predicates.add(cb.equal(root.get("status"), effective.status()));
            }
            if (effective.displayStatus() != null) {
                predicates.add(switch (effective.displayStatus()) {
                    case CONFIRMED -> cb.and(
                            cb.equal(root.get("status"), ReservationStatus.CONFIRMED),
                            cb.greaterThan(root.get("endAt"), now));
                    case COMPLETED -> cb.and(
                            cb.equal(root.get("status"), ReservationStatus.CONFIRMED),
                            cb.lessThanOrEqualTo(root.get("endAt"), now));
                    case CANCELLED -> cb.equal(root.get("status"), ReservationStatus.CANCELLED);
                    case REVOKED -> cb.equal(root.get("status"), ReservationStatus.REVOKED);
                });
            }
            if (effective.from() != null) {
                predicates.add(cb.greaterThan(root.get("endAt"), effective.from()));
            }
            if (effective.to() != null) {
                predicates.add(cb.lessThan(root.get("startAt"), effective.to()));
            }

            return cb.and(predicates.toArray(Predicate[]::new));
        };
    }
}
