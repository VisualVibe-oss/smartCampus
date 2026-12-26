package com.example.demo.repository;

import com.example.demo.dto.AdminRoomSearchCriteria;
import com.example.demo.dto.RoomSearchCriteria;
import com.example.demo.entity.Equipment;
import com.example.demo.entity.Room;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Join;
import jakarta.persistence.criteria.JoinType;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.data.jpa.domain.Specification;

/**
 * Spécifications JPA Criteria pour le catalogue filtré des salles (SC-24 / SC-84) et la
 * consultation administrative de toutes les salles actives/inactives (SC-197).
 *
 * <p>Tous les filtres sont évalués directement en base en logique AND. Le filtre {@code equipmentId}
 * utilise une sous-requête {@code EXISTS} corrélée afin que le chargement
 * {@code @EntityGraph(attributePaths = "equipment")} préserve l'intégralité des équipements de
 * chaque salle retenue sans requête N+1 ni doublon.
 */
public final class RoomSpecifications {

    private static final char LIKE_ESCAPE_CHAR = '\\';

    private RoomSpecifications() {
    }

    public static Specification<Room> activeCatalogueMatching(RoomSearchCriteria criteria) {
        RoomSearchCriteria effective = criteria == null ? RoomSearchCriteria.empty() : criteria;
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.isTrue(root.get("active")));

            addNamePredicate(predicates, root, cb, effective.name());
            addBuildingPredicate(predicates, root, cb, effective.building());

            if (effective.minCapacity() != null) {
                predicates.add(cb.greaterThanOrEqualTo(
                        root.get("capacity"),
                        effective.minCapacity()));
            }
            if (effective.equipmentId() != null) {
                Subquery<Integer> subquery = query.subquery(Integer.class);
                Root<Room> subRoom = subquery.from(Room.class);
                Join<Room, Equipment> subEquipment = subRoom.join("equipment", JoinType.INNER);
                subquery.select(cb.literal(1)).where(
                        cb.equal(subRoom.get("id"), root.get("id")),
                        cb.equal(subEquipment.get("id"), effective.equipmentId()));
                predicates.add(cb.exists(subquery));
            }

            return cb.and(predicates.toArray(Predicate[]::new));
        };
    }

    public static Specification<Room> adminRoomsMatching(AdminRoomSearchCriteria criteria) {
        AdminRoomSearchCriteria effective = criteria == null ? AdminRoomSearchCriteria.empty() : criteria;
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();

            if (effective.active() != null) {
                predicates.add(cb.equal(root.get("active"), effective.active()));
            }
            addNamePredicate(predicates, root, cb, effective.name());
            addBuildingPredicate(predicates, root, cb, effective.building());

            return cb.and(predicates.toArray(Predicate[]::new));
        };
    }

    private static void addNamePredicate(
            List<Predicate> predicates, Root<Room> root, CriteriaBuilder cb, String name) {
        if (name != null) {
            predicates.add(cb.like(
                    cb.lower(root.get("name")),
                    containsPattern(name),
                    LIKE_ESCAPE_CHAR));
        }
    }

    private static void addBuildingPredicate(
            List<Predicate> predicates, Root<Room> root, CriteriaBuilder cb, String building) {
        if (building != null) {
            predicates.add(cb.equal(
                    cb.lower(root.get("building")),
                    building.toLowerCase(Locale.ROOT)));
        }
    }

    private static String containsPattern(String value) {
        String escaped = value.toLowerCase(Locale.ROOT)
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped + "%";
    }
}
