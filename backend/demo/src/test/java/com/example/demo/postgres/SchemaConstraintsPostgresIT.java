package com.example.demo.postgres;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static com.example.demo.postgres.SqlViolation.CHECK_VIOLATION;
import static com.example.demo.postgres.SqlViolation.FOREIGN_KEY_VIOLATION;
import static com.example.demo.postgres.SqlViolation.UNIQUE_VIOLATION;
import static com.example.demo.postgres.SqlViolation.assertViolation;
import static org.assertj.core.api.Assertions.assertThatCode;

/** Contraintes d'unicité, de domaine et d'intégrité référentielle hors réservations. */
class SchemaConstraintsPostgresIT extends AbstractPostgresIT {

    @Test
    void emailsAreUniqueIgnoringCase() {
        fixtures.user("Etudiant@Univ.Test", "STUDENT");

        assertViolation(() -> fixtures.user("etudiant@univ.test", "STAFF"), UNIQUE_VIOLATION, "uq_users_email_ci");
        assertThatCode(() -> fixtures.user("autre@univ.test", "STAFF")).doesNotThrowAnyException();
    }

    @Test
    void rolesAreRestrictedToTheKnownValues() {
        assertViolation(() -> fixtures.user("pirate@univ.test", "SUPERADMIN"), CHECK_VIOLATION, "users_role_check");
        for (String role : new String[] {"STUDENT", "STAFF", "ADMIN"}) {
            assertThatCode(() -> fixtures.user(role.toLowerCase() + "@univ.test", role)).doesNotThrowAnyException();
        }
    }

    @Test
    void blankUserFieldsAreRejected() {
        assertViolation(() -> fixtures.userWithHash("   ", "STUDENT", "hash", true), CHECK_VIOLATION,
                "ck_users_email_not_blank");
        assertViolation(() -> fixtures.userWithHash("x@univ.test", "STUDENT", "  ", true), CHECK_VIOLATION,
                "ck_users_password_hash_not_blank");
    }

    @Test
    void roomCapacityMustBePositive() {
        assertViolation(() -> fixtures.room("Sciences", "A1", 0, true), CHECK_VIOLATION, "rooms_capacity_check");
        assertViolation(() -> fixtures.room("Sciences", "A2", -5, true), CHECK_VIOLATION, "rooms_capacity_check");
        assertThatCode(() -> fixtures.room("Sciences", "A3", 1, true)).doesNotThrowAnyException();
    }

    @Test
    void roomCodeIsUniquePerBuildingOnly() {
        fixtures.room("Sciences", "A101", 30, true);

        assertViolation(() -> fixtures.room("Sciences", "A101", 10, false), UNIQUE_VIOLATION,
                "uq_rooms_building_code");
        assertThatCode(() -> fixtures.room("Lettres", "A101", 10, true)).doesNotThrowAnyException();
    }

    @Test
    void equipmentNamesAreUniqueAndCaseSensitive() {
        fixtures.equipment("HDMI");

        assertViolation(() -> fixtures.equipment("HDMI"), UNIQUE_VIOLATION, "uq_equipments_name");
        assertThatCode(() -> fixtures.equipment("hdmi")).doesNotThrowAnyException();
        assertViolation(() -> fixtures.equipment("   "), CHECK_VIOLATION, "ck_equipments_name_not_blank");
    }

    @Test
    void roomEquipmentLinkIsUniqueAndReferentiallyChecked() {
        UUID room = fixtures.room("Sciences", "A101", 30, true);
        UUID equipment = fixtures.equipment("Projecteur");
        fixtures.equip(room, equipment);

        assertViolation(() -> fixtures.equip(room, equipment), UNIQUE_VIOLATION, "room_equipments_pkey");
        assertViolation(() -> fixtures.equip(room, UUID.randomUUID()), FOREIGN_KEY_VIOLATION,
                "room_equipments_equipment_id_fkey");
    }

    @Test
    void authSessionsAreCoherent() {
        UUID user = fixtures.user("session@univ.test", "STUDENT");
        String hash = "d".repeat(64);
        fixtures.session(user, hash, java.time.Instant.now().plusSeconds(3600));

        assertViolation(() -> fixtures.session(user, hash, java.time.Instant.now().plusSeconds(3600)),
                UNIQUE_VIOLATION, "uq_auth_sessions_token_hash");
        assertViolation(() -> fixtures.session(user, "pas-un-sha256", java.time.Instant.now().plusSeconds(3600)),
                CHECK_VIOLATION, "ck_auth_sessions_token_hash_sha256");
        assertViolation(() -> fixtures.session(user, "E".repeat(64), java.time.Instant.now().plusSeconds(3600)),
                CHECK_VIOLATION, "ck_auth_sessions_token_hash_sha256");
        assertViolation(() -> fixtures.session(user, "f".repeat(64), java.time.Instant.now().minusSeconds(60)),
                CHECK_VIOLATION, "ck_auth_sessions_expiry_after_creation");
        assertViolation(() -> fixtures.session(UUID.randomUUID(), "0".repeat(64),
                java.time.Instant.now().plusSeconds(3600)), FOREIGN_KEY_VIOLATION, "auth_sessions_user_id_fkey");
    }

    @Test
    void auditTrailIsRestrictedByForeignKeys() {
        UUID user = fixtures.user("fk@univ.test", "STUDENT");
        UUID room = fixtures.room("Sciences", "A101", 30, true);
        fixtures.confirmed(room, user, java.time.Instant.parse("2031-01-01T00:00:00Z"));

        assertViolation(() -> jdbc.update("DELETE FROM users WHERE id = ?", user), FOREIGN_KEY_VIOLATION,
                "reservations_user_id_fkey");
        assertViolation(() -> jdbc.update("DELETE FROM rooms WHERE id = ?", room), FOREIGN_KEY_VIOLATION,
                "reservations_room_id_fkey");
        assertViolation(() -> fixtures.confirmed(UUID.randomUUID(), user,
                java.time.Instant.parse("2032-01-01T00:00:00Z")), FOREIGN_KEY_VIOLATION,
                "reservations_room_id_fkey");
    }
}
