package com.example.demo;

import com.example.demo.entity.Role;
import com.example.demo.entity.User;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import jakarta.persistence.EntityManagerFactory;
import java.util.UUID;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 19 (SC-24, SC-84, SC-86) : recherche et filtrage combinable du catalogue des salles
 * (nom partiel insensible à la casse, bâtiment, capacité minimale inclusive, équipement,
 * logique AND, conservation de tous les équipements sans doublon ni N+1, validation 400 et RBAC).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-room-search-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.properties.hibernate.generate_statistics=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RoomSearchTests {

    private static final String PASSWORD = "SearchSecret123!";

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
    private String whiteboardId;

    @BeforeEach
    void setUp() throws Exception {
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        authSessionRepository.deleteAll();
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();
        userRepository.deleteAll();

        adminAuth = security.seedAndAuthenticate("admin-search@univ.test", PASSWORD, Role.ADMIN);
        staffAuth = security.seedAndAuthenticate("staff-search@univ.test", PASSWORD, Role.STAFF);
        studentAuth = security.seedAndAuthenticate("student-search@univ.test", PASSWORD, Role.STUDENT);

        projectorId = security.createEquipmentAsAdmin(adminAuth, "Projecteur");
        hdmiId = security.createEquipmentAsAdmin(adminAuth, "HDMI");
        microId = security.createEquipmentAsAdmin(adminAuth, "Micro");
        whiteboardId = security.createEquipmentAsAdmin(adminAuth, "Tableau blanc");

        // Jeu de salles varié (multi-bâtiments, capacités, équipements multiples, salle inactive)
        security.createRoomAsAdmin(adminAuth, "A101", "Labo IA", "A", 30, true, projectorId, hdmiId, microId);
        security.createRoomAsAdmin(adminAuth, "A102", "Laboratoire Réseaux", "A", 20, true, hdmiId);
        security.createRoomAsAdmin(adminAuth, "A103", "Amphi Principal", "A", 120, true, projectorId, microId);
        security.createRoomAsAdmin(adminAuth, "B201", "Labo Chimie 100%", "B", 30, true, projectorId, whiteboardId);
        security.createRoomAsAdmin(adminAuth, "B202", "Salle_TP_Bio", "B", 15, true);
        security.createRoomAsAdmin(adminAuth, "A999", "Labo IA Fermé", "A", 50, false, projectorId, hdmiId, microId);
    }

    @Test
    void noFiltersPreservesCompleteActiveCatalogueAndDeterministicOrder() throws Exception {
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(5)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A102", "A103", "B201", "B202")))
                .andExpect(jsonPath("$[?(@.code == 'A999')]").isEmpty())
                .andExpect(jsonPath("$[0].active").doesNotExist())
                .andExpect(jsonPath("$[0].equipmentIds").doesNotExist());

        // Paramètres texte vides ou blancs traités comme absents
        mvc.perform(get("/api/rooms")
                        .param("name", "   ")
                        .param("building", "")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(5)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A102", "A103", "B201", "B202")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"lab", "LAB", "LaB", "  labo  "})
    void filterByNameIsPartialAndCaseInsensitive(String query) throws Exception {
        mvc.perform(get("/api/rooms")
                        .param("name", query)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A102", "B201")));
    }

    @Test
    void filterByNameEscapesLikeWildcardsLiterally() throws Exception {
        // '%' ne doit pas tout matcher mais uniquement "Labo Chimie 100%"
        mvc.perform(get("/api/rooms")
                        .param("name", "100%")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("B201"));

        // '_' ne doit pas servir de joker mono-caractère mais matcher littéralement "Salle_TP_Bio"
        mvc.perform(get("/api/rooms")
                        .param("name", "_TP_")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("B202"));

        // Un seul '%' ne matche que la salle contenant littéralement '%'
        mvc.perform(get("/api/rooms")
                        .param("name", "%")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("B201"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"A", "a", "  a  "})
    void filterByBuildingMatchesExactBuildingCaseInsensitively(String building) throws Exception {
        mvc.perform(get("/api/rooms")
                        .param("building", building)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A102", "A103")));
    }

    @Test
    void filterByMinCapacityIsInclusiveAndExcludesInactiveRooms() throws Exception {
        // Capacité exactement égale au minimum (30) doit être incluse (A101=30, A103=120, B201=30) ; A999=50 inactive exclue
        mvc.perform(get("/api/rooms")
                        .param("minCapacity", "30")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A103", "B201")));

        // 31 exclut les salles de capacité 30
        mvc.perform(get("/api/rooms")
                        .param("minCapacity", "31")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("A103"));
    }

    @Test
    void filterByEquipmentPreservesAllRoomEquipmentWithoutDuplicatesOrNPlusOne() throws Exception {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();

        // Filtre sur un seul équipement (HDMI) : A101 doit revenir UNE SEULE FOIS avec TOUS ses 3 équipements triés
        mvc.perform(get("/api/rooms")
                        .param("equipmentId", hdmiId)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A102")))
                .andExpect(jsonPath("$[0].equipment", hasSize(3)))
                .andExpect(jsonPath("$[0].equipment[*].name", contains("HDMI", "Micro", "Projecteur")))
                .andExpect(jsonPath("$[1].equipment", hasSize(1)))
                .andExpect(jsonPath("$[1].equipment[0].name").value("HDMI"));

        // Vérifie l'absence de requêtes N+1 : 1 requête d'auth session + 1 seule requête SQL pour rooms+equipment
        assertThat(statistics.getPrepareStatementCount()).isLessThanOrEqualTo(3);
    }

    @Test
    void combiningMultipleAndAllFiltersAppliesStrictAndLogic() throws Exception {
        // building + minCapacity
        mvc.perform(get("/api/rooms")
                        .param("building", "A")
                        .param("minCapacity", "30")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A103")));

        // name + equipmentId
        mvc.perform(get("/api/rooms")
                        .param("name", "lab")
                        .param("equipmentId", projectorId)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[*].code", contains("A101", "B201")))
                .andExpect(jsonPath("$[0].equipment", hasSize(3)))
                .andExpect(jsonPath("$[1].equipment", hasSize(2)));

        // Tous les 4 filtres simultanément : seule A101 active correspond (A999 inactive est exclue)
        mvc.perform(get("/api/rooms")
                        .param("name", "IA")
                        .param("building", "a")
                        .param("minCapacity", "30")
                        .param("equipmentId", microId)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("A101"))
                .andExpect(jsonPath("$[0].capacity").value(30))
                .andExpect(jsonPath("$[0].equipment", hasSize(3)))
                .andExpect(jsonPath("$[0].equipment[*].name", contains("HDMI", "Micro", "Projecteur")));
    }

    @Test
    void noMatchingRoomReturns200WithEmptyArray() throws Exception {
        mvc.perform(get("/api/rooms")
                        .param("name", "Inexistante")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$", hasSize(0)));

        // Combinaison contradictoire
        mvc.perform(get("/api/rooms")
                        .param("building", "B")
                        .param("equipmentId", hdmiId)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // UUID d'équipement inconnu -> tableau vide 200
        mvc.perform(get("/api/rooms")
                        .param("equipmentId", UUID.randomUUID().toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // Salle inactive seule correspondante -> tableau vide 200
        mvc.perform(get("/api/rooms")
                        .param("name", "Fermé")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void invalidParametersReturn400WithStructuredApiError() throws Exception {
        mvc.perform(get("/api/rooms")
                        .param("minCapacity", "0")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.path").value("/api/rooms"));

        mvc.perform(get("/api/rooms")
                        .param("minCapacity", "-5")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        mvc.perform(get("/api/rooms")
                        .param("minCapacity", "trente")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        mvc.perform(get("/api/rooms")
                        .param("equipmentId", "not-a-uuid")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        String tooLong = "x".repeat(121);
        mvc.perform(get("/api/rooms")
                        .param("name", tooLong)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        mvc.perform(get("/api/rooms")
                        .param("building", tooLong)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void anonymousAndDisabledUsersAreRejectedEvenWithQueryParameters() throws Exception {
        mvc.perform(get("/api/rooms")
                        .param("name", "lab")
                        .param("minCapacity", "30"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));

        mvc.perform(get("/api/rooms")
                        .param("minCapacity", "invalid"))
                .andExpect(status().isUnauthorized());

        User disabled = security.seedUser("disabled-search@univ.test", PASSWORD, Role.STUDENT);
        String disabledAuth = security.bearerHeader(disabled.getEmail(), PASSWORD);
        disabled.setActive(false);
        userRepository.saveAndFlush(disabled);

        mvc.perform(get("/api/rooms")
                        .param("name", "lab")
                        .header(HttpHeaders.AUTHORIZATION, disabledAuth))
                .andExpect(status().isForbidden());
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    void allAuthenticatedRolesCanSearchRooms(Role role) throws Exception {
        String auth = switch (role) {
            case ADMIN -> adminAuth;
            case STAFF -> staffAuth;
            case STUDENT -> studentAuth;
        };

        mvc.perform(get("/api/rooms")
                        .param("name", "lab")
                        .param("building", "A")
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[*].code", contains("A101", "A102")));

        mvc.perform(head("/api/rooms")
                        .param("name", "lab")
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk());
    }
}
