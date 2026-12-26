package com.example.demo.postgres;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Branche automatiquement le DataSource Spring sur le conteneur PostgreSQL 17 partagé
 * ({@link ServiceConnection} remplace spring.datasource.*).
 */
@TestConfiguration(proxyBeanMethods = false)
public class PostgresTestContainerConfiguration {

    /** destroyMethod vide : le conteneur est partagé entre contextes et arrêté en fin de JVM. */
    @Bean(destroyMethod = "")
    @ServiceConnection
    PostgreSQLContainer postgresContainer() {
        return PostgresContainerSupport.container();
    }
}
