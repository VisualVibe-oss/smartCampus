package com.example.demo.postgres;

import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.UUID;

/**
 * Conteneur PostgreSQL 17 unique pour toute la suite {@code *PostgresIT} (une seule JVM Failsafe).
 *
 * <p>Il est démarré à la première demande et arrêté par Ryuk/Testcontainers à la fin de la JVM.
 * Si Docker est inaccessible, la suite ÉCHOUE avec un message explicite : elle n'est jamais ignorée
 * silencieusement (pas de {@code disabledWithoutDocker}, pas d'{@code Assumptions}).
 */
public final class PostgresContainerSupport {

    /** Image officielle imposée par SC-195. */
    public static final DockerImageName IMAGE = DockerImageName.parse("postgres:17");

    private static PostgreSQLContainer container;

    private PostgresContainerSupport() {
    }

    public static synchronized PostgreSQLContainer container() {
        if (container == null) {
            if (!DockerClientFactory.instance().isDockerAvailable()) {
                throw new IllegalStateException("""
                        Docker est inaccessible : la suite PostgreSQL (-Ppostgres-it) exige un moteur Docker \
                        en cours d'execution. Demarrez Docker Desktop puis relancez. \
                        Ces tests ne sont jamais ignores silencieusement.""");
            }
            PostgreSQLContainer started = new PostgreSQLContainer(IMAGE)
                    .withDatabaseName("smartcampus")
                    .withUsername("smartcampus_it")
                    // Conteneur éphémère et isolé : mot de passe aléatoire, jamais réutilisé ni commité.
                    .withPassword(UUID.randomUUID().toString());
            started.start();
            container = started;
        }
        return container;
    }
}
