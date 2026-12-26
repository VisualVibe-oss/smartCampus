package com.example.demo.repository;

import com.example.demo.entity.LoginAttempt;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface LoginAttemptRepository extends JpaRepository<LoginAttempt, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT la FROM LoginAttempt la WHERE la.identifierHash = :identifierHash")
    Optional<LoginAttempt> findByIdentifierHashForUpdate(@Param("identifierHash") String identifierHash);

    Optional<LoginAttempt> findByIdentifierHash(String identifierHash);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM LoginAttempt la WHERE la.expiresAt <= :cutoff")
    int deleteExpiredAt(@Param("cutoff") Instant cutoff);

    @Query("SELECT la.identifierHash FROM LoginAttempt la ORDER BY la.updatedAt ASC, la.identifierHash ASC")
    List<String> findOldestIdentifierHashes(Pageable pageable);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM LoginAttempt la WHERE la.identifierHash IN :hashes")
    int deleteByIdentifierHashIn(@Param("hashes") Collection<String> hashes);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM LoginAttempt la WHERE la.identifierHash = :identifierHash")
    int deleteByIdentifierHash(@Param("identifierHash") String identifierHash);
}
