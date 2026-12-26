package com.example.demo.controller;

import com.example.demo.dto.LoginRequest;
import com.example.demo.dto.LoginResponse;
import com.example.demo.dto.UserResponse;
import com.example.demo.entity.User;
import com.example.demo.exception.UnauthorizedException;
import com.example.demo.security.cookie.RefreshTokenCookieService;
import com.example.demo.security.jwt.ValidatedAccessToken;
import com.example.demo.service.AuthService;
import com.example.demo.service.AuthService.AuthLoginOutcome;
import com.example.demo.service.AuthService.LogoutOutcome;
import com.example.demo.service.AuthService.SessionMismatchLogoutException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final String BEARER_PREFIX = "Bearer ";

    private final AuthService service;
    private final RefreshTokenCookieService cookieService;

    public AuthController(AuthService service, RefreshTokenCookieService cookieService) {
        this.service = service;
        this.cookieService = cookieService;
    }

    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletResponse response) {
        AuthLoginOutcome outcome = service.loginWithSession(request);
        if (outcome.hasRefreshCookie()) {
            ResponseCookie cookie = cookieService.createRefreshCookie(
                    outcome.rawRefreshToken(),
                    outcome.refreshExpiresAt(),
                    outcome.issuedAt());
            response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        }
        return ResponseEntity.ok(outcome.response());
    }

    @GetMapping("/me")
    public UserResponse me(
            @AuthenticationPrincipal User currentUser,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        if (service.isJwtModeEnabled()) {
            return service.currentUserFromPrincipal(currentUser);
        }
        return service.currentUser(extractBearerToken(authorization));
    }

    @PostMapping("/refresh")
    public ResponseEntity<LoginResponse> refresh(
            HttpServletRequest request,
            HttpServletResponse response) {
        String rawRefreshToken = cookieService.extractRefreshToken(request).orElse(null);
        try {
            AuthLoginOutcome outcome = service.refreshJwtSession(rawRefreshToken);
            ResponseCookie rotatedCookie = cookieService.createRefreshCookie(
                    outcome.rawRefreshToken(),
                    outcome.refreshExpiresAt(),
                    outcome.issuedAt());
            response.addHeader(HttpHeaders.SET_COOKIE, rotatedCookie.toString());
            return ResponseEntity.ok(outcome.response());
        } catch (UnauthorizedException exception) {
            response.addHeader(HttpHeaders.SET_COOKIE, cookieService.clearRefreshCookie().toString());
            throw exception;
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(
            Authentication authentication,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            HttpServletRequest request,
            HttpServletResponse response) {
        if (!service.isJwtModeEnabled()) {
            service.logout(extractBearerToken(authorization));
            return ResponseEntity.noContent().build();
        }

        ValidatedAccessToken validatedAccessToken =
                (authentication != null && authentication.getDetails() instanceof ValidatedAccessToken validated)
                        ? validated
                        : null;
        String rawBearerToken = extractOptionalBearerToken(authorization);
        String rawRefreshToken = cookieService.extractRefreshToken(request).orElse(null);
        try {
            LogoutOutcome outcome = service.logoutJwtSession(validatedAccessToken, rawBearerToken, rawRefreshToken);
            if (outcome.clearRefreshCookie()) {
                response.addHeader(HttpHeaders.SET_COOKIE, cookieService.clearRefreshCookie().toString());
            }
            return ResponseEntity.noContent().build();
        } catch (SessionMismatchLogoutException exception) {
            // Préserve le cookie appartenant à une autre session indépendante.
            throw exception;
        } catch (UnauthorizedException exception) {
            response.addHeader(HttpHeaders.SET_COOKIE, cookieService.clearRefreshCookie().toString());
            throw exception;
        }
    }

    @GetMapping("/csrf")
    public Map<String, String> csrf(CsrfToken csrfToken) {
        if (!service.isJwtModeEnabled() || csrfToken == null) {
            throw new UnauthorizedException("Endpoint CSRF disponible uniquement en mode JWT.");
        }
        // Force la matérialisation du jeton différé afin que le cookie XSRF-TOKEN soit émis.
        return Map.of(
                "headerName", csrfToken.getHeaderName(),
                "parameterName", csrfToken.getParameterName(),
                "token", csrfToken.getToken());
    }

    private String extractBearerToken(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            return null;
        }
        if (!authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            throw new UnauthorizedException(
                    "Format d'authentification invalide : utilisez « Authorization: Bearer <jeton> ».");
        }
        return authorization.substring(BEARER_PREFIX.length()).trim();
    }

    private String extractOptionalBearerToken(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            return null;
        }
        if (!authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return null;
        }
        String token = authorization.substring(BEARER_PREFIX.length()).trim();
        return token.isEmpty() ? null : token;
    }
}
