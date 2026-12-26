package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Base des tests Spring sur PostgreSQL 17 : profil {@code postgres} (Flyway + ddl-auto=validate),
 * DataSource fourni par {@code @ServiceConnection}. Une seule configuration : le contexte Spring est
 * mis en cache et partagé par toutes les sous-classes ; chaque test repart de tables vides.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("postgres")
@Import(PostgresTestContainerConfiguration.class)
public abstract class AbstractPostgresIT {

    @Autowired
    protected MockMvc mvc;
    @Autowired
    protected JdbcTemplate jdbc;
    @Autowired
    protected PasswordEncoder passwordEncoder;

    protected DatabaseFixtures fixtures;

    @BeforeEach
    void resetDatabase() {
        fixtures = new DatabaseFixtures(jdbc, passwordEncoder);
        fixtures.truncateAll();
    }

    /** Authentifie un compte réel via {@code POST /api/auth/login} et retourne l'en-tête {@code Bearer ...}. */
    protected String loginBearer(String email, String rawPassword) throws Exception {
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, rawPassword)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return "Bearer " + JsonPath.<String>read(body, "$.token");
    }

    /** Crée un utilisateur réel (BCrypt) puis ouvre une session opaque authentifiée. */
    protected AuthenticatedAccount authenticateNewUser(String email, String fullName, String role,
                                                       String rawPassword) throws Exception {
        UUID id = fixtures.loginUser(email, fullName, role, rawPassword);
        return new AuthenticatedAccount(id, email, fullName, role, loginBearer(email, rawPassword));
    }

    protected record AuthenticatedAccount(UUID id, String email, String fullName, String role, String authorization) {
    }
}
