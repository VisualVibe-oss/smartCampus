package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SC-194 — Validation PostgreSQL 17 de l'administration sécurisée des équipements (/api/equipment) :
 * RBAC, borne 255 caractères persistée (migration V10), normalisation des espaces, unicité sensible
 * à la casse (HDMI != hdmi), refus 409 sur équipement référencé par une salle et compatibilité SC-22.
 */
class EquipmentAdminPostgresIT extends AbstractPostgresIT {

    private static final String PASSWORD = "PostgresEquipAdmin123!";

    @Test
    void equipmentRbacAllowsAuthenticatedReadsAndRestrictsMutationsToAdminOnPostgres17() throws Exception {
        AuthenticatedAccount admin = authenticateNewUser("admin.eq.pg@univ.test", "Admin Eq", "ADMIN", PASSWORD);
        AuthenticatedAccount staff = authenticateNewUser("staff.eq.pg@univ.test", "Staff Eq", "STAFF", PASSWORD);
        AuthenticatedAccount student = authenticateNewUser("student.eq.pg@univ.test", "Student Eq", "STUDENT", PASSWORD);

        UUID existingId = fixtures.equipment("Projecteur");

        // Anonyme -> 401
        mvc.perform(get("/api/equipment")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/equipment/{id}", existingId)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/equipment").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Anon\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(put("/api/equipment/{id}", existingId)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Anon\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/equipment/{id}", existingId)).andExpect(status().isUnauthorized());

        // STUDENT et STAFF : lecture autorisée (200), mutations interdites (403) sans altération DB
        for (AuthenticatedAccount nonAdmin : new AuthenticatedAccount[]{student, staff}) {
            mvc.perform(get("/api/equipment").header(HttpHeaders.AUTHORIZATION, nonAdmin.authorization()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$", hasSize(1)));
            mvc.perform(get("/api/equipment/{id}", existingId).header(HttpHeaders.AUTHORIZATION, nonAdmin.authorization()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value("Projecteur"));
            mvc.perform(post("/api/equipment")
                            .header(HttpHeaders.AUTHORIZATION, nonAdmin.authorization())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"Refusé\"}"))
                    .andExpect(status().isForbidden());
            mvc.perform(put("/api/equipment/{id}", existingId)
                            .header(HttpHeaders.AUTHORIZATION, nonAdmin.authorization())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"Modifié\"}"))
                    .andExpect(status().isForbidden());
            mvc.perform(delete("/api/equipment/{id}", existingId)
                            .header(HttpHeaders.AUTHORIZATION, nonAdmin.authorization()))
                    .andExpect(status().isForbidden());
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM equipments", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT name FROM equipments WHERE id = ?", String.class, existingId))
                .isEqualTo("Projecteur");

        // ADMIN peut créer, modifier et supprimer
        MvcResult created = mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Tableau blanc\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String newId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        mvc.perform(put("/api/equipment/{id}", newId)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Tableau interactif\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Tableau interactif"));

        mvc.perform(delete("/api/equipment/{id}", newId)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isNoContent());
    }

    @Test
    void name255CharacterBoundaryWhitespaceNormalizationAndCaseSensitiveUniquenessWorkOnPostgres17() throws Exception {
        AuthenticatedAccount admin = authenticateNewUser("admin.len.pg@univ.test", "Admin Len", "ADMIN", PASSWORD);

        String max255 = "P".repeat(255);
        String over255 = "Q".repeat(256);

        // 255 caractères après trim persistés dans PostgreSQL VARCHAR(255) (V10)
        MvcResult created255 = mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"  " + max255 + "  \"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value(max255))
                .andReturn();
        String id255 = JsonPath.read(created255.getResponse().getContentAsString(), "$.id");
        assertThat(jdbc.queryForObject("SELECT name FROM equipments WHERE id = ?", String.class, UUID.fromString(id255)))
                .isEqualTo(max255);

        // 256 caractères et vide -> 400 sans modification DB
        mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + over255 + "\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"   \"}"))
                .andExpect(status().isBadRequest());

        // HDMI et hdmi coexistent ; doublons avec espaces -> 409 sans modification DB
        String hdmiUpperId = JsonPath.read(mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"  HDMI  \"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("HDMI"))
                .andReturn().getResponse().getContentAsString(), "$.id");

        String hdmiLowerId = JsonPath.read(mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"  hdmi  \"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("hdmi"))
                .andReturn().getResponse().getContentAsString(), "$.id");

        mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\" HDMI \"}"))
                .andExpect(status().isConflict());
        mvc.perform(put("/api/equipment/{id}", hdmiLowerId)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"  HDMI  \"}"))
                .andExpect(status().isConflict());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM equipments", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT name FROM equipments WHERE id = ?",
                String.class, UUID.fromString(hdmiUpperId))).isEqualTo("HDMI");
        assertThat(jdbc.queryForObject("SELECT name FROM equipments WHERE id = ?",
                String.class, UUID.fromString(hdmiLowerId))).isEqualTo("hdmi");
    }

    @Test
    void deleteAttachedEquipmentReturns409AndCataloguePreservesDeterministicEquipmentSummaryOrderOnPostgres17()
            throws Exception {
        AuthenticatedAccount admin = authenticateNewUser("admin.cat.pg@univ.test", "Admin Cat", "ADMIN", PASSWORD);
        AuthenticatedAccount student = authenticateNewUser("student.cat.pg@univ.test", "Student Cat", "STUDENT", PASSWORD);

        UUID zoomId = fixtures.equipment("Zoom");
        UUID lowerHdmiId = fixtures.equipment("hdmi");
        UUID upperHdmiId = fixtures.equipment("HDMI");
        UUID audioId = fixtures.equipment("Audio");
        UUID roomId = fixtures.room("Sciences", "P101", 35, true);
        fixtures.equip(roomId, zoomId);
        fixtures.equip(roomId, lowerHdmiId);
        fixtures.equip(roomId, upperHdmiId);
        fixtures.equip(roomId, audioId);

        // Suppression d'un équipement lié -> 409 sans modification DB
        mvc.perform(delete("/api/equipment/{id}", upperHdmiId)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message")
                        .value("Cet équipement est encore associé à une salle."));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM equipments WHERE id = ?",
                Integer.class, upperHdmiId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_equipments WHERE equipment_id = ?",
                Integer.class, upperHdmiId)).isEqualTo(1);

        // Catalogue SC-22 : ordre déterministe préservé
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].equipment", hasSize(4)))
                .andExpect(jsonPath("$[0].equipment[0].name").value("Audio"))
                .andExpect(jsonPath("$[0].equipment[1].name").value("HDMI"))
                .andExpect(jsonPath("$[0].equipment[2].name").value("hdmi"))
                .andExpect(jsonPath("$[0].equipment[3].name").value("Zoom"));

        // Renommage -> immédiatement visible et retrié dans EquipmentSummary
        mvc.perform(put("/api/equipment/{id}", zoomId)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Adaptateur\"}"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, student.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].equipment[0].name").value("Adaptateur"))
                .andExpect(jsonPath("$[0].equipment[1].name").value("Audio"))
                .andExpect(jsonPath("$[0].equipment[2].name").value("HDMI"))
                .andExpect(jsonPath("$[0].equipment[3].name").value("hdmi"));

        // Détachement puis suppression -> 204
        jdbc.update("DELETE FROM room_equipments WHERE room_id = ? AND equipment_id = ?", roomId, zoomId);
        mvc.perform(delete("/api/equipment/{id}", zoomId)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM equipments WHERE id = ?",
                Integer.class, zoomId)).isZero();
    }
}
