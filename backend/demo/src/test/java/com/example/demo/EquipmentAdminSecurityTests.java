package com.example.demo;

import com.example.demo.entity.Role;
import com.example.demo.entity.User;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.LoginAttemptRepository;
import com.example.demo.repository.RefreshTokenFamilyRepository;
import com.example.demo.repository.RefreshTokenRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SC-194 — Administration sécurisée des équipements (/api/equipment) :
 * RBAC (lecture authentifiée, mutations ADMIN), validation stricte 1..255 caractères,
 * normalisation cohérente des espaces, unicité sensible à la casse (HDMI vs hdmi),
 * refus 409 lors de la suppression d'un équipement lié à une salle et compatibilité SC-22 / SC-83.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-equipment-admin-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EquipmentAdminSecurityTests {

    private static final String PASSWORD = "SecretPassword123!";

    @Autowired MockMvc mvc;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired RoomRepository roomRepository;
    @Autowired ReservationRepository reservationRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired RefreshTokenFamilyRepository familyRepository;
    @Autowired RefreshTokenRepository refreshTokenRepository;
    @Autowired LoginAttemptRepository loginAttemptRepository;
    @Autowired UserRepository userRepository;
    @Autowired PasswordEncoder passwordEncoder;

    private SecurityTestSupport security;
    private String adminAuth;
    private String staffAuth;
    private String studentAuth;

    @BeforeEach
    void setUp() throws Exception {
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        refreshTokenRepository.deleteAll();
        familyRepository.deleteAll();
        authSessionRepository.deleteAll();
        loginAttemptRepository.deleteAll();
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();
        userRepository.deleteAll();

        User admin = security.seedUser("admin.eq@smartcampus.test", PASSWORD, "Admin Eq", Role.ADMIN, true);
        User staff = security.seedUser("staff.eq@smartcampus.test", PASSWORD, "Staff Eq", Role.STAFF, true);
        User student = security.seedUser("student.eq@smartcampus.test", PASSWORD, "Student Eq", Role.STUDENT, true);

        adminAuth = security.bearerHeader(admin.getEmail(), PASSWORD);
        staffAuth = security.bearerHeader(staff.getEmail(), PASSWORD);
        studentAuth = security.bearerHeader(student.getEmail(), PASSWORD);
    }

    @Test
    void nameValidationEnforcesRequiredAnd255CharacterBoundaryWithWhitespaceNormalization() throws Exception {
        String exact255 = "E".repeat(255);
        String exact255Updated = "U".repeat(255);
        String over255 = "X".repeat(256);

        // Création avec exactement 255 caractères après normalisation des espaces -> 201 Created
        MvcResult created = mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"  " + exact255 + "  \"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value(exact255))
                .andReturn();
        String id = JsonPath.read(created.getResponse().getContentAsString(), "$.id");
        assertThat(created.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/api/equipment/" + id);

        // Mise à jour avec exactement 255 caractères -> 200 OK
        mvc.perform(put("/api/equipment/{id}", id)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\" " + exact255Updated + " \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value(exact255Updated));

        long countBeforeInvalid = equipmentRepository.count();

        // Entrées invalides en création -> 400 sans modification en base
        for (String invalidPayload : new String[]{
                "{}",
                "{\"name\":null}",
                "{\"name\":\"\"}",
                "{\"name\":\"     \"}",
                "{\"name\":\"\\t\\n\"}",
                "{\"name\":\"" + over255 + "\"}",
                "{\"id\":\"" + UUID.randomUUID() + "\",\"name\":\"Valide\"}"
        }) {
            mvc.perform(post("/api/equipment")
                            .header(HttpHeaders.AUTHORIZATION, adminAuth)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(invalidPayload))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value(400));
        }

        // Entrées invalides en mise à jour -> 400 sans modification en base
        for (String invalidPayload : new String[]{
                "{\"name\":\"\"}",
                "{\"name\":\"   \"}",
                "{\"name\":\"" + over255 + "\"}",
                "{\"id\":\"" + id + "\",\"name\":\"Valide\"}"
        }) {
            mvc.perform(put("/api/equipment/{id}", id)
                            .header(HttpHeaders.AUTHORIZATION, adminAuth)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(invalidPayload))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value(400));
        }

        mvc.perform(get("/api/equipment/not-a-uuid").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest());

        assertThat(equipmentRepository.count()).isEqualTo(countBeforeInvalid);
        assertThat(equipmentRepository.findById(UUID.fromString(id)).orElseThrow().getName())
                .isEqualTo(exact255Updated);
    }

    @Test
    void uniquenessEnforcesTrimmedNormalizationWhilePreservingHdmiCaseDistinction() throws Exception {
        // Création avec espaces en bordure -> normalisé en "HDMI"
        String upperHdmiId = JsonPath.read(mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"  HDMI  \"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("HDMI"))
                .andReturn().getResponse().getContentAsString(), "$.id");

        // "hdmi" (casse différente) coexiste avec "HDMI" (SC-83 préservé)
        String lowerHdmiId = JsonPath.read(mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"  hdmi  \"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("hdmi"))
                .andReturn().getResponse().getContentAsString(), "$.id");

        // Doublons après normalisation des espaces -> 409 sans modification DB
        mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"HDMI\"}"))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"   HDMI   \"}"))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\" hdmi \"}"))
                .andExpect(status().isConflict());
        assertThat(equipmentRepository.count()).isEqualTo(2);

        // Conflit en mise à jour vers un nom existant avec espaces -> 409 sans modification DB
        mvc.perform(put("/api/equipment/{id}", lowerHdmiId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"  HDMI  \"}"))
                .andExpect(status().isConflict());
        assertThat(equipmentRepository.findById(UUID.fromString(lowerHdmiId)).orElseThrow().getName())
                .isEqualTo("hdmi");

        // Mise à jour idempotente sur son propre nom avec espaces -> 200 OK
        mvc.perform(put("/api/equipment/{id}", upperHdmiId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"  HDMI  \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("HDMI"));
    }

    @Test
    void deleteRejectsEquipmentAttachedToRoomWith409AndCatalogueReflectsDeterministicOrderAndRenames() throws Exception {
        String zoomId = security.createEquipmentAsAdmin(adminAuth, "Zoom");
        String lowerHdmiId = security.createEquipmentAsAdmin(adminAuth, "hdmi");
        String upperHdmiId = security.createEquipmentAsAdmin(adminAuth, "HDMI");
        String audioId = security.createEquipmentAsAdmin(adminAuth, "Audio");

        String roomId = security.createRoomAsAdmin(
                adminAuth, "E101", "Salle E101", "Sciences", 30, true, zoomId, lowerHdmiId, upperHdmiId, audioId);

        // Suppression d'un équipement attaché -> 409 Conflict sans altérer la base ni la salle
        mvc.perform(delete("/api/equipment/{id}", upperHdmiId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message")
                        .value("Cet équipement est encore associé à une salle."));
        assertThat(equipmentRepository.existsById(UUID.fromString(upperHdmiId))).isTrue();

        // Compatibilité EquipmentSummary + tri déterministe SC-22 / SC-83
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].equipment", hasSize(4)))
                .andExpect(jsonPath("$[0].equipment[0].id").value(audioId))
                .andExpect(jsonPath("$[0].equipment[0].name").value("Audio"))
                .andExpect(jsonPath("$[0].equipment[1].id").value(upperHdmiId))
                .andExpect(jsonPath("$[0].equipment[1].name").value("HDMI"))
                .andExpect(jsonPath("$[0].equipment[2].id").value(lowerHdmiId))
                .andExpect(jsonPath("$[0].equipment[2].name").value("hdmi"))
                .andExpect(jsonPath("$[0].equipment[3].id").value(zoomId))
                .andExpect(jsonPath("$[0].equipment[3].name").value("Zoom"));

        // Renommage d'un équipement attaché -> répercuté dans EquipmentSummary et retrié déterministement
        mvc.perform(put("/api/equipment/{id}", zoomId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"  Adaptateur  \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Adaptateur"));

        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, staffAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].equipment[0].name").value("Adaptateur"))
                .andExpect(jsonPath("$[0].equipment[1].name").value("Audio"))
                .andExpect(jsonPath("$[0].equipment[2].name").value("HDMI"))
                .andExpect(jsonPath("$[0].equipment[3].name").value("hdmi"));

        // Détachement de l'équipement puis suppression autorisée -> 204 No Content
        mvc.perform(put("/api/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"E101","name":"Salle E101","building":"Sciences","capacity":30,
                                 "active":true,"equipmentIds":["%s","%s","%s"]}
                                """.formatted(audioId, upperHdmiId, lowerHdmiId)))
                .andExpect(status().isOk());

        mvc.perform(delete("/api/equipment/{id}", zoomId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isNoContent());
        assertThat(equipmentRepository.existsById(UUID.fromString(zoomId))).isFalse();
    }

    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"STUDENT", "STAFF"})
    void authenticatedNonAdminCanReadEquipmentButCannotMutateWithoutModifyingDb(Role role) throws Exception {
        String eqId = security.createEquipmentAsAdmin(adminAuth, "Micro HF");
        String callerAuth = role == Role.STUDENT ? studentAuth : staffAuth;

        mvc.perform(get("/api/equipment").header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)));
        mvc.perform(head("/api/equipment").header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isOk());
        mvc.perform(get("/api/equipment/{id}", eqId).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Micro HF"));

        mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, callerAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Refusé\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/equipment/{id}", eqId)
                        .header(HttpHeaders.AUTHORIZATION, callerAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Modifié\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/equipment/{id}", eqId)
                        .header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden());

        assertThat(equipmentRepository.count()).isEqualTo(1);
        assertThat(equipmentRepository.findById(UUID.fromString(eqId)).orElseThrow().getName())
                .isEqualTo("Micro HF");
    }
}
