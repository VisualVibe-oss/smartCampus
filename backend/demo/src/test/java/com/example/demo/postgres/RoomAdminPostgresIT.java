package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import static com.example.demo.postgres.DatabaseFixtures.RESERVATION_DURATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 21 (SC-40, SC-41, SC-120, SC-122, SC-123, SC-125) : tests d'intégration PostgreSQL 17
 * réels pour l'administration complète des salles (création, modification partielle, désactivation,
 * réactivation, intégrité de l'historique et RBAC).
 */
class RoomAdminPostgresIT extends AbstractPostgresIT {

    private static final String PASSWORD = "RoomAdminPg123!";
    private static final UUID UNKNOWN_ID = UUID.fromString("00000000-0000-0000-0000-000000000099");

    private AuthenticatedAccount admin;
    private AuthenticatedAccount staff;
    private AuthenticatedAccount student;

    @BeforeEach
    void createAccounts() throws Exception {
        admin = authenticateNewUser("admin.roomadmin@univ.test", "Admin Salles", "ADMIN", PASSWORD);
        staff = authenticateNewUser("staff.roomadmin@univ.test", "Staff Salles", "STAFF", PASSWORD);
        student = authenticateNewUser("student.roomadmin@univ.test", "Student Salles", "STUDENT", PASSWORD);
    }

    @Test
    void adminCreatesRoomWithAndWithoutEquipmentsVisibleInCatalogueOnPostgresql() throws Exception {
        UUID zoom = fixtures.equipment("Zoom");
        UUID hdmi = fixtures.equipment("HDMI");

        MvcResult withEq = mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "A101",
                                  "name": "Laboratoire informatique",
                                  "building": "A",
                                  "capacity": 30,
                                  "equipmentIds": ["%s", "%s"]
                                }
                                """.formatted(zoom, hdmi)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("A101"))
                .andExpect(jsonPath("$.name").value("Laboratoire informatique"))
                .andExpect(jsonPath("$.building").value("A"))
                .andExpect(jsonPath("$.capacity").value(30))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.equipmentIds", hasSize(2)))
                .andExpect(jsonPath("$.equipments[*].name", contains("HDMI", "Zoom")))
                .andReturn();

        String roomWithEqId = JsonPath.read(withEq.getResponse().getContentAsString(), "$.id");
        assertThat(withEq.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/api/rooms/" + roomWithEqId);

        // Création sans équipement + même code dans un autre bâtiment -> 201 Created
        MvcResult withoutEq = mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "A101",
                                  "name": "Salle séminaire",
                                  "building": "B",
                                  "capacity": 20,
                                  "equipmentIds": []
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.equipmentIds", hasSize(0)))
                .andExpect(jsonPath("$.equipments", hasSize(0)))
                .andReturn();

        String roomWithoutEqId = JsonPath.read(withoutEq.getResponse().getContentAsString(), "$.id");
        assertThat(withoutEq.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/api/rooms/" + roomWithoutEqId);

        // Visibilité immédiate dans le catalogue actif
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].id").value(roomWithEqId))
                .andExpect(jsonPath("$[0].equipment[*].name", contains("HDMI", "Zoom")))
                .andExpect(jsonPath("$[1].id").value(roomWithoutEqId))
                .andExpect(jsonPath("$[1].equipment", hasSize(0)));
    }

    @Test
    void duplicateCodeInBuildingUnknownEquipmentValidationAndRbacAreEnforcedAtomicallyOnPostgresql() throws Exception {
        UUID eq = fixtures.equipment("Projecteur");

        // Anonyme -> 401, STUDENT/STAFF -> 403
        mvc.perform(post("/api/admin/rooms")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"R1","name":"Anonyme","building":"A","capacity":15,"equipmentIds":[]}
                                """))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, student.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"R1","name":"Student","building":"A","capacity":15,"equipmentIds":[]}
                                """))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, staff.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"R1","name":"Staff","building":"A","capacity":15,"equipmentIds":[]}
                                """))
                .andExpect(status().isForbidden());

        // Validation invalide -> 400
        mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"R1","name":"Capacité nulle","building":"A","capacity":0,"equipmentIds":[]}
                                """))
                .andExpect(status().isBadRequest());

        // Équipement inexistant combiné à un équipement existant -> 404 sans données partielles
        mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"R1","name":"Inconnu","building":"A","capacity":20,"equipmentIds":["%s","%s"]}
                                """.formatted(eq, UNKNOWN_ID)))
                .andExpect(status().isNotFound());

        assertThat(countTable("rooms")).isZero();
        assertThat(countTable("room_equipments")).isZero();

        // Création valide puis doublon (building, code) -> 409 sans ligne supplémentaire
        mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"R1","name":"Originale","building":"A","capacity":20,"equipmentIds":["%s"]}
                                """.formatted(eq)))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"R1","name":"Doublon","building":"A","capacity":25,"equipmentIds":["%s"]}
                                """.formatted(eq)))
                .andExpect(status().isConflict());

        assertThat(countTable("rooms")).isEqualTo(1);
        assertThat(countTable("room_equipments")).isEqualTo(1);
    }

    @Test
    void partialPatchPreservesAbsentFieldsEnforcesUniquenessAndAtomicityOnPostgresql() throws Exception {
        UUID hdmi = fixtures.equipment("HDMI");
        UUID zoom = fixtures.equipment("Zoom");
        UUID room1 = fixtures.room("Sciences", "P101", "Salle P101", 30, true);
        fixtures.equip(room1, hdmi);
        fixtures.room("Sciences", "P102", "Salle P102", 20, true);

        // RBAC : anonyme 401, STUDENT/STAFF 403
        mvc.perform(patch("/api/admin/rooms/{id}", room1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"capacity\": 50}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(patch("/api/admin/rooms/{id}", room1)
                        .header(HttpHeaders.AUTHORIZATION, student.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"capacity\": 50}"))
                .andExpect(status().isForbidden());
        mvc.perform(patch("/api/admin/rooms/{id}", room1)
                        .header(HttpHeaders.AUTHORIZATION, staff.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"capacity\": 50}"))
                .andExpect(status().isForbidden());

        // Modification partielle d'un champ : les autres champs et équipements sont préservés
        mvc.perform(patch("/api/admin/rooms/{id}", room1)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"capacity\": 55}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("P101"))
                .andExpect(jsonPath("$.name").value("Salle P101"))
                .andExpect(jsonPath("$.building").value("Sciences"))
                .andExpect(jsonPath("$.capacity").value(55))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.equipments[*].name", contains("HDMI")));

        // Explicit null, champ inconnu, doublon (building, code), équipement inconnu -> aucune mutation partielle
        mvc.perform(patch("/api/admin/rooms/{id}", room1)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": null}"))
                .andExpect(status().isBadRequest());
        mvc.perform(patch("/api/admin/rooms/{id}", room1)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"is_active\": false}"))
                .andExpect(status().isBadRequest());
        mvc.perform(patch("/api/admin/rooms/{id}", room1)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\": \"P102\", \"capacity\": 99}"))
                .andExpect(status().isConflict());
        mvc.perform(patch("/api/admin/rooms/{id}", room1)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"Rollback\", \"equipmentIds\": [\"%s\", \"%s\"]}".formatted(zoom, UNKNOWN_ID)))
                .andExpect(status().isNotFound());
        mvc.perform(patch("/api/admin/rooms/{id}", UNKNOWN_ID)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"capacity\": 40}"))
                .andExpect(status().isNotFound());

        assertThat(jdbc.queryForObject("SELECT capacity FROM rooms WHERE id = ?", Integer.class, room1)).isEqualTo(55);
        assertThat(jdbc.queryForObject("SELECT name FROM rooms WHERE id = ?", String.class, room1)).isEqualTo("Salle P101");
        assertThat(countRoomEquipments(room1)).isEqualTo(1);

        // Suppression de tous les équipements via []
        mvc.perform(patch("/api/admin/rooms/{id}", room1)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"equipmentIds\": []}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.equipmentIds", hasSize(0)))
                .andExpect(jsonPath("$.equipments", hasSize(0)));
        assertThat(countRoomEquipments(room1)).isZero();
    }

    @Test
    void deactivationPreservesConfirmedAndHistoricalReservationsAndReactivationRestoresAvailabilityOnPostgresql()
            throws Exception {
        UUID hdmi = fixtures.equipment("HDMI");
        UUID room = fixtures.room("Sciences", "D101", "Amphi Désactivation", 40, true);
        fixtures.equip(room, hdmi);

        Instant slotConfirmed = Instant.now().plus(25, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Instant slotCancelled = slotConfirmed.plus(RESERVATION_DURATION);
        Instant slotRevoked = slotCancelled.plus(RESERVATION_DURATION);
        Instant slotFree = slotRevoked.plus(RESERVATION_DURATION);

        UUID confirmedId = fixtures.confirmed(room, student.id(), slotConfirmed);
        UUID cancelledId = fixtures.cancelled(room, student.id(), slotCancelled);
        UUID revokedId = fixtures.revoked(room, staff.id(), slotRevoked, admin.id());

        // Désactivation via PATCH /api/admin/rooms/{id}
        mvc.perform(patch("/api/admin/rooms/{id}", room)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\": false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));

        assertThat(jdbc.queryForObject("SELECT is_active FROM rooms WHERE id = ?", Boolean.class, room)).isFalse();

        // Disparaît du catalogue actif et de la recherche filtrée
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/rooms")
                        .param("name", "Amphi")
                        .param("equipmentId", hdmi.toString())
                        .header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // Fiche conserve active=false et disponibilité retourne UNAVAILABLE
        mvc.perform(get("/api/rooms/{id}", room).header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));
        mvc.perform(get("/api/rooms/{id}/availability", room)
                        .param("startAt", slotFree.toString())
                        .header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("UNAVAILABLE"));

        // Toute nouvelle réservation refusée en 400
        mvc.perform(ReservationApiContract.create(staff.authorization(), room, slotFree))
                .andExpect(status().isBadRequest());

        // Réservations existantes (CONFIRMED, CANCELLED, REVOKED) strictement intactes en PostgreSQL
        assertThat(countTable("reservations")).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?", String.class, confirmedId))
                .isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForObject("SELECT cancelled_at FROM reservations WHERE id = ?", Instant.class, confirmedId))
                .isNull();
        assertThat(jdbc.queryForObject("SELECT revoked_at FROM reservations WHERE id = ?", Instant.class, confirmedId))
                .isNull();
        assertThat(jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?", String.class, cancelledId))
                .isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?", String.class, revokedId))
                .isEqualTo("REVOKED");

        // Réactivation via PATCH /api/admin/rooms/{id}
        mvc.perform(patch("/api/admin/rooms/{id}", room)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\": true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true));

        assertThat(jdbc.queryForObject("SELECT is_active FROM rooms WHERE id = ?", Boolean.class, room)).isTrue();

        // Réapparaît dans le catalogue et la recherche filtrée
        mvc.perform(get("/api/rooms")
                        .param("name", "Amphi")
                        .header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(room.toString()));

        // Disponibilité recalculée : OCCUPIED sur créneau confirmé, AVAILABLE sur créneau libre
        mvc.perform(get("/api/rooms/{id}/availability", room)
                        .param("startAt", slotConfirmed.toString())
                        .header(HttpHeaders.AUTHORIZATION, staff.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("OCCUPIED"));
        mvc.perform(get("/api/rooms/{id}/availability", room)
                        .param("startAt", slotFree.toString())
                        .header(HttpHeaders.AUTHORIZATION, staff.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        // La réservation existante bloque toujours son créneau (409), le créneau libre est réservable (201)
        mvc.perform(ReservationApiContract.create(staff.authorization(), room, slotConfirmed))
                .andExpect(status().isConflict());
        mvc.perform(ReservationApiContract.create(staff.authorization(), room, slotFree))
                .andExpect(status().isCreated());
    }

    private long countTable(String table) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
        return count == null ? 0 : count;
    }

    private long countRoomEquipments(UUID roomId) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM room_equipments WHERE room_id = ?", Long.class, roomId);
        return count == null ? 0 : count;
    }
}
