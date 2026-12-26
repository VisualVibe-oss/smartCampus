package com.example.demo.repository;

import com.example.demo.entity.RefreshTokenFamily;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RefreshTokenFamilyRepository extends JpaRepository<RefreshTokenFamily, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT f FROM RefreshTokenFamily f WHERE f.id = :familyId")
    Optional<RefreshTokenFamily> findByIdForUpdate(@Param("familyId") UUID familyId);

    Optional<RefreshTokenFamily> findBySessionId(UUID sessionId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT f FROM RefreshTokenFamily f WHERE f.sessionId = :sessionId")
    Optional<RefreshTokenFamily> findBySessionIdForUpdate(@Param("sessionId") UUID sessionId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT f
            FROM RefreshTokenFamily f
            WHERE f.user.id = :userId
              AND f.revokedAt IS NULL
            ORDER BY f.id ASC
            """)
    List<RefreshTokenFamily> findActiveByUserIdForUpdateOrdered(@Param("userId") UUID userId);

    List<RefreshTokenFamily> findByUser_Id(UUID userId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE RefreshTokenFamily f
            SET f.revokedAt = :revokedAt,
                f.version = f.version + 1
            WHERE f.id = :familyId
              AND f.revokedAt IS NULL
            """)
    int revokeFamily(@Param("familyId") UUID familyId, @Param("revokedAt") Instant revokedAt);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE RefreshTokenFamily f
            SET f.revokedAt = :revokedAt,
                f.version = f.version + 1
            WHERE f.user.id = :userId
              AND f.revokedAt IS NULL
            """)
    int revokeAllActiveForUser(@Param("userId") UUID userId, @Param("revokedAt") Instant revokedAt);

    long deleteByUser_Id(UUID userId);
}
