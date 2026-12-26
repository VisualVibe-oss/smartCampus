package com.example.demo.repository;

import com.example.demo.entity.AuthSession;
import com.example.demo.entity.AuthSessionType;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

public interface AuthSessionRepository extends JpaRepository<AuthSession, Long> {

    Optional<AuthSession> findByTokenHashAndExpiresAtAfter(String tokenHash, Instant now);

    Optional<AuthSession> findByTokenHashAndSessionTypeAndRevokedAtIsNullAndExpiresAtAfter(
            String tokenHash, AuthSessionType sessionType, Instant now);

    Optional<AuthSession> findByTokenHash(String tokenHash);

    Optional<AuthSession> findBySessionId(UUID sessionId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM AuthSession s WHERE s.sessionId = :sessionId")
    Optional<AuthSession> findBySessionIdForUpdate(@Param("sessionId") UUID sessionId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT s
            FROM AuthSession s
            WHERE s.user.id = :userId
              AND s.revokedAt IS NULL
            ORDER BY s.id ASC
            """)
    List<AuthSession> findActiveByUserIdForUpdateOrdered(@Param("userId") UUID userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
    @Query("""
            SELECT s
            FROM AuthSession s
            WHERE s.sessionType = :sessionType
              AND s.expiresAt <= :cutoff
            ORDER BY s.id ASC
            """)
    List<AuthSession> findExpiredByTypeForCleanupSkipLocked(
            @Param("sessionType") AuthSessionType sessionType,
            @Param("cutoff") Instant cutoff,
            Pageable pageable);

    boolean existsBySessionIdAndUser_IdAndRevokedAtIsNullAndExpiresAtAfter(
            UUID sessionId, UUID userId, Instant now);

    boolean existsBySessionIdAndUser_IdAndSessionTypeAndRevokedAtIsNullAndExpiresAtAfter(
            UUID sessionId, UUID userId, AuthSessionType sessionType, Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE AuthSession s
            SET s.revokedAt = :revokedAt
            WHERE s.sessionId = :sessionId
              AND s.revokedAt IS NULL
            """)
    int revokeBySessionId(@Param("sessionId") UUID sessionId, @Param("revokedAt") Instant revokedAt);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE AuthSession s
            SET s.revokedAt = :revokedAt
            WHERE s.user.id = :userId
              AND s.revokedAt IS NULL
            """)
    int revokeAllActiveForUser(@Param("userId") UUID userId, @Param("revokedAt") Instant revokedAt);

    long deleteByUser_Id(UUID userId);

    long deleteByExpiresAtBefore(Instant cutoff);

    long deleteBySessionTypeAndExpiresAtBefore(AuthSessionType sessionType, Instant cutoff);

    long deleteByUser_IdAndSessionTypeAndExpiresAtBefore(
            UUID userId, AuthSessionType sessionType, Instant cutoff);
}
