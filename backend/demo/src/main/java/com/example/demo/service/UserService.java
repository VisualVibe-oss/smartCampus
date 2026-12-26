package com.example.demo.service;

import com.example.demo.dto.UserCreateRequest;
import com.example.demo.dto.UserResponse;
import com.example.demo.dto.UserUpdateRequest;
import com.example.demo.entity.User;
import com.example.demo.exception.ConflictException;
import com.example.demo.exception.InvalidRequestException;
import com.example.demo.exception.ResourceNotFoundException;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.RefreshTokenFamilyRepository;
import com.example.demo.repository.RefreshTokenRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.UserRepository;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class UserService {
    private final UserRepository userRepository;
    private final ReservationRepository reservationRepository;
    private final AuthSessionRepository sessionRepository;
    private final RefreshTokenFamilyRepository refreshTokenFamilyRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final PasswordEncoder passwordEncoder;

    public UserService(UserRepository userRepository, ReservationRepository reservationRepository,
            AuthSessionRepository sessionRepository, RefreshTokenFamilyRepository refreshTokenFamilyRepository,
            RefreshTokenRepository refreshTokenRepository, PasswordEncoder passwordEncoder) {
        this.userRepository = userRepository;
        this.reservationRepository = reservationRepository;
        this.sessionRepository = sessionRepository;
        this.refreshTokenFamilyRepository = refreshTokenFamilyRepository;
        this.refreshTokenRepository = refreshTokenRepository;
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

    @Transactional
    public UserResponse update(UUID id, UserUpdateRequest request) {
        User user = findUser(id);
        String email = request.email().trim();
        if (userRepository.existsByEmailIgnoreCaseAndIdNot(email, id)) {
            throw new ConflictException("Cette adresse email est déjà utilisée.");
        }
        user.setEmail(email);
        user.setFullName(request.fullName().trim());
        user.setRole(request.role());
        if (request.active() != null) {
            user.setActive(request.active());
        }
        if (request.password() != null) {
            user.setPasswordHash(hashPassword(request.password()));
        }
        return toResponse(userRepository.saveAndFlush(user));
    }

    @Transactional
    public void delete(UUID id) {
        User user = findUser(id);
        if (reservationRepository.existsByUser_Id(id)) {
            throw new ConflictException("Cet utilisateur est encore référencé par une réservation.");
        }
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
