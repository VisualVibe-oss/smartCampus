package com.example.demo.postgres;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

/**
 * Base de données jetable créée dans le conteneur éphémère : jamais la base du développeur,
 * jamais une base distante. Détruite à la fermeture.
 */
public final class IsolatedDatabase implements AutoCloseable {

    private final PostgreSQLContainer container;
    private final String name;
    private final String url;

    private IsolatedDatabase(PostgreSQLContainer container, String name) {
        this.container = container;
        this.name = name;
        this.url = "jdbc:postgresql://" + container.getHost() + ":"
                + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + "/" + name;
    }

    public static IsolatedDatabase create(String prefix) {
        PostgreSQLContainer container = PostgresContainerSupport.container();
        String name = prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection admin = DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(),
                container.getPassword());
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE \"" + name + "\"");
        } catch (SQLException exception) {
            throw new IllegalStateException("Impossible de créer la base jetable " + name, exception);
        }
        return new IsolatedDatabase(container, name);
    }

    public String name() {
        return name;
    }

    public String url() {
        return url;
    }

    public String username() {
        return container.getUsername();
    }

    public String password() {
        return container.getPassword();
    }

    public Connection connection() throws SQLException {
        return DriverManager.getConnection(url, username(), password());
    }

    public DataSource dataSource() {
        return new DriverManagerDataSource(url, username(), password());
    }

    public JdbcTemplate jdbc() {
        return new JdbcTemplate(dataSource());
    }

    /** Exécute un script SQL complet (plusieurs instructions, blocs DO $$ compris). */
    public void execute(String script) {
        try (Connection connection = connection(); Statement statement = connection.createStatement()) {
            statement.execute(script);
        } catch (SQLException exception) {
            throw new IllegalStateException("Échec du script SQL sur " + name, exception);
        }
    }

    @Override
    public void close() {
        try (Connection admin = DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(),
                container.getPassword());
             Statement statement = admin.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS \"" + name + "\" WITH (FORCE)");
        } catch (SQLException exception) {
            throw new IllegalStateException("Impossible de supprimer la base jetable " + name, exception);
        }
    }
}
