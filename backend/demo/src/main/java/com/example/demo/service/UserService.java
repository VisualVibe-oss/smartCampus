package com.example.demo.service;

import com.example.demo.dto.UserCreateRequest;
import com.example.demo.dto.UserResponse;
import com.example.demo.dto.UserUpdateRequest;
import com.example.demo.entity.Role;
import com.example.demo.entity.User;
import com.example.demo.exception.ConflictException;
import com.example.demo.exception.InvalidRequestException;
import com.example.demo.exception.ResourceNotFoundException;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.RefreshTokenFamilyRepository;
import com.example.demo.repository.RefreshTokenRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.UserRepository;
import com.example.demo.security.refresh.RefreshTokenPersistenceService;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class UserService {

    private static final Logger SECURITY_LOGGER = LoggerFactory.getLogger(
            LoginAttemptService.SECURITY_AUDIT_LOGGER_NAME);

    private final UserRepository userRepository;
    private final ReservationRepository reservationRepository;
    private final AuthSessionRepository sessionRepository;
    private final RefreshTokenFamilyRepository refreshTokenFamilyRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final RefreshTokenPersistenceService refreshTokenPersistenceService;
    private final PasswordEncoder passwordEncoder;

    public UserService(
            UserRepository userRepository,
            ReservationRepository reservationRepository,
            AuthSessionRepository sessionRepository,
            RefreshTokenFamilyRepository refreshTokenFamilyRepository,
            RefreshTokenRepository refreshTokenRepository,
            RefreshTokenPersistenceService refreshTokenPersistenceService,
            PasswordEncoder passwordEncoder) {
        this.userRepository = userRepository;
        this.reservationRepository = reservationRepository;
        this.sessionRepository = sessionRepository;
        this.refreshTokenFamilyRepository = refreshTokenFamilyRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.refreshTokenPersistenceService = refreshTokenPersistenceService;
        this.passwordEncoder = passwordEncoder;
    }

    public List<UserResponse> findAll() {
        return userRepository.findAll().stream().map(this::toResponse).toList();
    }

    public UserResponse findById(UUID id) {
        return toResponse(findUser(id));
    }

    @Transactional
    public UserResponse create(UserCreateRequest request) {
        String email = request.email().trim();
        if (userRepository.existsByEmailIgnoreCase(email)) {
            throw new ConflictException("Cette adresse email est déjà utilisée.");
        }
        User user = new User();
        user.setEmail(email);
        user.setPasswordHash(hashPassword(request.password()));
        user.setFullName(request.fullName().trim());
        user.setRole(request.role());
        if (request.active() != null) {
            user.setActive(request.active());
        }
        return toResponse(userRepository.saveAndFlush(user));
    }

    /**
     * Met à jour un utilisateur en acquérant d'abord le verrou niveau 1 ({@code users}).
     * Révoque immédiatement toutes les sessions actives (JWT et opaques), familles et Refresh Tokens
     * de cet utilisateur lors d'une désactivation, d'un changement de mot de passe ou d'un changement de rôle
     * (SC-189 / SC-193), sans affecter les sessions des autres comptes.
     */
    @Transactional
    public UserResponse update(UUID id, UserUpdateRequest request) {
        if (!userRepository.existsById(id)) {
            throw new ResourceNotFoundException("Utilisateur introuvable : " + id);
        }

        boolean passwordChanged = request.password() != null;
        // Calcul BCrypt effectué avant acquisition du verrou pessimiste afin de minimiser la durée de détention du verrou SQL.
        String encodedPassword = passwordChanged ? hashPassword(request.password()) : null;

        // Verrou niveau 1 de l'ordre canonique : users -> auth_sessions -> refresh_token_families -> refresh_tokens.
        User user = userRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Utilisateur introuvable : " + id));

        String email = request.email().trim();
        if (userRepository.existsByEmailIgnoreCaseAndIdNot(email, id)) {
            throw new ConflictException("Cette adresse email est déjà utilisée.");
        }

        Role previousRole = user.getRole();

        user.setEmail(email);
        user.setFullName(request.fullName().trim());
        user.setRole(request.role());
        if (request.active() != null) {
            user.setActive(request.active());
        }
        if (passwordChanged) {
            user.setPasswordHash(encodedPassword);
        }
        User saved = userRepository.saveAndFlush(user);

        List<String> revocationReasons = new ArrayList<>();
        if (!saved.isActive()) {
            revocationReasons.add("ACCOUNT_DISABLED");
        }
        if (passwordChanged) {
            revocationReasons.add("PASSWORD_CHANGED");
        }
        if (previousRole != saved.getRole()) {
            revocationReasons.add("ROLE_CHANGED");
        }

        if (!revocationReasons.isEmpty()) {
            refreshTokenPersistenceService.revokeAllForUser(saved.getId());
            SECURITY_LOGGER.info(
                    "SECURITY_EVENT event=USER_SESSIONS_REVOKED userId={} reasons={}",
                    saved.getId(),
                    String.join(",", revocationReasons));
        }

        return toResponse(saved);
    }

    @Transactional
    public void delete(UUID id) {
        User user = userRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Utilisateur introuvable : " + id));
        if (reservationRepository.existsByUser_Id(id) || reservationRepository.existsByRevokedBy_Id(id)) {
            throw new ConflictException("Cet utilisateur est encore référencé par une réservation.");
        }
        refreshTokenPersistenceService.revokeAllForUser(id);
        refreshTokenRepository.clearReplacedByForUser(id);
        refreshTokenRepository.deleteByUser_Id(id);
        refreshTokenFamilyRepository.deleteByUser_Id(id);
        sessionRepository.deleteByUser_Id(id);
        userRepository.delete(user);
        userRepository.flush();
    }

    private User findUser(UUID id) {
        return userRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Utilisateur introuvable : " + id));
    }

    private String hashPassword(String password) {
        if (password == null || password.isBlank() || password.length() < 8) {
            throw new InvalidRequestException("Le mot de passe doit comporter au moins huit caractères.");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new InvalidRequestException("Le mot de passe ne doit pas dépasser 72 octets UTF-8 (limite BCrypt).");
        }
        return passwordEncoder.encode(password);
    }

    private UserResponse toResponse(User user) {
        return new UserResponse(user.getId(), user.getEmail(), user.getFullName(), user.getRole(),
                user.isActive(), user.getCreatedAt());
    }
}
