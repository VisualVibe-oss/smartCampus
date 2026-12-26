package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 21 (SC-40, SC-120, SC-122) : tests d'intégration PostgreSQL 17 réels
 * pour l'administration des salles (création administrative, contraintes SQL et RBAC).
 */
class RoomAdminPostgresIT extends AbstractPostgresIT {

    private static final String PASSWORD = "RoomAdminPg123!";
    private static final UUID UNKNOWN_EQUIPMENT_ID = UUID.fromString("00000000-0000-0000-0000-000000000099");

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
                                """.formatted(eq, UNKNOWN_EQUIPMENT_ID)))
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

    private long countTable(String table) {
        Long count = jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
        return count == null ? 0 : count;
    }
}
