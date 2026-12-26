package com.example.demo.security.jwt;

import com.example.demo.entity.User;
import com.example.demo.exception.ForbiddenException;
import com.example.demo.exception.UnauthorizedException;
import com.example.demo.repository.UserRepository;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Convertit un Access Token JWT RS256 validé en {@link Authentication} Spring Security
 * préservant exactement le contrat RBAC ({@code ROLE_*}) et le principal {@link User}
 * attendus par {@code ReservationController}, {@code AdminController} et {@code ReservationService}.
 *
 * <p>En mode JWT, la vérification de l'état de la session ({@code sid}) via
 * {@link SessionStatusChecker} est strictement obligatoire : l'application refuse de démarrer
 * sans ce composant et aucune authentification ne peut réussir sans contrôle de session.
 */
@Service
@ConditionalOnProperty(prefix = "smartcampus.security.jwt", name = "enabled", havingValue = "true")
public class JwtAuthenticationResolver {

    private static final String DISABLED_ACCOUNT =
            "Ce compte est désactivé. Contactez l'administration.";
    private static final String INVALID_ACCESS_TOKEN =
            "Jeton d'accès invalide ou expiré. Veuillez vous reconnecter.";

    private final JwtTokenService jwtTokenService;
    private final UserRepository userRepository;
    private final SessionStatusChecker sessionStatusChecker;

    public JwtAuthenticationResolver(
            JwtTokenService jwtTokenService,
            UserRepository userRepository,
            SessionStatusChecker sessionStatusChecker) {
        this.jwtTokenService = Objects.requireNonNull(jwtTokenService, "jwtTokenService is required");
        this.userRepository = Objects.requireNonNull(userRepository, "userRepository is required");
        this.sessionStatusChecker = Objects.requireNonNull(
                sessionStatusChecker, "sessionStatusChecker is mandatory when JWT mode is enabled");
    }

    @Transactional(readOnly = true)
    public Authentication authenticate(String rawAccessToken) {
        ValidatedAccessToken validated = jwtTokenService.validateAccessToken(rawAccessToken);
        return authenticateValidated(validated, sessionStatusChecker);
    }

    @Transactional(readOnly = true)
    public Authentication authenticate(String rawAccessToken, SessionStatusChecker overrideChecker) {
        Objects.requireNonNull(overrideChecker, "sessionStatusChecker is required");
        ValidatedAccessToken validated = jwtTokenService.validateAccessToken(rawAccessToken);
        return authenticateValidated(validated, overrideChecker);
    }

    private Authentication authenticateValidated(
            ValidatedAccessToken validated,
            SessionStatusChecker checker) {
        if (!checker.isSessionActive(validated.sessionId(), validated.userId())) {
            throw new UnauthorizedException(INVALID_ACCESS_TOKEN);
        }

        User user = userRepository.findById(validated.userId())
                .orElseThrow(() -> new UnauthorizedException(INVALID_ACCESS_TOKEN));

        if (!user.isActive()) {
            throw new ForbiddenException(DISABLED_ACCOUNT);
        }

        if (user.getRole() != validated.role()) {
            throw new UnauthorizedException(INVALID_ACCESS_TOKEN);
        }

        var authorities = List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole().name()));
        var authentication = new UsernamePasswordAuthenticationToken(user, null, authorities);
        authentication.setDetails(validated);
        return authentication;
    }
}
