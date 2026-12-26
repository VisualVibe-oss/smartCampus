package com.example.demo.postgres;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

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
}
