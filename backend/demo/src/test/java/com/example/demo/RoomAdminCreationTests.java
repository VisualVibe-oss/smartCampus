package com.example.demo;

import com.example.demo.entity.Role;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 21 (SC-40, SC-120, SC-122) : création administrative sécurisée d'une salle
 * via {@code POST /api/admin/rooms} (sessions opaques réelles, validations, doublons,
 * équipements, atomicité transactionnelle et visibilité catalogue).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-room-admin-create-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RoomAdminCreationTests {

    private static final String PASSWORD = "AdminRoomPass123!";
    private static final String UNKNOWN_EQUIPMENT_ID = "00000000-0000-0000-0000-000000000099";

    @Autowired MockMvc mvc;
    @Autowired UserRepository userRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired RoomRepository roomRepository;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired ReservationRepository reservationRepository;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired JdbcTemplate jdbc;

    private SecurityTestSupport security;
    private String adminAuth;
    private String staffAuth;
    private String studentAuth;

    @BeforeEach
    void setUp() throws Exception {
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        authSessionRepository.deleteAll();
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();
        userRepository.deleteAll();

        adminAuth = security.seedAndAuthenticate("admin.room@univ.test", PASSWORD, Role.ADMIN);
        staffAuth = security.seedAndAuthenticate("staff.room@univ.test", PASSWORD, Role.STAFF);
        studentAuth = security.seedAndAuthenticate("student.room@univ.test", PASSWORD, Role.STUDENT);
    }

    @Test
    void adminCreatesRoomWithoutEquipmentActiveByDefaultAndVisibleInCatalogue() throws Exception {
        MvcResult created = mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "  A101  ",
                                  "name": "  Laboratoire informatique  ",
                                  "building": "  A  ",
                                  "capacity": 30,
                                  "equipmentIds": []
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isString())
                .andExpect(jsonPath("$.code").value("A101"))
                .andExpect(jsonPath("$.name").value("Laboratoire informatique"))
                .andExpect(jsonPath("$.building").value("A"))
                .andExpect(jsonPath("$.capacity").value(30))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.equipmentIds", hasSize(0)))
                .andExpect(jsonPath("$.equipments", hasSize(0)))
                .andReturn();

        String roomId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");
        assertThat(created.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/api/rooms/" + roomId);

        // Visibilité immédiate dans le catalogue actif pour STUDENT et dans la fiche détaillée
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(roomId))
                .andExpect(jsonPath("$[0].code").value("A101"))
                .andExpect(jsonPath("$[0].name").value("Laboratoire informatique"))
                .andExpect(jsonPath("$[0].building").value("A"))
                .andExpect(jsonPath("$[0].capacity").value(30))
                .andExpect(jsonPath("$[0].equipment", hasSize(0)));

        mvc.perform(get("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, staffAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(roomId))
                .andExpect(jsonPath("$.active").value(true));
    }

    @Test
    void adminCreatesRoomWithMultipleEquipmentsDeterministicallySorted() throws Exception {
        String zoom = security.createEquipmentAsAdmin(adminAuth, "Zoom");
        String hdmiLower = security.createEquipmentAsAdmin(adminAuth, "hdmi");
        String hdmiUpper = security.createEquipmentAsAdmin(adminAuth, "HDMI");

        MvcResult created = mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "B204",
                                  "name": "Salle multimédia",
                                  "building": "B",
                                  "capacity": 45,
                                  "equipmentIds": ["%s", "%s", "%s"]
                                }
                                """.formatted(zoom, hdmiLower, hdmiUpper)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.equipmentIds", hasSize(3)))
                .andExpect(jsonPath("$.equipments", hasSize(3)))
                .andExpect(jsonPath("$.equipments[*].name", contains("HDMI", "hdmi", "Zoom")))
                .andReturn();

        String roomId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");
        assertThat(created.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/api/rooms/" + roomId);

        mvc.perform(get("/api/rooms")
                        .param("equipmentId", hdmiUpper)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(roomId))
                .andExpect(jsonPath("$[0].equipment[*].name", contains("HDMI", "hdmi", "Zoom")));
    }

    @Test
    void duplicateCodeInSameBuildingReturns409WhileSameCodeInAnotherBuildingSucceeds() throws Exception {
        String eq = security.createEquipmentAsAdmin(adminAuth, "Projecteur");

        mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"A101","name":"Labo A","building":"Sciences","capacity":30,"equipmentIds":["%s"]}
                                """.formatted(eq)))
                .andExpect(status().isCreated());

        // Doublon exact (y compris avec espaces en bordure) -> 409 sans données partielles
        mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"  A101 ","name":"Autre Labo","building":" Sciences ","capacity":25,"equipmentIds":["%s"]}
                                """.formatted(eq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));

        assertThat(roomRepository.count()).isEqualTo(1);
        assertThat(countRoomEquipmentLinks()).isEqualTo(1);

        // Même code dans un autre bâtiment -> 201 Created
        mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"A101","name":"Salle Lettres","building":"Lettres","capacity":20,"equipmentIds":[]}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("A101"))
                .andExpect(jsonPath("$.building").value("Lettres"));

        assertThat(roomRepository.count()).isEqualTo(2);
    }

    @Test
    void unknownEquipmentIsRejectedWith404WithoutPartialRoomOrJoinPersistence() throws Exception {
        String existingEq = security.createEquipmentAsAdmin(adminAuth, "Tableau blanc");

        // Un équipement valide + un équipement inexistant -> transaction entièrement annulée
        mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "E101",
                                  "name": "Salle échec atomique",
                                  "building": "E",
                                  "capacity": 20,
                                  "equipmentIds": ["%s", "%s"]
                                }
                                """.formatted(existingEq, UNKNOWN_EQUIPMENT_ID)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));

        assertThat(roomRepository.count()).isZero();
        assertThat(countRoomEquipmentLinks()).isZero();
    }

    @Test
    void invalidInputsCapacitiesBlankFieldsLengthsAndUnknownFieldsReturn400WithoutPersistence() throws Exception {
        // Capacité nulle et négative
        postAdmin("""
                {"code":"A1","name":"Salle","building":"A","capacity":0,"equipmentIds":[]}
                """).andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.capacity").isString());
        postAdmin("""
                {"code":"A1","name":"Salle","building":"A","capacity":-10,"equipmentIds":[]}
                """).andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.capacity").isString());
        postAdmin("""
                {"code":"A1","name":"Salle","building":"A","equipmentIds":[]}
                """).andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.capacity").isString());

        // Champs vides ou blancs
        postAdmin("""
                {"code":"   ","name":"Salle","building":"A","capacity":10,"equipmentIds":[]}
                """).andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.code").isString());
        postAdmin("""
                {"code":"A1","name":"   ","building":"A","capacity":10,"equipmentIds":[]}
                """).andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.name").isString());
        postAdmin("""
                {"code":"A1","name":"Salle","building":"","capacity":10,"equipmentIds":[]}
                """).andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.building").isString());

        // Dépassement des longueurs autorisées (code > 30, name > 120, building > 120)
        postAdmin("""
                {"code":"%s","name":"Salle","building":"A","capacity":10,"equipmentIds":[]}
                """.formatted("C".repeat(31)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.code").isString());
        postAdmin("""
                {"code":"A1","name":"%s","building":"A","capacity":10,"equipmentIds":[]}
                """.formatted("N".repeat(121)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.name").isString());
        postAdmin("""
                {"code":"A1","name":"Salle","building":"%s","capacity":10,"equipmentIds":[]}
                """.formatted("B".repeat(121)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.building").isString());

        // equipmentIds null, manquant, contenant null ou UUID mal formé
        postAdmin("""
                {"code":"A1","name":"Salle","building":"A","capacity":10,"equipmentIds":null}
                """).andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.equipmentIds").isString());
        postAdmin("""
                {"code":"A1","name":"Salle","building":"A","capacity":10}
                """).andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.equipmentIds").isString());
        postAdmin("""
                {"code":"A1","name":"Salle","building":"A","capacity":10,"equipmentIds":[null]}
                """).andExpect(status().isBadRequest());
        postAdmin("""
                {"code":"A1","name":"Salle","building":"A","capacity":10,"equipmentIds":["not-a-uuid"]}
                """).andExpect(status().isBadRequest());

        // Propriété inconnue rejetée (fail-on-unknown-properties=true)
        postAdmin("""
                {"code":"A1","name":"Salle","building":"A","capacity":10,"equipmentIds":[],"unknownField":"x"}
                """).andExpect(status().isBadRequest());

        assertThat(roomRepository.count()).isZero();
        assertThat(countRoomEquipmentLinks()).isZero();

        // Bornes maximales exactes (30, 120, 120) acceptées
        postAdmin("""
                {"code":"%s","name":"%s","building":"%s","capacity":1,"equipmentIds":[]}
                """.formatted("C".repeat(30), "N".repeat(120), "B".repeat(120)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.capacity").value(1));
    }

    @Test
    void anonymousUserIsRejectedWith401WithoutPersistence() throws Exception {
        mvc.perform(post("/api/admin/rooms")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"A101","name":"Salle Anonyme","building":"A","capacity":30,"equipmentIds":[]}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.path").value("/api/admin/rooms"));

        assertThat(roomRepository.count()).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"STUDENT", "STAFF"})
    void nonAdminRolesAreRejectedWith403WithoutPersistence(Role role) throws Exception {
        String callerAuth = role == Role.STUDENT ? studentAuth : staffAuth;

        mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, callerAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"A101","name":"Salle Interdite","building":"A","capacity":30,"equipmentIds":[]}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.path").value("/api/admin/rooms"));

        assertThat(roomRepository.count()).isZero();
    }

    @Test
    void legacyPostApiRoomsRemainsCompatibleAndSharesUniquenessRules() throws Exception {
        MvcResult created = mvc.perform(post("/api/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"L101","name":"Salle Legacy","building":"L","capacity":15,"equipmentIds":[]}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.active").value(true))
                .andReturn();
        String id = JsonPath.read(created.getResponse().getContentAsString(), "$.id");
        assertThat(created.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/api/rooms/" + id);

        // Doublon détecté aussi depuis /api/admin/rooms
        postAdmin("""
                {"code":"L101","name":"Doublon","building":"L","capacity":20,"equipmentIds":[]}
                """).andExpect(status().isConflict());
    }

    private org.springframework.test.web.servlet.ResultActions postAdmin(String json) throws Exception {
        return mvc.perform(post("/api/admin/rooms")
                .header(HttpHeaders.AUTHORIZATION, adminAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json));
    }

    private long countRoomEquipmentLinks() {
        Long count = jdbc.queryForObject("SELECT count(*) FROM room_equipments", Long.class);
        return count == null ? 0 : count;
    }
}
