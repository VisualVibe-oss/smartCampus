package com.example.demo.postgres;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 19 (SC-24, SC-84, SC-86) : recherche et filtrage combinable sur PostgreSQL 17 réel
 * (Flyway V1–V10, JPA Criteria, EXISTS corrélé, EntityGraph multi-équipements, tri déterministe).
 */
class RoomSearchPostgresIT extends AbstractPostgresIT {

    private static final String PASSWORD = "SearchPgPassword123!";

    private AuthenticatedAccount student;
    private AuthenticatedAccount staff;
    private AuthenticatedAccount admin;

    private UUID projector;
    private UUID hdmi;
    private UUID micro;
    private UUID whiteboard;

    @BeforeEach
    void createSearchFixtures() throws Exception {
        student = authenticateNewUser("student.search@univ.test", "Student Search", "STUDENT", PASSWORD);
        staff = authenticateNewUser("staff.search@univ.test", "Staff Search", "STAFF", PASSWORD);
        admin = authenticateNewUser("admin.search@univ.test", "Admin Search", "ADMIN", PASSWORD);

        projector = fixtures.equipment("Projecteur");
        hdmi = fixtures.equipment("HDMI");
        micro = fixtures.equipment("Micro");
        whiteboard = fixtures.equipment("Tableau blanc");

        UUID a101 = fixtures.room("A", "A101", "Labo IA", 30, true);
        fixtures.equip(a101, projector);
        fixtures.equip(a101, hdmi);
        fixtures.equip(a101, micro);

        UUID a102 = fixtures.room("A", "A102", "Laboratoire Réseaux", 20, true);
        fixtures.equip(a102, hdmi);

        UUID a103 = fixtures.room("A", "A103", "Amphi Principal", 120, true);
        fixtures.equip(a103, projector);
        fixtures.equip(a103, micro);

        UUID b201 = fixtures.room("B", "B201", "Labo Chimie 100%", 30, true);
        fixtures.equip(b201, projector);
        fixtures.equip(b201, whiteboard);

        fixtures.room("B", "B202", "Salle_TP_Bio", 15, true);

        UUID inactive = fixtures.room("A", "A999", "Labo IA Fermé", 50, false);
        fixtures.equip(inactive, projector);
        fixtures.equip(inactive, hdmi);
        fixtures.equip(inactive, micro);
    }

    @Test
    void individualFiltersWorkDirectlyInPostgresql() throws Exception {
        mvc.perform(get("/api/rooms").param("name", "LAB").header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A102", "B201")));

        mvc.perform(get("/api/rooms").param("building", "a").header(HttpHeaders.AUTHORIZATION, staff.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A102", "A103")));

        mvc.perform(get("/api/rooms").param("minCapacity", "30").header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A103", "B201")));

        mvc.perform(get("/api/rooms").param("equipmentId", hdmi.toString())
                        .header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A102")))
                // Tous les équipements de A101 sont préservés dans l'ordre déterministe sans doublon
                .andExpect(jsonPath("$[0].equipment", hasSize(3)))
                .andExpect(jsonPath("$[0].equipment[*].name", contains("HDMI", "Micro", "Projecteur")));
    }

    @Test
    void combinedAndAllFiltersRespectAndLogicAndExcludeInactiveRooms() throws Exception {
        mvc.perform(get("/api/rooms")
                        .param("name", "ia")
                        .param("building", "A")
                        .param("minCapacity", "30")
                        .param("equipmentId", micro.toString())
                        .header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("A101"))
                .andExpect(jsonPath("$[0].equipment", hasSize(3)))
                .andExpect(jsonPath("$[0].equipment[*].name", contains("HDMI", "Micro", "Projecteur")));

        // Échappement SQL LIKE sur PostgreSQL 17 ('%' et '_' littéraux)
        mvc.perform(get("/api/rooms").param("name", "100%")
                        .header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("B201"));

        mvc.perform(get("/api/rooms").param("name", "_TP_")
                        .header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("B202"));
    }

    @Test
    void emptyResultsInvalidParamsAndAnonymousAccessFollowApiContract() throws Exception {
        mvc.perform(get("/api/rooms")
                        .param("name", "Fermé")
                        .header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        mvc.perform(get("/api/rooms")
                        .param("minCapacity", "0")
                        .header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/rooms")
                        .param("equipmentId", "invalide")
                        .header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/rooms").param("name", "lab"))
                .andExpect(status().isUnauthorized());
    }
}
