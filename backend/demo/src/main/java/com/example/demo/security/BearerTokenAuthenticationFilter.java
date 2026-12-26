package com.example.demo.security;

import com.example.demo.config.JwtProperties;
import com.example.demo.entity.User;
import com.example.demo.exception.ForbiddenException;
import com.example.demo.exception.UnauthorizedException;
import com.example.demo.security.jwt.JwtAuthenticationResolver;
import com.example.demo.service.AuthService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Filtre d'authentification Bearer sans fallback ambigu :
 * <ul>
 *   <li>si {@code smartcampus.security.jwt.enabled=true} : utilise exclusivement {@link JwtAuthenticationResolver}
 *       (JWT RS256 + contrôle obligatoire de session {@code sid}) ;</li>
 *   <li>sinon : utilise exclusivement les sessions opaques historiques via {@link AuthService}.</li>
 * </ul>
 */
@Component
public class BearerTokenAuthenticationFilter extends OncePerRequestFilter {

    public static final String AUTH_ERROR_STATUS_ATTRIBUTE =
            BearerTokenAuthenticationFilter.class.getName() + ".AUTH_ERROR_STATUS";
    public static final String AUTH_ERROR_MESSAGE_ATTRIBUTE =
            BearerTokenAuthenticationFilter.class.getName() + ".AUTH_ERROR_MESSAGE";

    private static final String BEARER_PREFIX = "Bearer ";
    private static final String INVALID_AUTH_FORMAT_MESSAGE =
            "Format d'authentification invalide : utilisez « Authorization: Bearer <jeton> ».";

    private final boolean jwtModeEnabled;
    private final JwtAuthenticationResolver jwtAuthenticationResolver;
    private final AuthService authService;

    public BearerTokenAuthenticationFilter(
            JwtProperties jwtProperties,
            ObjectProvider<JwtAuthenticationResolver> jwtAuthenticationResolverProvider,
            @Lazy AuthService authService) {
        Objects.requireNonNull(jwtProperties, "jwtProperties is required");
        this.jwtModeEnabled = jwtProperties.enabled();
        this.jwtAuthenticationResolver = jwtAuthenticationResolverProvider.getIfAvailable();
        this.authService = authService;
        if (this.jwtModeEnabled && this.jwtAuthenticationResolver == null) {
            throw new IllegalStateException(
                    "JWT mode is enabled (smartcampus.security.jwt.enabled=true) but JwtAuthenticationResolver is missing.");
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() == null) {
            String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
            if (authorization != null && !authorization.isBlank()) {
                if (!authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
                    request.setAttribute(AUTH_ERROR_STATUS_ATTRIBUTE, HttpServletResponse.SC_UNAUTHORIZED);
                    request.setAttribute(AUTH_ERROR_MESSAGE_ATTRIBUTE, INVALID_AUTH_FORMAT_MESSAGE);
                } else {
                    String token = authorization.substring(BEARER_PREFIX.length()).trim();
                    if (!token.isBlank()) {
                        try {
                            Authentication authentication = authenticateToken(token);
                            SecurityContextHolder.getContext().setAuthentication(authentication);
                        } catch (UnauthorizedException exception) {
                            SecurityContextHolder.clearContext();
                            request.setAttribute(AUTH_ERROR_STATUS_ATTRIBUTE, HttpServletResponse.SC_UNAUTHORIZED);
                            request.setAttribute(AUTH_ERROR_MESSAGE_ATTRIBUTE, exception.getMessage());
                        } catch (ForbiddenException exception) {
                            SecurityContextHolder.clearContext();
                            request.setAttribute(AUTH_ERROR_STATUS_ATTRIBUTE, HttpServletResponse.SC_FORBIDDEN);
                            request.setAttribute(AUTH_ERROR_MESSAGE_ATTRIBUTE, exception.getMessage());
                        }
                    }
                }
            }
        }
        filterChain.doFilter(request, response);
    }

    private Authentication authenticateToken(String token) {
        if (jwtModeEnabled) {
            return jwtAuthenticationResolver.authenticate(token);
        }
        User user = authService.authenticateBearerToken(token);
        var authorities = List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole().name()));
        return new UsernamePasswordAuthenticationToken(user, token, authorities);
    }
}
