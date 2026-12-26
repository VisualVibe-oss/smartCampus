package com.example.demo.repository;

import com.example.demo.entity.Reservation;
import com.example.demo.entity.ReservationStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ReservationRepository
        extends JpaRepository<Reservation, UUID>, JpaSpecificationExecutor<Reservation> {

    @Override
    @EntityGraph(attributePaths = {"room", "user", "revokedBy"})
    List<Reservation> findAll(Specification<Reservation> spec, Sort sort);
    boolean existsByRoom_Id(UUID roomId);

    boolean existsByUser_Id(UUID userId);

    boolean existsByRevokedBy_Id(UUID revokedById);

    @Query("""
            select r from Reservation r
            join fetch r.room
            order by r.startAt desc, r.createdAt desc, r.id asc
            """)
    List<Reservation> findAllWithRoomOrdered();

    @Query("""
            select r from Reservation r
            join fetch r.room
            where r.user.id = :userId
            order by r.startAt desc, r.createdAt desc, r.id asc
            """)
    List<Reservation> findAllByUserIdWithRoomOrdered(@Param("userId") UUID userId);

    @Query("""
            select r from Reservation r
            join fetch r.room
            where r.id = :id
            """)
    Optional<Reservation> findByIdWithRoom(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Reservation r where r.id = :id")
    Optional<Reservation> findByIdForUpdate(@Param("id") UUID id);

    @Query("""
            select (count(r) > 0) from Reservation r
            where r.room.id = :roomId
              and r.status = :status
              and r.startAt < :end
              and r.endAt > :start
              and (:excludeId is null or r.id <> :excludeId)
            """)
    boolean existsOverlap(@Param("roomId") UUID roomId,
                          @Param("status") ReservationStatus status,
                          @Param("start") Instant start,
                          @Param("end") Instant end,
                          @Param("excludeId") UUID excludeId);
}
