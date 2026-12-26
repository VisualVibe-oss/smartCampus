package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 23 (SC-197) : tests d'intégration PostgreSQL 17 réels pour {@code GET /api/admin/rooms}
 * (liste active/inactive, filtres combinables, équipements, tri déterministe, RBAC, non-régression
 * du catalogue utilisateur et cycle complet création -> désactivation -> liste inactives -> réactivation).
 */
class AdminRoomListingPostgresIT extends AbstractPostgresIT {

    private static final String PASSWORD = "AdminRoomsPg123!";

    private AuthenticatedAccount admin;
    private AuthenticatedAccount staff;
    private AuthenticatedAccount student;

    @BeforeEach
    void createAccounts() throws Exception {
        admin = authenticateNewUser("admin.roomlist@univ.test", "Admin Liste", "ADMIN", PASSWORD);
        staff = authenticateNewUser("staff.roomlist@univ.test", "Staff Liste", "STAFF", PASSWORD);
        student = authenticateNewUser("student.roomlist@univ.test", "Student Liste", "STUDENT", PASSWORD);
    }

    @Test
    void adminListsAndFiltersActiveAndInactiveRoomsWithEquipmentsOnPostgresql() throws Exception {
        UUID hdmi = fixtures.equipment("HDMI");
        UUID zoom = fixtures.equipment("Zoom");

        UUID activeWithEq = fixtures.room("A", "A101", "Labo IA", 30, true);
        fixtures.equip(activeWithEq, zoom);
        fixtures.equip(activeWithEq, hdmi);
        fixtures.room("A", "A102", "Salle Vide", 15, true);
        UUID inactiveWithEq = fixtures.room("A", "A999", "Labo IA Désactivé", 40, false);
        fixtures.equip(inactiveWithEq, hdmi);
        fixtures.room("B", "B201", "Amphi Inactif", 100, false);

        // Liste complète ADMIN triée building ASC, code ASC, id ASC
        mvc.perform(get("/api/admin/rooms").header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(4)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A102", "A999", "B201")))
                .andExpect(jsonPath("$[*].active", contains(true, true, false, false)))
                .andExpect(jsonPath("$[0].equipments[*].name", contains("HDMI", "Zoom")))
                .andExpect(jsonPath("$[1].equipments", hasSize(0)))
                .andExpect(jsonPath("$[2].equipments[*].name", contains("HDMI")));

        // Filtre active=false + building=a
        mvc.perform(get("/api/admin/rooms")
                        .param("active", "false")
                        .param("building", "a")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("A999"))
                .andExpect(jsonPath("$[0].active").value(false));

        // Filtre name partiel insensible à la casse
        mvc.perform(get("/api/admin/rooms")
                        .param("name", "labo")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A999")));

        // RBAC : anonyme 401, STUDENT/STAFF 403, paramètre invalide 400
        mvc.perform(get("/api/admin/rooms")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/rooms").header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/rooms").header(HttpHeaders.AUTHORIZATION, staff.authorization()))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/rooms")
                        .param("active", "not-a-boolean")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isBadRequest());

        // Non-régression catalogue utilisateur : même avec ?active=false, seules les salles actives sont retournées
        mvc.perform(get("/api/rooms")
                        .param("active", "false")
                        .header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A102")));
    }

    @Test
    void fullLifecycleCreateDeactivateRetrieveInactiveAndReactivateOnPostgresql() throws Exception {
        UUID projector = fixtures.equipment("Projecteur");

        // 1. Création administrative
        MvcResult created = mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "P501",
                                  "name": "Salle Parcours PG",
                                  "building": "P",
                                  "capacity": 28,
                                  "equipmentIds": ["%s"]
                                }
                                """.formatted(projector)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.active").value(true))
                .andReturn();
        String roomId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        // 2. Visible dans le catalogue utilisateur
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(roomId));

        // 3. Désactivation
        mvc.perform(patch("/api/admin/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\": false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));

        // 4. Disparition du catalogue utilisateur
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // 5. Présence dans GET /api/admin/rooms?active=false
        mvc.perform(get("/api/admin/rooms")
                        .param("active", "false")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(roomId))
                .andExpect(jsonPath("$[0].active").value(false))
                .andExpect(jsonPath("$[0].equipments[*].name", contains("Projecteur")));

        // 6. Réactivation
        mvc.perform(patch("/api/admin/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\": true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true));

        // 7. Réapparition dans le catalogue utilisateur
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(roomId));
    }
}
