package com.example.demo;

import com.example.demo.security.BearerTokenAuthenticationFilter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
public class SecurityConfig {

    private static final String DEFAULT_UNAUTHORIZED_MESSAGE =
            "Authentification requise : fournissez un jeton Bearer valide.";
    private static final String DEFAULT_FORBIDDEN_MESSAGE =
            "Accès refusé : vous n'avez pas les droits nécessaires pour cette opération.";

    private final BearerTokenAuthenticationFilter bearerTokenAuthenticationFilter;

    public SecurityConfig(BearerTokenAuthenticationFilter bearerTokenAuthenticationFilter) {
        this.bearerTokenAuthenticationFilter = bearerTokenAuthenticationFilter;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http)
            throws Exception {

        http
            .csrf(csrf -> csrf.disable())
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
                            "Forbidden", DEFAULT_FORBIDDEN_MESSAGE)))
            .authorizeHttpRequests(auth -> auth
                // Préserve le dispatch interne Spring vers /error (les requêtes directes sur /error restent refusées)
                .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()

                // Routes publiques
                .requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll()
                .requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                .requestMatchers(HttpMethod.HEAD, "/actuator/health").permitAll()

                // Session courante (tout utilisateur authentifié)
                .requestMatchers(HttpMethod.GET, "/api/auth/me").authenticated()
                .requestMatchers(HttpMethod.POST, "/api/auth/logout").authenticated()

                // Administration dédiée
                .requestMatchers("/api/admin/**").hasRole("ADMIN")

                // Utilisateurs : administration réservée au rôle ADMIN
                .requestMatchers(HttpMethod.GET, "/api/users", "/api/users/{id}").hasRole("ADMIN")
                .requestMatchers(HttpMethod.HEAD, "/api/users", "/api/users/{id}").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/users").hasRole("ADMIN")
                .requestMatchers(HttpMethod.PUT, "/api/users/{id}").hasRole("ADMIN")
                .requestMatchers(HttpMethod.DELETE, "/api/users/{id}").hasRole("ADMIN")

                // Salles : lecture authentifiée, mutations réservées à ADMIN
                .requestMatchers(HttpMethod.GET, "/api/rooms", "/api/rooms/{id}").authenticated()
                .requestMatchers(HttpMethod.HEAD, "/api/rooms", "/api/rooms/{id}").authenticated()
                .requestMatchers(HttpMethod.POST, "/api/rooms").hasRole("ADMIN")
                .requestMatchers(HttpMethod.PUT, "/api/rooms/{id}").hasRole("ADMIN")
                .requestMatchers(HttpMethod.DELETE, "/api/rooms/{id}").hasRole("ADMIN")

                // Équipements : lecture authentifiée, mutations réservées à ADMIN
                .requestMatchers(HttpMethod.GET, "/api/equipment", "/api/equipment/{id}").authenticated()
                .requestMatchers(HttpMethod.HEAD, "/api/equipment", "/api/equipment/{id}").authenticated()
                .requestMatchers(HttpMethod.POST, "/api/equipment").hasRole("ADMIN")
                .requestMatchers(HttpMethod.PUT, "/api/equipment/{id}").hasRole("ADMIN")
                .requestMatchers(HttpMethod.DELETE, "/api/equipment/{id}").hasRole("ADMIN")

                // Réservations : authentification requise, propriété et transitions contrôlées côté service ;
                // les anciennes routes génériques PUT et DELETE sont supprimées (refusées par denyAll)
                .requestMatchers(HttpMethod.GET, "/api/reservations", "/api/reservations/me", "/api/reservations/{id}")
                        .authenticated()
                .requestMatchers(HttpMethod.HEAD, "/api/reservations", "/api/reservations/me", "/api/reservations/{id}")
                        .authenticated()
                .requestMatchers(HttpMethod.POST, "/api/reservations").authenticated()
                .requestMatchers(HttpMethod.PATCH, "/api/reservations/{id}/cancel").authenticated()

                // Politique denyAll par défaut
                .anyRequest().denyAll()
            )
            .addFilterBefore(bearerTokenAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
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
