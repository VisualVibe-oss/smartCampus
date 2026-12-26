package com.example.demo.postgres;

import com.example.demo.entity.AuthSession;
import com.example.demo.entity.Equipment;
import com.example.demo.entity.LoginAttempt;
import com.example.demo.entity.RefreshToken;
import com.example.demo.entity.RefreshTokenFamily;
import com.example.demo.entity.Reservation;
import com.example.demo.entity.Room;
import com.example.demo.entity.User;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.hibernate.boot.Metadata;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.example.demo.postgres.DatabaseFixtures.ts;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Adoption sécurisée de bases EXISTANTES (SC-196) : schéma créé par Hibernate et schéma issu de
 * docs/schema.sql, avec des données représentatives. Toutes les bases sont jetables.
 *
 * <p>Procédure testée : pré-vérification (lecture seule) → refus d'un Flyway aveugle → baseline
 * explicite à la version 1 → migrate (V2..V6) → données intactes → validation Hibernate.
 */
class ExistingDatabaseAdoptionPostgresIT {

    private static final Instant START = Instant.parse("2031-03-01T08:00:00Z");

    // ---- Scénario A : base créée par Hibernate (ddl-auto=update) ---------------------------------

    @Test
    void hibernateCreatedDatabaseIsAdoptedWithItsDataIntact() {
        try (IsolatedDatabase database = IsolatedDatabase.create("adopt_hibernate")) {
            createHibernateSchema(database);
            Seed seed = seedRepresentativeData(database, true);
            JdbcTemplate jdbc = database.jdbc();
            Map<String, List<Map<String, Object>>> before = snapshot(jdbc);

            // Le schéma Hibernate n'a ni garde-fou d'e-mail ni anti-chevauchement.
            assertThat(FlywayMigrationPostgresIT.constraints(jdbc)).doesNotContain("no_overlapping_reservations");
            assertThat(FlywayMigrationPostgresIT.indexes(jdbc)).doesNotContain("uq_users_email_ci");

            assertThat(runPrecheck(database)).as("données compatibles").isEmpty();
            adopt(database, FlywayMigrationPostgresIT.EXPECTED_VERSIONS.size() - 1);

            assertAdopted(database, before, seed);
            assertThat(countRows(jdbc, "auth_sessions")).as("sessions conservées").isEqualTo(1);
            try (ConfigurableApplicationContext context = ApplicationOnDatabase.start(database)) {
                assertThat(context.isRunning()).as("validation Hibernate après adoption").isTrue();
            }
        }
    }

    // ---- Scénario B : base créée avec docs/schema.sql -------------------------------------------

    @Test
    void referenceSchemaDatabaseIsAdoptedWithItsDataIntact() throws IOException {
        try (IsolatedDatabase database = IsolatedDatabase.create("adopt_reference")) {
            database.execute(Files.readString(Path.of("docs", "schema.sql"), StandardCharsets.UTF_8));
            Seed seed = seedRepresentativeData(database, false);
            JdbcTemplate jdbc = database.jdbc();
            Map<String, List<Map<String, Object>>> before = snapshot(jdbc);

            // Le schéma de référence est déjà durci, mais ne contient pas auth_sessions.
            assertThat(FlywayMigrationPostgresIT.constraints(jdbc)).contains("no_overlapping_reservations");
            assertThat(FlywayMigrationPostgresIT.tables(jdbc)).doesNotContain("auth_sessions");

            assertThat(runPrecheck(database)).as("données compatibles").isEmpty();
            adopt(database, FlywayMigrationPostgresIT.EXPECTED_VERSIONS.size() - 1);

            assertAdopted(database, before, seed);
            assertThat(FlywayMigrationPostgresIT.tables(jdbc)).contains("auth_sessions");
            assertThat(countRows(jdbc, "auth_sessions")).isZero();
            try (ConfigurableApplicationContext context = ApplicationOnDatabase.start(database)) {
                assertThat(context.isRunning()).as("validation Hibernate après adoption").isTrue();
            }
        }
    }

    // ---- Scénario C : données incompatibles ------------------------------------------------------

    @Test
    void precheckDetectsIncompatibleDataAndAForcedMigrationFailsAtomically() {
        try (IsolatedDatabase database = IsolatedDatabase.create("adopt_invalid")) {
            createHibernateSchema(database);
            JdbcTemplate jdbc = database.jdbc();
            insertIncompatibleData(database);
            Map<String, List<Map<String, Object>>> before = snapshot(jdbc);

            List<String> problems = runPrecheck(database);
            assertThat(problems.stream().map(line -> line.substring(0, line.indexOf(':'))).collect(Collectors.toSet()))
                    .contains("duplicate_email_ignoring_case", "room_capacity_not_positive",
                            "duplicate_room_building_code", "reservation_duration_not_168h",
                            "overlapping_confirmed_reservations", "reservation_inconsistent_state",
                            "auth_session_invalid_token_hash");
            assertThat(String.join("\n", problems)).as("aucun e-mail n'est affiché").doesNotContain("@");

            // Même en ignorant la pré-vérification, la migration ne corrompt rien : V4 est annulée en bloc.
            Flyway flyway = adoptionFlyway(database);
            flyway.baseline();
            assertThatThrownBy(flyway::migrate).hasMessageContaining("uq_users_email_ci");
            assertThat(snapshot(jdbc)).as("aucune donnée modifiée ni supprimée").isEqualTo(before);
            assertThat(FlywayMigrationPostgresIT.constraints(jdbc)).doesNotContain("no_overlapping_reservations",
                    "ck_reservations_duration_168h");
            assertThat(FlywayMigrationPostgresIT.indexes(jdbc)).doesNotContain("uq_users_email_ci");
            assertThat(FlywayMigrationPostgresIT.appliedVersions(jdbc)).isEqualTo(List.of("1", "2", "3"));

            // Après correction manuelle des données, la même migration aboutit.
            fixIncompatibleData(jdbc);
            assertThat(runPrecheck(database)).isEmpty();
            MigrateResult result = flyway.migrate();
            assertThat(result.success).isTrue();
            assertThat(FlywayMigrationPostgresIT.appliedVersions(jdbc))
                    .isEqualTo(FlywayMigrationPostgresIT.EXPECTED_VERSIONS);
            assertThat(FlywayMigrationPostgresIT.constraints(jdbc)).contains("no_overlapping_reservations");
        }
    }

    @Test
    void precheckReportsMissingStructure() {
        try (IsolatedDatabase database = IsolatedDatabase.create("adopt_structure")) {
            List<String> problems = runPrecheck(database);
            assertThat(problems).contains("missing_table: users", "missing_table: rooms",
                    "missing_table: equipments", "missing_table: room_equipments",
                    "missing_table: reservations");
        }
    }

    @Test
    void flywayRefusesToTouchANonEmptySchemaWithoutExplicitBaseline() {
        try (IsolatedDatabase database = IsolatedDatabase.create("adopt_refused")) {
            createHibernateSchema(database);
            JdbcTemplate jdbc = database.jdbc();
            Map<String, List<Map<String, Object>>> before = snapshot(jdbc);

            assertThatThrownBy(() -> FlywayMigrationPostgresIT.flyway(database).migrate())
                    .hasMessageContaining("schema history table");

            assertThat(FlywayMigrationPostgresIT.tables(jdbc)).doesNotContain("flyway_schema_history");
            assertThat(snapshot(jdbc)).isEqualTo(before);
        }
    }

    @Test
    void precheckDetectsCurrentHibernateSchemaIncompatibleWithV1BaselineWithoutAlteringData() {
        try (IsolatedDatabase database = IsolatedDatabase.create("adopt_current_hibernate")) {
            createCurrentHibernateSchema(database);
            seedRepresentativeData(database, false);
            JdbcTemplate jdbc = database.jdbc();
            Map<String, List<Map<String, Object>>> before = snapshot(jdbc);

            List<String> problems = runPrecheck(database);
            assertThat(problems).anyMatch(p -> p.startsWith("unexpected_table_for_v1_baseline: login_attempts"));
            assertThat(problems).anyMatch(p -> p.startsWith("unexpected_table_for_v1_baseline: refresh_token_families"));
            assertThat(problems).anyMatch(p -> p.startsWith("unexpected_table_for_v1_baseline: refresh_tokens"));

            // Flyway refuse proprement sans baseline et n'altère aucune donnée.
            assertThatThrownBy(() -> FlywayMigrationPostgresIT.flyway(database).migrate())
                    .hasMessageContaining("schema history table");
            assertThat(snapshot(jdbc)).isEqualTo(before);
        }
    }

    @Test
    void precheckFlagsDatabaseAlreadyManagedByFlyway() {
        try (IsolatedDatabase database = IsolatedDatabase.create("adopt_already_flyway")) {
            FlywayMigrationPostgresIT.flyway(database).migrate();

            List<String> problems = runPrecheck(database);
            assertThat(problems).singleElement()
                    .asString()
                    .startsWith("already_managed_by_flyway:");
        }
    }

    // ---- Procédure d'adoption ---------------------------------------------------------------------

    private static Flyway adoptionFlyway(IsolatedDatabase database) {
        return Flyway.configure()
                .dataSource(database.url(), database.username(), database.password())
                .locations("classpath:db/migration")
                .baselineVersion("1")
                .baselineDescription("Adoption base existante - structure V1 verifiee")
                .baselineOnMigrate(false)
                .cleanDisabled(true)
                .load();
    }

    private static void adopt(IsolatedDatabase database, int expectedMigrations) {
        Flyway flyway = adoptionFlyway(database);
        assertThatThrownBy(flyway::migrate).as("pas de baseline implicite").hasMessageContaining("schema history table");
        flyway.baseline();
        MigrateResult result = flyway.migrate();
        assertThat(result.success).isTrue();
        assertThat(result.migrationsExecuted).isEqualTo(expectedMigrations);
    }

    private static void assertAdopted(IsolatedDatabase database, Map<String, List<Map<String, Object>>> before,
                                      Seed seed) {
        JdbcTemplate jdbc = database.jdbc();

        assertThat(snapshot(jdbc)).as("aucune donnée métier modifiée ni supprimée").isEqualTo(before);
        List<Map<String, Object>> history = FlywayMigrationPostgresIT.history(jdbc);
        assertThat(history.get(0)).containsEntry("version", "1").containsEntry("type", "BASELINE");
        assertThat(FlywayMigrationPostgresIT.appliedVersions(jdbc))
                .isEqualTo(FlywayMigrationPostgresIT.EXPECTED_VERSIONS);

        // Pas d'index d'unicité redondant sur les colonnes déjà protégées avant l'adoption.
        assertThat(countIndexes(jdbc, "rooms", "(building, code)")).isEqualTo(1);
        assertThat(countIndexes(jdbc, "equipments", "(name)")).isEqualTo(1);
        assertThat(countIndexes(jdbc, "users", "lower((email)::text)")).isEqualTo(1);

        // Les garde-fous sont maintenant actifs.
        SqlViolation.assertViolation(
                () -> new DatabaseFixtures(jdbc, null).confirmed(seed.room1(), seed.student(),
                        START.plus(1, ChronoUnit.MINUTES)),
                SqlViolation.EXCLUSION_VIOLATION, "no_overlapping_reservations");
        SqlViolation.assertViolation(
                () -> new DatabaseFixtures(jdbc, null).user("ETUDIANT@UNIV.TEST", "STUDENT"),
                SqlViolation.UNIQUE_VIOLATION, "uq_users_email_ci");
        assertThat(FlywayMigrationPostgresIT.extensions(jdbc)).contains("btree_gist");
        // V8 enrichit auth_sessions (id, token_hash, user_id, created_at, expires_at, session_id, session_type, revoked_at).
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.columns WHERE table_name = 'auth_sessions'", Integer.class))
                .isEqualTo(8);
        assertThat(jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns WHERE table_name = 'auth_sessions'", String.class))
                .containsExactlyInAnyOrder("id", "token_hash", "user_id", "created_at", "expires_at",
                        "session_id", "session_type", "revoked_at");
        assertThat(FlywayMigrationPostgresIT.tables(jdbc))
                .contains("login_attempts", "refresh_token_families", "refresh_tokens");
    }

    // ---- Scénario D : migration incrémentale depuis un schéma V6 avec utilisateurs et sessions opaques --

    @Test
    void v6DatabaseWithUsersAndOpaqueSessionsMigratesCleanlyToLatestSchema() {
        try (IsolatedDatabase database = IsolatedDatabase.create("migrate_from_v6")) {
            // 1. Applique uniquement V1..V6 (état antérieur exact).
            Flyway v6Flyway = Flyway.configure()
                    .dataSource(database.url(), database.username(), database.password())
                    .locations("classpath:db/migration")
                    .target("6")
                    .cleanDisabled(true)
                    .load();
            MigrateResult v6Result = v6Flyway.migrate();
            assertThat(v6Result.success).isTrue();
            assertThat(FlywayMigrationPostgresIT.appliedVersions(database.jdbc()))
                    .containsExactly("1", "2", "3", "4", "5", "6");

            JdbcTemplate jdbc = database.jdbc();
            DatabaseFixtures fixtures = new DatabaseFixtures(jdbc, null);
            UUID student = fixtures.user("v6.student@univ.test", "STUDENT");
            UUID admin = fixtures.user("v6.admin@univ.test", "ADMIN");
            String hash1 = "1".repeat(64);
            String hash2 = "2".repeat(64);
            fixtures.session(student, hash1, Instant.now().plus(8, ChronoUnit.HOURS));
            fixtures.session(admin, hash2, Instant.now().plus(8, ChronoUnit.HOURS));

            // 2. Exécute les migrations suivantes (V7, V8, V9, V10).
            MigrateResult upgradeResult = FlywayMigrationPostgresIT.flyway(database).migrate();
            assertThat(upgradeResult.success).isTrue();
            assertThat(upgradeResult.migrationsExecuted).isEqualTo(4);
            assertThat(FlywayMigrationPostgresIT.appliedVersions(jdbc))
                    .isEqualTo(FlywayMigrationPostgresIT.EXPECTED_VERSIONS);
            Integer equipmentNameMaxLength = jdbc.queryForObject("""
                    SELECT character_maximum_length
                    FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'equipments' AND column_name = 'name'
                    """, Integer.class);
            assertThat(equipmentNameMaxLength).isEqualTo(255);

            // 3. Vérifie que les utilisateurs et sessions opaques existants sont intacts et enrichis.
            assertThat(countRows(jdbc, "users")).isEqualTo(2);
            List<Map<String, Object>> sessions = jdbc.queryForList(
                    "SELECT token_hash, session_id, session_type, revoked_at FROM auth_sessions ORDER BY token_hash");
            assertThat(sessions).hasSize(2);
            assertThat(sessions.get(0)).containsEntry("token_hash", hash1)
                    .containsEntry("session_type", "OPAQUE")
                    .containsEntry("revoked_at", null);
            assertThat(sessions.get(1)).containsEntry("token_hash", hash2)
                    .containsEntry("session_type", "OPAQUE")
                    .containsEntry("revoked_at", null);
            UUID sid1 = (UUID) sessions.get(0).get("session_id");
            UUID sid2 = (UUID) sessions.get(1).get("session_id");
            assertThat(sid1).isNotNull();
            assertThat(sid2).isNotNull().isNotEqualTo(sid1);

            // 4. Démarrage complet avec Hibernate ddl-auto=validate sur la base migrée depuis V6.
            try (ConfigurableApplicationContext context = ApplicationOnDatabase.start(database)) {
                assertThat(context.isRunning()).isTrue();
            }
        }
    }

    // ---- Données ----------------------------------------------------------------------------------

    private record Seed(UUID admin, UUID student, UUID room1, UUID room2) {
    }

    /** Jeu représentatif : tous les statuts, créneaux adjacents, salle inactive, équipements homonymes. */
    private static Seed seedRepresentativeData(IsolatedDatabase database, boolean withSession) {
        JdbcTemplate jdbc = database.jdbc();
        DatabaseFixtures fixtures = new DatabaseFixtures(jdbc, null);
        UUID admin = fixtures.user("admin@univ.test", "ADMIN");
        UUID student = fixtures.user("Etudiant@Univ.Test", "STUDENT");
        fixtures.user("staff@univ.test", "STAFF");
        UUID room1 = fixtures.room("Sciences", "A101", 30, true);
        UUID room2 = fixtures.room("Sciences", "A102", 12, true);
        fixtures.room("Lettres", "A101", 40, true);
        fixtures.room("Sciences", "Z999", 5, false);
        UUID hdmi = fixtures.equipment("HDMI");
        UUID lowerHdmi = fixtures.equipment("hdmi");
        UUID zoom = fixtures.equipment("Zoom");
        fixtures.equip(room1, hdmi);
        fixtures.equip(room1, lowerHdmi);
        fixtures.equip(room1, zoom);
        fixtures.equip(room2, zoom);

        fixtures.confirmed(room1, student, START);
        fixtures.confirmed(room1, student, START.plus(168, ChronoUnit.HOURS)); // créneau adjacent
        fixtures.cancelled(room1, student, START);                              // même créneau, libéré
        fixtures.revoked(room1, student, START, admin);                         // même créneau, libéré
        fixtures.confirmed(room2, admin, START);                                // autre salle, même créneau
        if (withSession) {
            fixtures.session(student, "a".repeat(64), Instant.now().plus(8, ChronoUnit.HOURS));
        }
        return new Seed(admin, student, room1, room2);
    }

    private static void insertIncompatibleData(IsolatedDatabase database) {
        JdbcTemplate jdbc = database.jdbc();
        DatabaseFixtures fixtures = new DatabaseFixtures(jdbc, null);
        UUID first = fixtures.user("Dup@univ.test", "STUDENT");
        fixtures.user("dup@univ.test", "STUDENT");
        UUID roomOk = fixtures.room("Sciences", "A101", 30, true);
        fixtures.room("Sciences", "A101", 20, true);   // doublon bâtiment/code
        UUID roomZero = fixtures.room("Lettres", "B1", 0, true); // capacité nulle
        UUID roomShort = fixtures.room("Lettres", "B2", 10, true);
        fixtures.confirmed(roomOk, first, START);
        fixtures.confirmed(roomOk, first, START.plus(1, ChronoUnit.DAYS)); // chevauchement
        fixtures.reservation(roomShort, first, START, START.plus(167, ChronoUnit.HOURS), "CONFIRMED", null);
        jdbc.update("""
                INSERT INTO reservations (id, user_id, room_id, start_at, end_at, status, created_at)
                VALUES (?, ?, ?, ?, ?, 'CANCELLED', ?)
                """, UUID.randomUUID(), first, roomZero, ts(START), ts(START.plus(168, ChronoUnit.HOURS)),
                ts(Instant.now()));
        fixtures.session(first, "abc", Instant.now().plus(1, ChronoUnit.HOURS));
    }

    private static void fixIncompatibleData(JdbcTemplate jdbc) {
        jdbc.update("UPDATE users SET email = 'dup-2@univ.test' WHERE email = 'dup@univ.test'");
        jdbc.update("UPDATE rooms SET capacity = 10 WHERE capacity = 0");
        jdbc.update("UPDATE rooms SET code = 'A101-bis' WHERE capacity = 20");
        jdbc.update("UPDATE reservations SET end_at = start_at + INTERVAL '168 hours' "
                + "WHERE end_at - start_at = INTERVAL '167 hours'");
        jdbc.update("UPDATE reservations SET status = 'CANCELLED', cancelled_at = NOW() "
                + "WHERE start_at = ? AND status = 'CONFIRMED' AND room_id = "
                + "(SELECT id FROM rooms WHERE code = 'A101' AND building = 'Sciences' LIMIT 1)", ts(START.plus(1,
                ChronoUnit.DAYS)));
        jdbc.update("UPDATE reservations SET cancelled_at = NOW() WHERE status = 'CANCELLED' AND cancelled_at IS NULL");
        jdbc.update("UPDATE auth_sessions SET token_hash = repeat('b', 64) WHERE token_hash = 'abc'");
    }

    // ---- Outils -----------------------------------------------------------------------------------

    private static void createHibernateSchema(IsolatedDatabase database) {
        StandardServiceRegistry registry = new StandardServiceRegistryBuilder()
                .applySetting("jakarta.persistence.jdbc.url", database.url())
                .applySetting("jakarta.persistence.jdbc.user", database.username())
                .applySetting("jakarta.persistence.jdbc.password", database.password())
                .build();
        try {
            Metadata metadata = new MetadataSources(registry)
                    .addAnnotatedClass(User.class).addAnnotatedClass(Room.class)
                    .addAnnotatedClass(Equipment.class).addAnnotatedClass(Reservation.class)
                    .addAnnotatedClass(AuthSession.class)
                    .buildMetadata();
            try (org.hibernate.SessionFactory sessionFactory = metadata.buildSessionFactory()) {
                // Équivalent de ddl-auto=create sur une base vide : le DDL exact que produisait Hibernate avant V8.
                sessionFactory.getSchemaManager().exportMappedObjects(false);
            }
            // Reproduit fidèlement le schéma historique à 5 colonnes d'auth_sessions avant V8.
            database.jdbc().execute("""
                    ALTER TABLE auth_sessions DROP COLUMN IF EXISTS session_id;
                    ALTER TABLE auth_sessions DROP COLUMN IF EXISTS session_type;
                    ALTER TABLE auth_sessions DROP COLUMN IF EXISTS revoked_at;
                    ALTER TABLE auth_sessions ALTER COLUMN token_hash SET NOT NULL;
                    """);
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }

    private static void createCurrentHibernateSchema(IsolatedDatabase database) {
        StandardServiceRegistry registry = new StandardServiceRegistryBuilder()
                .applySetting("jakarta.persistence.jdbc.url", database.url())
                .applySetting("jakarta.persistence.jdbc.user", database.username())
                .applySetting("jakarta.persistence.jdbc.password", database.password())
                .build();
        try {
            Metadata metadata = new MetadataSources(registry)
                    .addAnnotatedClass(User.class).addAnnotatedClass(Room.class)
                    .addAnnotatedClass(Equipment.class).addAnnotatedClass(Reservation.class)
                    .addAnnotatedClass(AuthSession.class).addAnnotatedClass(LoginAttempt.class)
                    .addAnnotatedClass(RefreshTokenFamily.class).addAnnotatedClass(RefreshToken.class)
                    .buildMetadata();
            try (org.hibernate.SessionFactory sessionFactory = metadata.buildSessionFactory()) {
                sessionFactory.getSchemaManager().exportMappedObjects(false);
            }
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }

    /** Exécute la pré-vérification de production (lecture seule) et retourne "problème: détail". */
    static List<String> runPrecheck(IsolatedDatabase database) {
        try {
            String script = new String(new ClassPathResource("db/adoption/precheck-existing-database.sql")
                    .getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            try (Connection connection = database.connection(); Statement statement = connection.createStatement()) {
                List<String> lastResult = new ArrayList<>();
                boolean isResultSet = statement.execute(script);
                while (true) {
                    if (isResultSet) {
                        lastResult = new ArrayList<>();
                        try (ResultSet rs = statement.getResultSet()) {
                            while (rs.next()) {
                                lastResult.add(rs.getString("problem") + ": " + rs.getString("detail"));
                            }
                        }
                    } else if (statement.getUpdateCount() == -1) {
                        break;
                    }
                    isResultSet = statement.getMoreResults();
                }
                return lastResult;
            }
        } catch (IOException | SQLException exception) {
            throw new IllegalStateException("Échec de la pré-vérification", exception);
        }
    }

    private static Map<String, List<Map<String, Object>>> snapshot(JdbcTemplate jdbc) {
        Map<String, List<Map<String, Object>>> snapshot = new LinkedHashMap<>();
        snapshot.put("users", jdbc.queryForList("SELECT * FROM users ORDER BY id"));
        snapshot.put("rooms", jdbc.queryForList("SELECT * FROM rooms ORDER BY id"));
        snapshot.put("equipments", jdbc.queryForList("SELECT * FROM equipments ORDER BY id"));
        snapshot.put("room_equipments", jdbc.queryForList("SELECT * FROM room_equipments ORDER BY room_id, equipment_id"));
        snapshot.put("reservations", jdbc.queryForList("SELECT * FROM reservations ORDER BY id"));
        return snapshot;
    }

    private static int countRows(JdbcTemplate jdbc, String table) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
        return count == null ? 0 : count;
    }

    private static int countIndexes(JdbcTemplate jdbc, String table, String definitionFragment) {
        return (int) jdbc.queryForList("SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND tablename = ? AND indexdef LIKE 'CREATE UNIQUE%'", String.class, table).stream()
                .filter(definition -> definition.contains(definitionFragment)).count();
    }
}