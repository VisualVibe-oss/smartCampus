package com.example.demo.repository;

import com.example.demo.entity.RefreshToken;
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

public interface RefreshTokenRepository extends JpaRepository<RefreshToken, UUID> {

    /**
     * Projection scalaire utilisée avant acquisition des verrous pessimistes afin de ne charger
     * aucune entité dans le cache L1 Hibernate (évite tout conflit de version lors du {@code FOR UPDATE}).
     */
    interface RefreshTokenCoordinates {
        UUID getId();

        UUID getSessionId();

        UUID getFamilyId();
    }

    Optional<RefreshToken> findByTokenHash(String tokenHash);

    @Query("""
            SELECT token.id AS id, token.sessionId AS sessionId, token.family.id AS familyId
            FROM RefreshToken token
            WHERE token.tokenHash = :tokenHash
            """)
    Optional<RefreshTokenCoordinates> findCoordinatesByTokenHash(@Param("tokenHash") String tokenHash);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT token
            FROM RefreshToken token
            JOIN FETCH token.user
            JOIN FETCH token.family
            WHERE token.id = :id
            """)
    Optional<RefreshToken> findByIdForUpdate(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT token
            FROM RefreshToken token
            JOIN FETCH token.user
            JOIN FETCH token.family
            WHERE token.tokenHash = :tokenHash
            """)
    Optional<RefreshToken> findByTokenHashForUpdate(@Param("tokenHash") String tokenHash);

    List<RefreshToken> findByFamily_IdOrderByGenerationAsc(UUID familyId);

    List<RefreshToken> findBySessionIdOrderByGenerationAsc(UUID sessionId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE RefreshToken token
            SET token.revokedAt = :revokedAt,
                token.version = token.version + 1
            WHERE token.family.id = :familyId
              AND token.revokedAt IS NULL
            """)
    int revokeActiveFamily(@Param("familyId") UUID familyId, @Param("revokedAt") Instant revokedAt);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE RefreshToken token
            SET token.revokedAt = :revokedAt,
                token.version = token.version + 1
            WHERE token.user.id = :userId
              AND token.revokedAt IS NULL
            """)
    int revokeAllActiveForUser(@Param("userId") UUID userId, @Param("revokedAt") Instant revokedAt);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE RefreshToken token SET token.replacedBy = NULL WHERE token.user.id = :userId")
    int clearReplacedByForUser(@Param("userId") UUID userId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE RefreshToken token SET token.replacedBy = NULL WHERE token.family.id = :familyId")
    int clearReplacedByForFamily(@Param("familyId") UUID familyId);

    long deleteByFamily_Id(UUID familyId);

    long deleteByUser_Id(UUID userId);
}
