package com.example.demo;

import com.example.demo.entity.Role;
import com.example.demo.entity.User;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import com.jayway.jsonpath.JsonPath;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 23 (SC-197) : consultation administrative de toutes les salles (actives et inactives),
 * filtres combinables ({@code active}, {@code name}, {@code building}), équipements préservés sans
 * doublon ni N+1, tri déterministe, RBAC strict, non-régression du catalogue utilisateur et
 * scénario complet création -> désactivation -> consultation inactives -> réactivation.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-admin-room-listing-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.properties.hibernate.generate_statistics=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminRoomListingTests {

    private static final String PASSWORD = "AdminRoomsSecret123!";

    @Autowired MockMvc mvc;
    @Autowired RoomRepository roomRepository;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired ReservationRepository reservationRepository;
    @Autowired UserRepository userRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired EntityManagerFactory entityManagerFactory;

    private SecurityTestSupport security;
    private String adminAuth;
    private String staffAuth;
    private String studentAuth;

    private String projectorId;
    private String hdmiId;
    private String microId;

    @BeforeEach
    void setUp() throws Exception {
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        authSessionRepository.deleteAll();
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();
        userRepository.deleteAll();

        adminAuth = security.seedAndAuthenticate("admin.rooms@univ.test", PASSWORD, Role.ADMIN);
        staffAuth = security.seedAndAuthenticate("staff.rooms@univ.test", PASSWORD, Role.STAFF);
        studentAuth = security.seedAndAuthenticate("student.rooms@univ.test", PASSWORD, Role.STUDENT);

        projectorId = security.createEquipmentAsAdmin(adminAuth, "Projecteur");
        hdmiId = security.createEquipmentAsAdmin(adminAuth, "HDMI");
        microId = security.createEquipmentAsAdmin(adminAuth, "Micro");

        // Jeu de salles actives et inactives, avec 0 ou plusieurs équipements, et caractères spéciaux LIKE
        security.createRoomAsAdmin(adminAuth, "B201", "Labo Chimie 100%", "B", 30, true, projectorId, hdmiId);
        security.createRoomAsAdmin(adminAuth, "A102", "Salle_TP_Vide", "A", 15, true);
        security.createRoomAsAdmin(adminAuth, "A101", "Labo IA", "A", 40, true, projectorId, microId, hdmiId);
        security.createRoomAsAdmin(adminAuth, "A999", "Labo IA Inactif", "A", 50, false, projectorId, hdmiId);
        security.createRoomAsAdmin(adminAuth, "B999", "Amphi Fermé", "B", 120, false);
    }

    @Test
    void adminListsAllActiveAndInactiveRoomsWithDeterministicSortAndEquipmentsWithoutDuplicates()
            throws Exception {
        mvc.perform(get("/api/admin/rooms").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(5)))
                // Tri déterministe : building ASC, code ASC, id ASC
                .andExpect(jsonPath("$[*].code", contains("A101", "A102", "A999", "B201", "B999")))
                .andExpect(jsonPath("$[*].active", contains(true, true, false, true, false)))
                // Salle avec plusieurs équipements : triés et sans doublon
                .andExpect(jsonPath("$[0].equipmentIds", hasSize(3)))
                .andExpect(jsonPath("$[0].equipments[*].name", contains("HDMI", "Micro", "Projecteur")))
                // Salle active sans équipement
                .andExpect(jsonPath("$[1].equipmentIds", hasSize(0)))
                .andExpect(jsonPath("$[1].equipments", hasSize(0)))
                // Salle inactive avec équipements
                .andExpect(jsonPath("$[2].active").value(false))
                .andExpect(jsonPath("$[2].equipmentIds", hasSize(2)))
                .andExpect(jsonPath("$[2].equipments[*].name", contains("HDMI", "Projecteur")))
                // Salle inactive sans équipement
                .andExpect(jsonPath("$[4].active").value(false))
                .andExpect(jsonPath("$[4].equipmentIds", hasSize(0)))
                .andExpect(jsonPath("$[4].equipments", hasSize(0)));

        // HEAD autorisé pour ADMIN
        mvc.perform(head("/api/admin/rooms").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk());
    }

    @Test
    void filtersByActiveNameBuildingAndCombinationsWorkInDatabase() throws Exception {
        // active=true uniquement
        mvc.perform(get("/api/admin/rooms")
                        .param("active", "true")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A102", "B201")));

        // active=false uniquement
        mvc.perform(get("/api/admin/rooms")
                        .param("active", "false")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[*].code", contains("A999", "B999")));

        // active=false & building=a (insensible à la casse, exact)
        mvc.perform(get("/api/admin/rooms")
                        .param("active", "false")
                        .param("building", "  a ")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("A999"))
                .andExpect(jsonPath("$[0].active").value(false));

        // name partiel insensible à la casse (inclut actives ET inactives)
        mvc.perform(get("/api/admin/rooms")
                        .param("name", "LAB")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A999", "B201")));

        // Échappement littéral des jokers LIKE '%' et '_'
        mvc.perform(get("/api/admin/rooms")
                        .param("name", "100%")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("B201"));

        mvc.perform(get("/api/admin/rooms")
                        .param("name", "_TP_")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("A102"));

        // Combinaison des 3 filtres (active + name + building)
        mvc.perform(get("/api/admin/rooms")
                        .param("active", "false")
                        .param("name", "ia")
                        .param("building", "A")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("A999"));

        // Aucun résultat -> 200 avec []
        mvc.perform(get("/api/admin/rooms")
                        .param("active", "false")
                        .param("building", "Z")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$", hasSize(0)));

        // Paramètres texte blancs traités comme absents
        mvc.perform(get("/api/admin/rooms")
                        .param("name", "   ")
                        .param("building", "")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(5)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"oui", "invalid", "123"})
    void invalidActiveParameterReturns400(String invalidBoolean) throws Exception {
        mvc.perform(get("/api/admin/rooms")
                        .param("active", invalidBoolean)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.path").value("/api/admin/rooms"));
    }

    @Test
    void overlongTextFiltersReturn400() throws Exception {
        String tooLong = "x".repeat(121);
        mvc.perform(get("/api/admin/rooms")
                        .param("name", tooLong)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        mvc.perform(get("/api/admin/rooms")
                        .param("building", tooLong)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void anonymousStudentStaffAndDisabledAdminAreRejectedAndUserCatalogueNeverExposesInactiveRooms()
            throws Exception {
        // Anonyme -> 401 (même avec paramètre invalide)
        mvc.perform(get("/api/admin/rooms"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.path").value("/api/admin/rooms"));
        mvc.perform(get("/api/admin/rooms").param("active", "invalid"))
                .andExpect(status().isUnauthorized());

        // STUDENT et STAFF -> 403
        mvc.perform(get("/api/admin/rooms").header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
        mvc.perform(get("/api/admin/rooms")
                        .param("active", "false")
                        .header(HttpHeaders.AUTHORIZATION, staffAuth))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        // ADMIN désactivé -> 403
        User disabledAdmin = security.seedUser("disabled.admin.rooms@univ.test", PASSWORD, Role.ADMIN);
        String disabledAdminAuth = security.bearerHeader(disabledAdmin.getEmail(), PASSWORD);
        disabledAdmin.setActive(false);
        userRepository.saveAndFlush(disabledAdmin);
        mvc.perform(get("/api/admin/rooms").header(HttpHeaders.AUTHORIZATION, disabledAdminAuth))
                .andExpect(status().isForbidden());

        // Non-régression critique : GET /api/rooms ignore tout paramètre active=false et ne retourne que les actives
        mvc.perform(get("/api/rooms")
                        .param("active", "false")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A102", "B201")))
                .andExpect(jsonPath("$[?(@.code == 'A999')]").isEmpty())
                .andExpect(jsonPath("$[?(@.code == 'B999')]").isEmpty());
    }

    @Test
    void fullAdminLifecycleCreateDeactivateFindInactiveReactivateRestoresCatalogue() throws Exception {
        // 1. Création administrative d'une salle
        MvcResult created = mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "C301",
                                  "name": "Salle Cycle Complet",
                                  "building": "C",
                                  "capacity": 35,
                                  "equipmentIds": ["%s", "%s"]
                                }
                                """.formatted(projectorId, hdmiId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.active").value(true))
                .andReturn();
        String roomId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        // 2. Vérification dans le catalogue utilisateur
        mvc.perform(get("/api/rooms")
                        .param("name", "Cycle Complet")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(roomId));

        // 3. Désactivation
        mvc.perform(patch("/api/admin/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\": false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));

        // 4. Disparition du catalogue utilisateur
        mvc.perform(get("/api/rooms")
                        .param("name", "Cycle Complet")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // 5. Présence dans GET /api/admin/rooms?active=false
        mvc.perform(get("/api/admin/rooms")
                        .param("active", "false")
                        .param("building", "C")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(roomId))
                .andExpect(jsonPath("$[0].active").value(false))
                .andExpect(jsonPath("$[0].equipments[*].name", contains("HDMI", "Projecteur")));

        // 6. Réactivation
        mvc.perform(patch("/api/admin/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\": true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true));

        // 7. Réapparition dans le catalogue utilisateur
        mvc.perform(get("/api/rooms")
                        .param("name", "Cycle Complet")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(roomId));
    }

    @Test
    void sqlStatementCountRemainsConstantAcrossDatasetSizesNoNPlusOne() throws Exception {
        long smallCount = measureAdminRoomsSqlCount(5);

        for (int i = 0; i < 10; i++) {
            security.createRoomAsAdmin(
                    adminAuth,
                    "D" + (100 + i),
                    "Salle Volume " + i,
                    "D",
                    20 + i,
                    i % 2 == 0,
                    projectorId,
                    hdmiId);
        }

        long largeCount = measureAdminRoomsSqlCount(15);

        assertThat(smallCount).isLessThanOrEqualTo(3);
        assertThat(largeCount).isEqualTo(smallCount);
    }

    private long measureAdminRoomsSqlCount(int expectedSize) throws Exception {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();

        mvc.perform(get("/api/admin/rooms").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(expectedSize)));

        return statistics.getPrepareStatementCount();
    }
}
