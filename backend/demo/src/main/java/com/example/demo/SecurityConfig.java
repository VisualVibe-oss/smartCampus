package com.example.demo;

import com.example.demo.config.AuthCookieProperties;
import com.example.demo.config.CorsProperties;
import com.example.demo.config.JwtProperties;
import com.example.demo.security.AllowedOriginValidationFilter;
import com.example.demo.security.BearerTokenAuthenticationFilter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.authentication.session.NullAuthenticatedSessionStrategy;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
@EnableConfigurationProperties({JwtProperties.class, CorsProperties.class, AuthCookieProperties.class})
public class SecurityConfig {

    private static final String DEFAULT_UNAUTHORIZED_MESSAGE =
            "Authentification requise : fournissez un jeton Bearer valide.";
    private static final String DEFAULT_FORBIDDEN_MESSAGE =
            "Accès refusé : vous n'avez pas les droits nécessaires pour cette opération.";
    private static final String BEARER_PREFIX = "Bearer ";

    private final BearerTokenAuthenticationFilter bearerTokenAuthenticationFilter;
    private final AllowedOriginValidationFilter allowedOriginValidationFilter;
    private final JwtProperties jwtProperties;
    private final CorsProperties corsProperties;
    private final AuthCookieProperties cookieProperties;

    public SecurityConfig(
            BearerTokenAuthenticationFilter bearerTokenAuthenticationFilter,
            AllowedOriginValidationFilter allowedOriginValidationFilter,
            JwtProperties jwtProperties,
            CorsProperties corsProperties,
            AuthCookieProperties cookieProperties) {
        this.bearerTokenAuthenticationFilter = bearerTokenAuthenticationFilter;
        this.allowedOriginValidationFilter = allowedOriginValidationFilter;
        this.jwtProperties = jwtProperties;
        this.corsProperties = corsProperties;
        this.cookieProperties = cookieProperties;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(corsProperties.allowedOrigins());
        configuration.setAllowedMethods(corsProperties.allowedMethods());
        configuration.setAllowedHeaders(corsProperties.allowedHeaders());
        configuration.setExposedHeaders(corsProperties.exposedHeaders());
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(corsProperties.maxAge().toSeconds());

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", configuration);
        return source;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        boolean jwtMode = jwtProperties.enabled();

        http
            .cors(Customizer.withDefaults())
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .httpBasic(AbstractHttpConfigurer::disable)
            .formLogin(AbstractHttpConfigurer::disable)
            .logout(AbstractHttpConfigurer::disable)
            .exceptionHandling(exceptions -> exceptions
                .authenticationEntryPoint((request, response, authException) -> {
                    Integer customStatus = (Integer) request.getAttribute(
                            BearerTokenAuthenticationFilter.AUTH_ERROR_STATUS_ATTRIBUTE);
                    String customMessage = (String) request.getAttribute(
                            BearerTokenAuthenticationFilter.AUTH_ERROR_MESSAGE_ATTRIBUTE);
                    int status = customStatus != null ? customStatus : HttpServletResponse.SC_UNAUTHORIZED;
                    String error = status == HttpServletResponse.SC_FORBIDDEN ? "Forbidden" : "Unauthorized";
                    String message = customMessage != null ? customMessage : DEFAULT_UNAUTHORIZED_MESSAGE;
                    writeSecurityError(response, request, status, error, message);
                })
                .accessDeniedHandler((request, response, accessDeniedException) ->
                    writeSecurityError(response, request, HttpServletResponse.SC_FORBIDDEN,
                            "Forbidden", DEFAULT_FORBIDDEN_MESSAGE)));

        if (jwtMode) {
            // Mode JWT avec cookie HttpOnly de Refresh Token : CSRF activé (Double Submit Cookie SPA)
            // sur tous les endpoints /api/auth/** (login, refresh, logout) ainsi que toute mutation non Bearer.
            CookieCsrfTokenRepository csrfTokenRepository = CookieCsrfTokenRepository.withHttpOnlyFalse();
            csrfTokenRepository.setCookiePath("/");
            csrfTokenRepository.setCookieCustomizer(cookie -> {
                cookie.secure(cookieProperties.secure());
                cookie.sameSite(cookieProperties.sameSite());
                if (cookieProperties.hasDomain()) {
                    cookie.domain(cookieProperties.domain());
                }
            });
            CsrfTokenRequestAttributeHandler requestHandler = new CsrfTokenRequestAttributeHandler();
            requestHandler.setCsrfRequestAttributeName(null);

            http.csrf(csrf -> csrf
                .csrfTokenRepository(csrfTokenRepository)
                .csrfTokenRequestHandler(requestHandler)
                // API stateless (SessionCreationPolicy.STATELESS) : empêche CsrfAuthenticationStrategy
                // de supprimer/régénérer le cookie XSRF-TOKEN sur chaque requête Bearer authentifiée.
                .sessionAuthenticationStrategy(new NullAuthenticatedSessionStrategy())
                .ignoringRequestMatchers(this::isStatelessNonAuthBearerRequest));
        } else {
            // Mode historique opaque (aucun cookie d'authentification utilisé).
            http.csrf(AbstractHttpConfigurer::disable);
        }

        http
            .authorizeHttpRequests(auth -> {
                // Préserve le dispatch interne Spring vers /error (les requêtes directes sur /error restent refusées)
                auth.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll();

                // Preflight CORS
                auth.requestMatchers(HttpMethod.OPTIONS, "/api/**").permitAll();

                // Routes publiques communes (sondes de santé strictement limitées, jamais /actuator/**)
                auth.requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll();
                auth.requestMatchers(HttpMethod.GET,
                        "/actuator/health",
                        "/actuator/health/liveness",
                        "/actuator/health/readiness").permitAll();
                auth.requestMatchers(HttpMethod.HEAD,
                        "/actuator/health",
                        "/actuator/health/liveness",
                        "/actuator/health/readiness").permitAll();

                // Endpoints d'authentification
                auth.requestMatchers(HttpMethod.GET, "/api/auth/me").authenticated();
                if (jwtMode) {
                    // Exposés exclusivement en mode JWT : CSRF protégé + cookie HttpOnly sur refresh/logout.
                    auth.requestMatchers(HttpMethod.GET, "/api/auth/csrf").permitAll();
                    auth.requestMatchers(HttpMethod.POST, "/api/auth/refresh").permitAll();
                    auth.requestMatchers(HttpMethod.POST, "/api/auth/logout").permitAll();
                } else {
                    auth.requestMatchers(HttpMethod.POST, "/api/auth/logout").authenticated();
                }

                // Administration dédiée
                auth.requestMatchers("/api/admin/**").hasRole("ADMIN");

                // Utilisateurs : administration réservée au rôle ADMIN
                auth.requestMatchers(HttpMethod.GET, "/api/users", "/api/users/{id}").hasRole("ADMIN");
                auth.requestMatchers(HttpMethod.HEAD, "/api/users", "/api/users/{id}").hasRole("ADMIN");
                auth.requestMatchers(HttpMethod.POST, "/api/users").hasRole("ADMIN");
                auth.requestMatchers(HttpMethod.PUT, "/api/users/{id}").hasRole("ADMIN");
                auth.requestMatchers(HttpMethod.DELETE, "/api/users/{id}").hasRole("ADMIN");

                // Salles : lecture authentifiée, mutations réservées à ADMIN
                auth.requestMatchers(HttpMethod.GET, "/api/rooms", "/api/rooms/{id}", "/api/rooms/{id}/availability")
                        .authenticated();
                auth.requestMatchers(HttpMethod.HEAD, "/api/rooms", "/api/rooms/{id}", "/api/rooms/{id}/availability")
                        .authenticated();
                auth.requestMatchers(HttpMethod.POST, "/api/rooms").hasRole("ADMIN");
                auth.requestMatchers(HttpMethod.PUT, "/api/rooms/{id}").hasRole("ADMIN");
                auth.requestMatchers(HttpMethod.DELETE, "/api/rooms/{id}").hasRole("ADMIN");

                // Équipements : lecture authentifiée, mutations réservées à ADMIN
                auth.requestMatchers(HttpMethod.GET, "/api/equipment", "/api/equipment/{id}").authenticated();
                auth.requestMatchers(HttpMethod.HEAD, "/api/equipment", "/api/equipment/{id}").authenticated();
                auth.requestMatchers(HttpMethod.POST, "/api/equipment").hasRole("ADMIN");
                auth.requestMatchers(HttpMethod.PUT, "/api/equipment/{id}").hasRole("ADMIN");
                auth.requestMatchers(HttpMethod.DELETE, "/api/equipment/{id}").hasRole("ADMIN");

                // Réservations : authentification requise, propriété et transitions contrôlées côté service
                auth.requestMatchers(HttpMethod.GET, "/api/reservations", "/api/reservations/me", "/api/reservations/{id}")
                        .authenticated();
                auth.requestMatchers(HttpMethod.HEAD, "/api/reservations", "/api/reservations/me", "/api/reservations/{id}")
                        .authenticated();
                auth.requestMatchers(HttpMethod.POST, "/api/reservations").authenticated();
                auth.requestMatchers(HttpMethod.PATCH, "/api/reservations/{id}/cancel").authenticated();

                // Politique denyAll par défaut
                auth.anyRequest().denyAll();
            })
            .addFilterBefore(allowedOriginValidationFilter, CsrfFilter.class)
            .addFilterBefore(bearerTokenAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    private boolean isStatelessNonAuthBearerRequest(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri != null && uri.startsWith("/api/auth/")) {
            return false;
        }
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        return authHeader != null
                && authHeader.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())
                && authHeader.length() > BEARER_PREFIX.length();
    }

    private void writeSecurityError(HttpServletResponse response, HttpServletRequest request,
            int status, String error, String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        String body = """
                {"timestamp":"%s","status":%d,"error":"%s","message":"%s","path":"%s","details":{}}
                """.formatted(Instant.now(), status, escapeJson(error), escapeJson(message),
                escapeJson(request.getRequestURI()));
        response.getWriter().write(body);
    }

    private String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }
}
