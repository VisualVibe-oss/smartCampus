package com.example.demo.security;

import com.example.demo.config.CorsProperties;
import com.example.demo.config.JwtProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Défense en profondeur côté navigateur (SC-190) en mode JWT :
 * valide les en-têtes {@code Origin} (ou {@code Referer} en repli) sur les mutations
 * d'authentification utilisant le cookie HttpOnly ({@code POST /api/auth/login},
 * {@code /refresh}, {@code /logout}) par rapport à la liste blanche CORS externalisée.
 */
@Component
public class AllowedOriginValidationFilter extends OncePerRequestFilter {

    private static final Set<String> PROTECTED_AUTH_PATHS = Set.of(
            "/api/auth/login",
            "/api/auth/refresh",
            "/api/auth/logout");

    private final boolean jwtModeEnabled;
    private final CorsProperties corsProperties;

    public AllowedOriginValidationFilter(JwtProperties jwtProperties, CorsProperties corsProperties) {
        this.jwtModeEnabled = Objects.requireNonNull(jwtProperties, "jwtProperties is required").enabled();
        this.corsProperties = Objects.requireNonNull(corsProperties, "corsProperties is required");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        if (jwtModeEnabled
                && HttpMethod.POST.matches(request.getMethod())
                && PROTECTED_AUTH_PATHS.contains(request.getRequestURI())) {
            String originToCheck = resolveBrowserOrigin(request);
            if (originToCheck != null && !corsProperties.isOriginAllowed(originToCheck)) {
                writeForbidden(response, request);
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    private String resolveBrowserOrigin(HttpServletRequest request) {
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin != null && !origin.isBlank()) {
            return origin.trim();
        }
        String referer = request.getHeader(HttpHeaders.REFERER);
        if (referer != null && !referer.isBlank()) {
            return extractOriginFromReferer(referer.trim());
        }
        return null;
    }

    private static String extractOriginFromReferer(String referer) {
        try {
            URI uri = URI.create(referer);
            if (uri.getScheme() == null || uri.getHost() == null) {
                return referer;
            }
            int port = uri.getPort();
            return port > 0
                    ? uri.getScheme() + "://" + uri.getHost() + ":" + port
                    : uri.getScheme() + "://" + uri.getHost();
        } catch (IllegalArgumentException exception) {
            return referer;
        }
    }

    private static void writeForbidden(HttpServletResponse response, HttpServletRequest request) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        String body = """
                {"timestamp":"%s","status":403,"error":"Forbidden","message":"Origine non autorisée pour cette requête d'authentification.","path":"%s","details":{}}
                """.formatted(Instant.now(), request.getRequestURI().replace("\"", "\\\""));
        response.getWriter().write(body);
    }
}
