package com.example.demo.repository;

import com.example.demo.entity.User;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface UserRepository extends JpaRepository<User, UUID> {
    boolean existsByEmailIgnoreCase(String email);

    boolean existsByEmailIgnoreCaseAndIdNot(String email, UUID id);

    /**
     * Projection scalaire utilisée en phase 1 de connexion (avant BCrypt) afin de ne charger
     * aucune entité {@link User} dans le cache L1 Hibernate avant le verrou pessimiste phase 2.
     */
    interface UserLoginCandidate {
        UUID getId();

        String getEmail();

        String getPasswordHash();

        boolean isActive();
    }

    Optional<User> findByEmailIgnoreCase(String email);

    @Query("""
            SELECT u.id AS id,
                   u.email AS email,
                   u.passwordHash AS passwordHash,
                   u.active AS active
            FROM User u
            WHERE LOWER(u.email) = LOWER(:email)
            """)
    Optional<UserLoginCandidate> findLoginCandidateByEmailIgnoreCase(@Param("email") String email);

    /**
     * Verrou niveau 1 de l'ordre canonique ({@code users -> auth_sessions -> refresh_token_families -> refresh_tokens})
     * utilisé lors des mutations de sécurité utilisateur (désactivation, changement de mot de passe, changement de rôle).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.id = :id")
    Optional<User> findByIdForUpdate(@Param("id") UUID id);
}
