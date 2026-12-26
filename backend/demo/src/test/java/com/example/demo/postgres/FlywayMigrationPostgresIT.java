package com.example.demo.postgres;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Cycle de vie Flyway sur une base VIDE : création, validation Hibernate, objets, redémarrage. */
class FlywayMigrationPostgresIT {

    static final List<String> EXPECTED_VERSIONS = List.of("1", "2", "3", "4", "5", "6", "7", "8", "9", "10");

    static Flyway flyway(IsolatedDatabase database) {
        return Flyway.configure()
                .dataSource(database.url(), database.username(), database.password())
                .locations("classpath:db/migration")
                .cleanDisabled(true)
                .load();
    }

    @Test
    void containerRunsPostgreSql17() {
        try (IsolatedDatabase database = IsolatedDatabase.create("flyway_version")) {
            Integer versionNum = database.jdbc().queryForObject("SHOW server_version_num", Integer.class);
            assertThat(versionNum).isBetween(170000, 179999);
        }
    }

    @Test
    void emptyDatabaseIsFullyCreatedByFlyway() {
        try (IsolatedDatabase database = IsolatedDatabase.create("flyway_empty")) {
            MigrateResult result = flyway(database).migrate();

            assertThat(result.success).isTrue();
            assertThat(result.migrationsExecuted).isEqualTo(EXPECTED_VERSIONS.size());
            JdbcTemplate jdbc = database.jdbc();
            assertThat(appliedVersions(jdbc)).isEqualTo(EXPECTED_VERSIONS);
            assertThat(jdbc.queryForList("SELECT DISTINCT success FROM flyway_schema_history", Boolean.class))
                    .containsExactly(true);
            assertThat(tables(jdbc)).containsExactlyInAnyOrder("users", "rooms", "equipments", "room_equipments",
                    "reservations", "auth_sessions", "login_attempts", "refresh_token_families",
                    "refresh_tokens", "flyway_schema_history");
            assertThat(extensions(jdbc)).contains("btree_gist");
        }
    }

    @Test
    void hibernateValidationSucceedsOnTheFlywayCreatedSchema() {
        try (IsolatedDatabase database = IsolatedDatabase.create("flyway_validate");
             ConfigurableApplicationContext context = ApplicationOnDatabase.start(database)) {
            // Le contexte n'a pu démarrer que parce que Flyway a migré puis que Hibernate a validé.
            assertThat(context.getEnvironment().getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
            assertThat(context.getEnvironment().getProperty("spring.flyway.enabled")).isEqualTo("true");
            assertThat(appliedVersions(database.jdbc())).isEqualTo(EXPECTED_VERSIONS);
        }
    }

    @Test
    void hibernateValidationReallyDetectsSchemaDrift() {
        try (IsolatedDatabase database = IsolatedDatabase.create("flyway_drift")) {
            flyway(database).migrate();
            database.jdbc().execute("ALTER TABLE rooms DROP COLUMN capacity CASCADE");

            assertThatThrownBy(() -> ApplicationOnDatabase.start(database).close())
                    .hasStackTraceContaining("missing column [capacity]");
        }
    }

    @Test
    void restartDoesNotReapplyAnyMigration() {
        try (IsolatedDatabase database = IsolatedDatabase.create("flyway_restart")) {
            try (ConfigurableApplicationContext first = ApplicationOnDatabase.start(database)) {
                assertThat(first.isRunning()).isTrue();
            }
            List<Map<String, Object>> afterFirstStart = history(database.jdbc());

            try (ConfigurableApplicationContext second = ApplicationOnDatabase.start(database)) {
                assertThat(second.isRunning()).isTrue();
            }

            assertThat(history(database.jdbc()))
                    .as("aucune ligne ajoutée ni modifiée (versions, checksums, dates d'installation)")
                    .isEqualTo(afterFirstStart);
            assertThat(afterFirstStart).hasSize(EXPECTED_VERSIONS.size());
            assertThat(flyway(database).info().pending()).isEmpty();

            MigrateResult noop = flyway(database).migrate();
            assertThat(noop.migrationsExecuted).isZero();
        }
    }

    @Test
    void schemaContainsTheExpectedConstraintsAndIndexes() {
        try (IsolatedDatabase database = IsolatedDatabase.create("flyway_objects")) {
            flyway(database).migrate();
            JdbcTemplate jdbc = database.jdbc();

            assertThat(constraints(jdbc)).contains(
                    "users_pkey", "users_role_check", "ck_users_full_name_not_blank", "ck_users_email_not_blank",
                    "ck_users_password_hash_not_blank",
                    "rooms_pkey", "rooms_capacity_check", "uq_rooms_building_code", "ck_rooms_code_not_blank",
                    "ck_rooms_name_not_blank", "ck_rooms_building_not_blank",
                    "equipments_pkey", "uq_equipments_name", "ck_equipments_name_not_blank",
                    "room_equipments_pkey", "room_equipments_room_id_fkey", "room_equipments_equipment_id_fkey",
                    "reservations_pkey", "reservations_user_id_fkey", "reservations_room_id_fkey",
                    "reservations_revoked_by_fkey", "reservations_status_check", "ck_reservations_duration_168h",
                    "ck_reservations_confirmed_state", "ck_reservations_cancelled_state",
                    "ck_reservations_revoked_state", "no_overlapping_reservations",
                    "auth_sessions_pkey", "auth_sessions_user_id_fkey", "uq_auth_sessions_token_hash",
                    "ck_auth_sessions_token_hash_sha256", "ck_auth_sessions_expiry_after_creation",
                    "uq_auth_sessions_session_id", "uq_auth_sessions_sid_user",
                    "ck_auth_sessions_type", "ck_auth_sessions_type_token_hash", "ck_auth_sessions_revoked_at",
                    "login_attempts_pkey", "ck_login_attempts_hash_sha256",
                    "ck_login_attempts_failures_non_negative", "ck_login_attempts_expiry_after_update",
                    "refresh_token_families_pkey", "uq_refresh_token_families_session",
                    "uq_refresh_token_families_identity", "fk_refresh_token_families_user",
                    "fk_refresh_token_families_session", "ck_refresh_token_families_expiry",
                    "ck_refresh_token_families_revoked_at", "ck_refresh_token_families_version",
                    "refresh_tokens_pkey", "fk_refresh_tokens_user", "fk_refresh_tokens_session",
                    "fk_refresh_tokens_family", "fk_refresh_tokens_family_identity",
                    "fk_refresh_tokens_replaced_by", "uq_refresh_tokens_token_hash",
                    "uq_refresh_tokens_family_generation", "ck_refresh_tokens_hash_sha256",
                    "ck_refresh_tokens_generation_positive", "ck_refresh_tokens_expiry_after_creation",
                    "ck_refresh_tokens_family_expiry", "ck_refresh_tokens_consumed_at",
                    "ck_refresh_tokens_revoked_at", "ck_refresh_tokens_replaced_by",
                    "ck_refresh_tokens_version");
            assertThat(indexes(jdbc)).contains("uq_users_email_ci", "idx_reservations_user",
                    "idx_reservations_room_start", "idx_reservations_revoked_by", "idx_room_equipments_equipment",
                    "idx_auth_sessions_user", "idx_auth_sessions_expires_at",
                    "idx_auth_sessions_active_sid", "idx_auth_sessions_user_active",
                    "idx_login_attempts_expires_at", "idx_login_attempts_updated_at",
                    "idx_refresh_token_families_user", "idx_refresh_token_families_active",
                    "idx_refresh_token_families_expires_at",
                    "idx_refresh_tokens_user", "idx_refresh_tokens_session",
                    "idx_refresh_tokens_active_family", "idx_refresh_tokens_expires_at",
                    "uq_refresh_tokens_replaced_by");

            // La contrainte d'exclusion est bien un index GiST partiel sur les réservations CONFIRMED.
            String exclusion = jdbc.queryForObject(
                    "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'no_overlapping_reservations'",
                    String.class);
            assertThat(exclusion).contains("EXCLUDE USING gist", "room_id WITH =",
                    "tstzrange(start_at, end_at, '[)'::text) WITH &&", "(status)::text = 'CONFIRMED'::text");

            // Types PostgreSQL attendus.
            Map<String, String> types = jdbc.queryForList("""
                            SELECT table_name || '.' || column_name AS col, data_type AS type
                            FROM information_schema.columns WHERE table_schema = 'public'
                            """).stream()
                    .collect(java.util.stream.Collectors.toMap(row -> (String) row.get("col"),
                            row -> (String) row.get("type")));
            assertThat(types).containsEntry("users.id", "uuid")
                    .containsEntry("reservations.start_at", "timestamp with time zone")
                    .containsEntry("reservations.end_at", "timestamp with time zone")
                    .containsEntry("reservations.revocation_reason", "text")
                    .containsEntry("auth_sessions.id", "bigint")
                    .containsEntry("auth_sessions.session_id", "uuid")
                    .containsEntry("auth_sessions.session_type", "character varying")
                    .containsEntry("auth_sessions.revoked_at", "timestamp with time zone")
                    .containsEntry("refresh_token_families.id", "uuid")
                    .containsEntry("refresh_tokens.id", "uuid")
                    .containsEntry("refresh_tokens.replaced_by", "uuid")
                    .containsEntry("rooms.capacity", "integer");

            Integer equipmentNameMaxLength = jdbc.queryForObject("""
                    SELECT character_maximum_length
                    FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'equipments' AND column_name = 'name'
                    """, Integer.class);
            assertThat(equipmentNameMaxLength).isEqualTo(255);
        }
    }

    // ---- utilitaires partagés avec les autres tests de migration --------------------------------

    static List<String> appliedVersions(JdbcTemplate jdbc) {
        return jdbc.queryForList(
                "SELECT version FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank",
                String.class);
    }

    static List<Map<String, Object>> history(JdbcTemplate jdbc) {
        return jdbc.queryForList(
                "SELECT installed_rank, version, description, type, checksum, installed_on, success "
                        + "FROM flyway_schema_history ORDER BY installed_rank");
    }

    static Set<String> tables(JdbcTemplate jdbc) {
        return Set.copyOf(jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' "
                        + "AND table_type = 'BASE TABLE'", String.class));
    }

    static Set<String> constraints(JdbcTemplate jdbc) {
        return Set.copyOf(jdbc.queryForList(
                "SELECT conname FROM pg_constraint WHERE connamespace = 'public'::regnamespace", String.class));
    }

    static Set<String> indexes(JdbcTemplate jdbc) {
        return Set.copyOf(jdbc.queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'public'", String.class));
    }

    static Set<String> extensions(JdbcTemplate jdbc) {
        return Set.copyOf(jdbc.queryForList("SELECT extname FROM pg_extension", String.class));
    }
}
