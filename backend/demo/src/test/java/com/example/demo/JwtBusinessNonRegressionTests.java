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
import jakarta.servlet.http.Cookie;
import java.security.KeyPair;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 15 Section G (SC-191) — Non-régression métier complète avec la véritable authentification
 * JWT RS256 activée : catalogue salles, équipements, utilisateurs, réservations, propriété et RBAC.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-jwt-business-nonreg-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class JwtBusinessNonRegressionTests {

    private static final String PASSWORD = "BusinessJwtPass123!";
    private static String privateKeyPem;
    private static String publicKeyPem;

    @BeforeAll
    static void generateEphemeralKeys() throws Exception {
        KeyPair pair = JwtAccessTokenTests.generateRsaKeyPair(2048);
        privateKeyPem = JwtAccessTokenTests.toPem("PRIVATE KEY", pair.getPrivate().getEncoded());
        publicKeyPem = JwtAccessTokenTests.toPem("PUBLIC KEY", pair.getPublic().getEncoded());
    }

    @DynamicPropertySource
    static void registerJwtProperties(DynamicPropertyRegistry registry) {
        registry.add("smartcampus.security.jwt.enabled", () -> "true");
        registry.add("smartcampus.security.jwt.issuer", () -> "smartcampus-api");
        registry.add("smartcampus.security.jwt.audience", () -> "smartcampus-clients");
        registry.add("smartcampus.security.jwt.key-id", () -> "business-nonreg-key");
        registry.add("smartcampus.security.jwt.private-key-pem", () -> privateKeyPem);
        registry.add("smartcampus.security.jwt.public-key-pem", () -> publicKeyPem);
    }

    @Autowired MockMvc mvc;
    @Autowired UserRepository userRepository;
    @Autowired RoomRepository roomRepository;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired ReservationRepository reservationRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired RefreshTokenFamilyRepository familyRepository;
    @Autowired RefreshTokenRepository refreshTokenRepository;
    @Autowired LoginAttemptRepository loginAttemptRepository;
    @Autowired PasswordEncoder passwordEncoder;

    private SecurityTestSupport security;
    private User admin;
    private User staff;
    private User student1;
    private User student2;
    private String adminBearer;
    private String staffBearer;
    private String student1Bearer;
    private String student2Bearer;

    @BeforeEach
    void setUp() throws Exception {
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();
        refreshTokenRepository.deleteAll();
        familyRepository.deleteAll();
        authSessionRepository.deleteAll();
        loginAttemptRepository.deleteAll();
        userRepository.deleteAll();

        admin = security.seedUser("admin.jwt@univ.test", PASSWORD, "Admin JWT", Role.ADMIN, true);
        staff = security.seedUser("staff.jwt@univ.test", PASSWORD, "Staff JWT", Role.STAFF, true);
        student1 = security.seedUser("s1.jwt@univ.test", PASSWORD, "Student 1 JWT", Role.STUDENT, true);
        student2 = security.seedUser("s2.jwt@univ.test", PASSWORD, "Student 2 JWT", Role.STUDENT, true);

        adminBearer = jwtLoginBearer(admin.getEmail());
        staffBearer = jwtLoginBearer(staff.getEmail());
        student1Bearer = jwtLoginBearer(student1.getEmail());
        student2Bearer = jwtLoginBearer(student2.getEmail());
    }

    @Test
    void roomsEquipmentAndUserAdminRespectRbacUnderJwtAuthentication() throws Exception {
        // Équipements : création réservée ADMIN, lecture authentifiée
        mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, student1Bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"HDMI\"}"))
                .andExpect(status().isForbidden());

        String eqId = JsonPath.read(mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Projecteur 4K\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id");

        mvc.perform(get("/api/equipment").header(HttpHeaders.AUTHORIZATION, staffBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)));

        // Catalogue des salles : création ADMIN (route historique /api/rooms et /api/admin/rooms SC-40), lecture STUDENT/STAFF
        mvc.perform(post("/api/rooms")
                        .header(HttpHeaders.AUTHORIZATION, staffBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"A1\",\"name\":\"Salle A1\",\"building\":\"B1\",\"capacity\":20,\"equipmentIds\":[]}"))
                .andExpect(status().isForbidden());
        MvcResult anonCsrf = mvc.perform(get("/api/auth/csrf")).andExpect(status().isOk()).andReturn();
        String anonCsrfToken = JsonPath.read(anonCsrf.getResponse().getContentAsString(), "$.token");
        Cookie anonCsrfCookie = anonCsrf.getResponse().getCookie("XSRF-TOKEN");
        mvc.perform(post("/api/admin/rooms")
                        .cookie(anonCsrfCookie)
                        .header("X-XSRF-TOKEN", anonCsrfToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"ADM0\",\"name\":\"Anonyme\",\"building\":\"B1\",\"capacity\":20,\"equipmentIds\":[]}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer invalid.jwt.token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"ADM0\",\"name\":\"Anonyme\",\"building\":\"B1\",\"capacity\":20,\"equipmentIds\":[]}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, student1Bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"ADM1\",\"name\":\"Student\",\"building\":\"B1\",\"capacity\":20,\"equipmentIds\":[]}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, staffBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"ADM2\",\"name\":\"Staff\",\"building\":\"B1\",\"capacity\":20,\"equipmentIds\":[]}"))
                .andExpect(status().isForbidden());

        String roomId = JsonPath.read(mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"A101","name":"Amphi JWT","building":"Sciences","capacity":40,"equipmentIds":["%s"]}
                                """.formatted(eqId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.active").value(true))
                .andReturn().getResponse().getContentAsString(), "$.id");

        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, student1Bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(roomId))
                .andExpect(jsonPath("$[0].equipment[0].name").value("Projecteur 4K"));

        // Recherche et filtrage combinés sous authentification JWT RS256 (SC-24)
        mvc.perform(get("/api/rooms")
                        .param("name", "jwt")
                        .param("building", "sciences")
                        .param("minCapacity", "40")
                        .param("equipmentId", eqId)
                        .header(HttpHeaders.AUTHORIZATION, student1Bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(roomId))
                .andExpect(jsonPath("$[0].equipment[0].name").value("Projecteur 4K"));

        mvc.perform(get("/api/rooms")
                        .param("minCapacity", "41")
                        .header(HttpHeaders.AUTHORIZATION, staffBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // Fiche salle enrichie + disponibilité 168 h sous authentification JWT RS256 (SC-25)
        mvc.perform(get("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, staffBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(roomId))
                .andExpect(jsonPath("$.equipments[0].id").value(eqId))
                .andExpect(jsonPath("$.equipments[0].name").value("Projecteur 4K"));

        Instant availStart = Instant.now().plus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        mvc.perform(get("/api/rooms/{id}/availability", roomId)
                        .param("startAt", availStart.toString())
                        .header(HttpHeaders.AUTHORIZATION, student1Bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roomId").value(roomId))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"))
                .andExpect(jsonPath("$.endAt").value(availStart.plus(168, ChronoUnit.HOURS).toString()));

        // Modification partielle, désactivation et réactivation sous authentification JWT RS256 (SC-41)
        mvc.perform(patch("/api/admin/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, student1Bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"capacity\": 60}"))
                .andExpect(status().isForbidden());
        mvc.perform(patch("/api/admin/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, staffBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\": false}"))
                .andExpect(status().isForbidden());
        mvc.perform(patch("/api/admin/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"capacity\": 60, \"active\": false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.capacity").value(60))
                .andExpect(jsonPath("$.active").value(false))
                .andExpect(jsonPath("$.code").value("A101"))
                .andExpect(jsonPath("$.equipmentIds", hasSize(1)));
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, student1Bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        // Liste administrative des salles sous JWT RS256 (SC-197) : retrouve la salle désactivée
        mvc.perform(get("/api/admin/rooms"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/rooms").header(HttpHeaders.AUTHORIZATION, student1Bearer))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/rooms").header(HttpHeaders.AUTHORIZATION, staffBearer))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/rooms")
                        .param("active", "false")
                        .param("building", "sciences")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(roomId))
                .andExpect(jsonPath("$[0].active").value(false))
                .andExpect(jsonPath("$[0].equipments[0].name").value("Projecteur 4K"));
        mvc.perform(get("/api/rooms/{id}/availability", roomId)
                        .param("startAt", availStart.toString())
                        .header(HttpHeaders.AUTHORIZATION, student1Bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UNAVAILABLE"));
        mvc.perform(patch("/api/admin/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\": true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true));
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, student1Bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)));

        // Administration utilisateurs : réservée à ADMIN
        mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, student1Bearer))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, staffBearer))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/users"))
                .andExpect(status().isUnauthorized());

        String createdUserId = JsonPath.read(mvc.perform(post("/api/users")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"new.jwt@univ.test","fullName":"New User","role":"STUDENT","password":"Password123!"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.passwordHash").doesNotExist())
                .andReturn().getResponse().getContentAsString(), "$.id");

        mvc.perform(put("/api/users/{id}", createdUserId)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"new.jwt@univ.test","fullName":"Updated User","role":"STAFF","active":true}
                                """))
                .andExpect(status().isOk());

        mvc.perform(delete("/api/users/{id}", createdUserId)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer))
                .andExpect(status().isNoContent());
    }

    @Test
    void reservationsOwnershipCancelAndAdminRevokeWorkEndToEndUnderJwtAuthentication() throws Exception {
        String roomId = JsonPath.read(mvc.perform(post("/api/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"R201\",\"name\":\"Salle Res\",\"building\":\"Lettres\",\"capacity\":25,\"equipmentIds\":[],\"active\":true}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(), "$.id");

        Instant slot1 = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Instant slot2 = slot1.plus(168, ChronoUnit.HOURS);

        // Création déduit le titulaire depuis @AuthenticationPrincipal User résolu par JWT RS256
        String res1Id = JsonPath.read(mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, student1Bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, slot1)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(student1.getId().toString()))
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andReturn().getResponse().getContentAsString(), "$.id");

        // Isolation de propriété : student2 et staff ne peuvent ni consulter ni annuler res1
        mvc.perform(get("/api/reservations/{id}", res1Id).header(HttpHeaders.AUTHORIZATION, student2Bearer))
                .andExpect(status().isForbidden());
        mvc.perform(patch("/api/reservations/{id}/cancel", res1Id).header(HttpHeaders.AUTHORIZATION, student2Bearer))
                .andExpect(status().isForbidden());
        mvc.perform(patch("/api/reservations/{id}/cancel", res1Id).header(HttpHeaders.AUTHORIZATION, adminBearer))
                .andExpect(status().isForbidden());

        // Titulaire annule sa propre réservation
        mvc.perform(patch("/api/reservations/{id}/cancel", res1Id).header(HttpHeaders.AUTHORIZATION, student1Bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        // Staff crée une seconde réservation ; seul ADMIN peut la révoquer
        String res2Id = JsonPath.read(mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, staffBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, slot2)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(staff.getId().toString()))
                .andReturn().getResponse().getContentAsString(), "$.id");

        mvc.perform(patch("/api/admin/reservations/{id}/revoke", res2Id)
                        .header(HttpHeaders.AUTHORIZATION, staffBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Interdit\"}"))
                .andExpect(status().isForbidden());

        mvc.perform(patch("/api/admin/reservations/{id}/revoke", res2Id)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Maintenance JWT\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"))
                .andExpect(jsonPath("$.revokedBy").value(admin.getId().toString()));

        // Consultation administrative des réservations sous JWT RS256 (SC-42 / SC-126 / SC-128)
        mvc.perform(get("/api/admin/reservations"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/reservations").header(HttpHeaders.AUTHORIZATION, student1Bearer))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/reservations").header(HttpHeaders.AUTHORIZATION, staffBearer))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/admin/reservations")
                        .param("roomId", roomId)
                        .header(HttpHeaders.AUTHORIZATION, adminBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].id").value(res2Id))
                .andExpect(jsonPath("$[0].userFullName").value("Staff JWT"))
                .andExpect(jsonPath("$[0].userEmail").value("staff.jwt@univ.test"))
                .andExpect(jsonPath("$[0].displayStatus").value("REVOKED"))
                .andExpect(jsonPath("$[0].revocationReason").value("Maintenance JWT"))
                .andExpect(jsonPath("$[1].id").value(res1Id))
                .andExpect(jsonPath("$[1].userFullName").value("Student 1 JWT"))
                .andExpect(jsonPath("$[1].displayStatus").value("CANCELLED"));

        mvc.perform(get("/api/admin/reservations")
                        .param("displayStatus", "REVOKED")
                        .param("userId", staff.getId().toString())
                        .header(HttpHeaders.AUTHORIZATION, adminBearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(res2Id));
    }

    private String jwtLoginBearer(String email) throws Exception {
        MvcResult csrfRes = mvc.perform(get("/api/auth/csrf")).andExpect(status().isOk()).andReturn();
        String csrfToken = JsonPath.read(csrfRes.getResponse().getContentAsString(), "$.token");
        Cookie csrfCookie = csrfRes.getResponse().getCookie("XSRF-TOKEN");

        MvcResult loginRes = mvc.perform(post("/api/auth/login")
                        .cookie(csrfCookie)
                        .header("X-XSRF-TOKEN", csrfToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, PASSWORD)))
                .andExpect(status().isOk())
                .andReturn();
        return "Bearer " + JsonPath.<String>read(loginRes.getResponse().getContentAsString(), "$.token");
    }
}
