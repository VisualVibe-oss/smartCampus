package com.example.demo;

import com.example.demo.entity.Role;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import com.jayway.jsonpath.JsonPath;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DemoApplicationTests {

    private static final Instant FUTURE_START_INSTANT = Instant.now().plus(Duration.ofDays(30))
            .truncatedTo(ChronoUnit.SECONDS);
    private static final Instant FUTURE_END_INSTANT = FUTURE_START_INSTANT.plus(Duration.ofDays(7));
    private static final String FUTURE_START = FUTURE_START_INSTANT.toString();
    private static final String FUTURE_END = FUTURE_END_INSTANT.toString();

    @Autowired MockMvc mvc;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired RoomRepository roomRepository;
    @Autowired UserRepository userRepository;
    @Autowired ReservationRepository reservationRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired PasswordEncoder passwordEncoder;

    private SecurityTestSupport security;
    private String cachedAdminAuthorization;

    @BeforeEach
    void resetDatabase() {
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        cachedAdminAuthorization = null;
        authSessionRepository.deleteAll();
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    void completeCrudScenarioWithFlatResponsesAndDefaults() throws Exception {
        String equipmentId = createEquipment();
        String userId = createUser();
        String userAuth = security.bearerHeader("amina@example.test", "secret123");
        String roomId = createRoom(equipmentId);
        String reservationId = createReservation(roomId, userAuth);

        mvc.perform(get("/api/equipment/{id}", equipmentId).header(HttpHeaders.AUTHORIZATION, adminAuthorization()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("Projecteur"));
        mvc.perform(get("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, adminAuthorization()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.code").value("A101"))
                .andExpect(jsonPath("$.equipmentIds[0]").value(equipmentId))
                .andExpect(jsonPath("$.equipment").doesNotExist())
                .andExpect(jsonPath("$.description").doesNotExist());
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, adminAuthorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].code").value("A101"))
                .andExpect(jsonPath("$[0].name").value("A101"))
                .andExpect(jsonPath("$[0].building").value("Sciences"))
                .andExpect(jsonPath("$[0].capacity").value(30))
                .andExpect(jsonPath("$[0].equipment[0].name").value("Projecteur"));
        mvc.perform(get("/api/users/{id}", userId).header(HttpHeaders.AUTHORIZATION, adminAuthorization()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.createdAt").isString())
                .andExpect(jsonPath("$.password").doesNotExist())
                .andExpect(jsonPath("$.passwordHash").doesNotExist());
        mvc.perform(get("/api/reservations/{id}", reservationId).header(HttpHeaders.AUTHORIZATION, userAuth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.roomId").value(roomId))
                .andExpect(jsonPath("$.roomCode").value("A101"))
                .andExpect(jsonPath("$.userId").value(userId))
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.displayStatus").value("CONFIRMED"))
                .andExpect(jsonPath("$.startAt").value(FUTURE_START))
                .andExpect(jsonPath("$.endAt").value(FUTURE_END))
                .andExpect(jsonPath("$.createdAt").isString())
                .andExpect(jsonPath("$.room").doesNotExist())
                .andExpect(jsonPath("$.user").doesNotExist());
        mvc.perform(get("/api/reservations/me").header(HttpHeaders.AUTHORIZATION, userAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(reservationId));

        for (String resource : new String[]{"equipment", "rooms", "users", "reservations"}) {
            mvc.perform(get("/api/" + resource).header(HttpHeaders.AUTHORIZATION, adminAuthorization()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value("users".equals(resource) ? 2 : 1));
        }
        mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, adminAuthorization()))
                .andExpect(jsonPath("$[0].passwordHash").doesNotExist());

        putJson("/api/equipment/" + equipmentId, """
                {"name":"Tableau interactif"}
                """).andExpect(status().isOk()).andExpect(jsonPath("$.name").value("Tableau interactif"));
        mvc.perform(patch("/api/reservations/{id}/cancel", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, userAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.displayStatus").value("CANCELLED"))
                .andExpect(jsonPath("$.cancelledAt").isString());
        // Les anciennes routes génériques PUT et DELETE sur les réservations sont désactivées
        putJson("/api/reservations/" + reservationId, reservationCreateJson(roomId, FUTURE_START))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/reservations/{id}", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuthorization()))
                .andExpect(status().isForbidden());
        // La réservation annulée est conservée dans l'historique
        mvc.perform(get("/api/reservations/{id}", reservationId).header(HttpHeaders.AUTHORIZATION, userAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        putJson("/api/rooms/" + roomId, """
                {"code":"B202","name":"B202","building":"Sciences","capacity":40,"active":false,"equipmentIds":[]}
                """).andExpect(status().isOk()).andExpect(jsonPath("$.capacity").value(40))
                .andExpect(jsonPath("$.code").value("B202")).andExpect(jsonPath("$.active").value(false))
                .andExpect(jsonPath("$.equipmentIds").isEmpty());
        putJson("/api/users/" + userId, """
                {"email":"amina@example.test","fullName":"Amina Mise à jour","role":"STAFF","active":false}
                """).andExpect(status().isOk()).andExpect(jsonPath("$.fullName").value("Amina Mise à jour"))
                .andExpect(jsonPath("$.role").value("STAFF"))
                .andExpect(jsonPath("$.active").value(false)).andExpect(jsonPath("$.passwordHash").doesNotExist());

        // Suppression CRUD des ressources non référencées (salle, équipement, utilisateur)
        String deletableEquipmentId = createdId(postJson("/api/equipment", "{\"name\":\"Micro\"}"), "/api/equipment/");
        String deletableRoomId = createdId(postJson("/api/rooms", """
                {"code":"D404","name":"D404","building":"Sciences","capacity":15,"equipmentIds":["%s"]}
                """.formatted(deletableEquipmentId)), "/api/rooms/");
        String deletableUserId = createUserOther();
        for (String path : new String[]{"rooms/" + deletableRoomId,
                "equipment/" + deletableEquipmentId, "users/" + deletableUserId}) {
            mvc.perform(delete("/api/" + path).header(HttpHeaders.AUTHORIZATION, adminAuthorization()))
                    .andExpect(status().isNoContent())
                    .andExpect(content().string(""));
            mvc.perform(get("/api/" + path).header(HttpHeaders.AUTHORIZATION, adminAuthorization()))
                    .andExpect(status().isNotFound());
        }
    }

    @Test
    void reservationLastsExactlySevenDaysAndConflictsAreRejected() throws Exception {
        String equipmentId = createEquipment();
        createUser();
        createUserOther();
        String userAuth = security.bearerHeader("amina@example.test", "secret123");
        String otherAuth = security.bearerHeader("youssef@example.test", "secret123");
        String roomId = createRoom(equipmentId);
        createReservation(roomId, userAuth);

        postJsonAs("/api/reservations", otherAuth, reservationCreateJson(roomId,
                FUTURE_START_INSTANT.plus(Duration.ofDays(4)).toString()))
                .andExpect(status().isConflict());

        postJsonAs("/api/reservations", otherAuth, reservationCreateJson(roomId, FUTURE_END))
                .andExpect(status().isCreated());
    }

    @Test
    void reservationRulesRejectPastStartInactiveRoomAndInactiveUser() throws Exception {
        String equipmentId = createEquipment();
        String roomId = createRoom(equipmentId);
        String userId = createUser();
        String userAuth = security.bearerHeader("amina@example.test", "secret123");

        String pastStart = Instant.now().minus(Duration.ofDays(1)).toString();
        postJsonAs("/api/reservations", userAuth, reservationCreateJson(roomId, pastStart))
                .andExpect(status().isBadRequest());

        String inactiveRoomId = createRoomInactive(equipmentId);
        postJsonAs("/api/reservations", userAuth, reservationCreateJson(inactiveRoomId, FUTURE_START))
                .andExpect(status().isBadRequest());

        putJson("/api/users/" + userId, """
                {"email":"amina@example.test","fullName":"Amina Benali","role":"STUDENT","active":false}
                """).andExpect(status().isOk());
        // SC-189 / SC-193 : la désactivation via UserService.update révoque immédiatement les sessions actives (401).
        postJsonAs("/api/reservations", userAuth, reservationCreateJson(roomId, FUTURE_START))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void revokeRequiresAdminPrincipalAndRecordsRevocation() throws Exception {
        String equipmentId = createEquipment();
        createUser();
        String userAuth = security.bearerHeader("amina@example.test", "secret123");
        String adminId = createAdmin();
        String secondAdminAuth = security.bearerHeader("admin@example.test", "secret123");
        String roomId = createRoom(equipmentId);
        String reservationId = createReservation(roomId, userAuth);

        // Un identifiant de révocateur fourni librement par le client est rejeté (400)
        mvc.perform(patch("/api/admin/reservations/{id}/revoke", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, secondAdminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"revokedBy\":\"" + adminId + "\",\"reason\":\"Cours prioritaire\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(patch("/api/admin/reservations/{id}/revoke", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, secondAdminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Cours prioritaire\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"))
                .andExpect(jsonPath("$.displayStatus").value("REVOKED"))
                .andExpect(jsonPath("$.revokedBy").value(adminId))
                .andExpect(jsonPath("$.revokedAt").isString())
                .andExpect(jsonPath("$.revocationReason").value("Cours prioritaire"));
    }

    @Test
    void roomCodeMustBeUniqueWithinBuilding() throws Exception {
        String equipmentId = createEquipment();
        createRoom(equipmentId);
        postJson("/api/rooms", """
                {"code":"A101","name":"Autre","building":"Sciences","capacity":20,"equipmentIds":[]}
                """).andExpect(status().isConflict());
    }

    @Test
    void missingResourcesAndRelationsReturn404() throws Exception {
        mvc.perform(get("/api/rooms/00000000-0000-0000-0000-000000000000")
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization())).andExpect(status().isNotFound());
        putJson("/api/equipment/00000000-0000-0000-0000-000000000000", "{\"name\":\"Absent\"}")
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/users/00000000-0000-0000-0000-000000000000")
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization())).andExpect(status().isNotFound());
        postJson("/api/rooms", """
                {"code":"A101","name":"A101","building":"Sciences","capacity":30,
                 "equipmentIds":["00000000-0000-0000-0000-000000000000"]}
                """).andExpect(status().isNotFound());
    }

    @Test
    void invalidInputsReturn400() throws Exception {
        postJson("/api/equipment", "{\"name\":\"  \"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").isString())
                .andExpect(jsonPath("$.details.name").isString())
                .andExpect(jsonPath("$.trace").doesNotExist());
        postJson("/api/equipment", "{\"id\":\"abc\",\"name\":\"Projecteur\"}")
                .andExpect(status().isBadRequest());
        postJson("/api/rooms", """
                {"code":"A101","name":"A101","building":"Sciences","capacity":0,"equipmentIds":[]}
                """).andExpect(status().isBadRequest());
        postJson("/api/users", """
                {"email":"incorrect","password":"secret123","fullName":"Amina","role":"STUDENT"}
                """).andExpect(status().isBadRequest());
        postJson("/api/reservations", "{\"roomId\":\"abc\"}").andExpect(status().isBadRequest());
        mvc.perform(get("/api/rooms/not-a-uuid").header(HttpHeaders.AUTHORIZATION, adminAuthorization()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void uniquenessAndReferencedDeletesReturn409() throws Exception {
        String equipmentId = createEquipment();
        String userId = createUser();
        String userAuth = security.bearerHeader("amina@example.test", "secret123");
        postJson("/api/equipment", "{\"name\":\"Projecteur\"}").andExpect(status().isConflict());
        postJson("/api/users", userJson(",\"password\":\"autreSecret123\""))
                .andExpect(status().isConflict());
        String roomId = createRoom(equipmentId);
        String reservationId = createReservation(roomId, userAuth);

        mvc.perform(delete("/api/equipment/{id}", equipmentId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization())).andExpect(status().isConflict());
        mvc.perform(delete("/api/rooms/{id}", roomId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization())).andExpect(status().isConflict());
        mvc.perform(delete("/api/users/{id}", userId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization())).andExpect(status().isConflict());
        assertThat(reservationRepository.existsById(java.util.UUID.fromString(reservationId))).isTrue();
        assertThat(roomRepository.existsById(java.util.UUID.fromString(roomId))).isTrue();
        assertThat(userRepository.existsById(java.util.UUID.fromString(userId))).isTrue();
        assertThat(equipmentRepository.existsById(java.util.UUID.fromString(equipmentId))).isTrue();
    }

    @Test
    void passwordsAreRequiredOnCreationHashedAndOptionalOnUpdate() throws Exception {
        postJson("/api/users", userJson("")).andExpect(status().isBadRequest());
        postJson("/api/users", userJson(",\"password\":\"court\""))
                .andExpect(status().isBadRequest());
        postJson("/api/users", userJson(",\"password\":\"" + "é".repeat(37) + "\""))
                .andExpect(status().isBadRequest());
        String userId = createUser();
        var encoder = new BCryptPasswordEncoder();
        var user = userRepository.findById(java.util.UUID.fromString(userId)).orElseThrow();
        String firstHash = user.getPasswordHash();
        var createdAt = user.getCreatedAt();
        assertThat(firstHash).isNotEqualTo("secret123");
        assertThat(encoder.matches("secret123", firstHash)).isTrue();

        putJson("/api/users/" + userId, userJson(""))
                .andExpect(status().isOk()).andExpect(jsonPath("$.passwordHash").doesNotExist());
        assertThat(userRepository.findById(java.util.UUID.fromString(userId)).orElseThrow()
                .getPasswordHash()).isEqualTo(firstHash);
        putJson("/api/users/" + userId, userJson(",\"password\":\"court\""))
                .andExpect(status().isBadRequest());
        putJson("/api/users/" + userId, userJson(",\"password\":\"nouveauSecret123\""))
                .andExpect(status().isOk()).andExpect(jsonPath("$.passwordHash").doesNotExist());
        var updated = userRepository.findById(java.util.UUID.fromString(userId)).orElseThrow();
        assertThat(updated.getPasswordHash()).isNotEqualTo(firstHash);
        assertThat(encoder.matches("nouveauSecret123", updated.getPasswordHash())).isTrue();
        assertThat(updated.getCreatedAt()).isEqualTo(createdAt);
    }

    @Test
    void healthEndpointIsAvailable() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
    }

    /** Initialise (une fois par test) un compte ADMIN via UserRepository puis s'authentifie via le vrai login. */
    private String adminAuthorization() throws Exception {
        if (cachedAdminAuthorization == null) {
            cachedAdminAuthorization = security.seedAndAuthenticate(
                    "bootstrap-admin@example.test", "AdminSecret123!", Role.ADMIN);
        }
        return cachedAdminAuthorization;
    }

    private String createEquipment() throws Exception {
        return createdId(postJson("/api/equipment", "{\"name\":\"Projecteur\"}"), "/api/equipment/");
    }

    private String createUser() throws Exception {
        return createdId(postJson("/api/users", userJson(",\"password\":\"secret123\""))
                .andExpect(jsonPath("$.passwordHash").doesNotExist()), "/api/users/");
    }

    private String createUserOther() throws Exception {
        return createdId(postJson("/api/users", """
                {"email":"youssef@example.test","password":"secret123","fullName":"Youssef","role":"STAFF"}
                """), "/api/users/");
    }

    private String createUserInactive() throws Exception {
        return createdId(postJson("/api/users", """
                {"email":"inactif@example.test","password":"secret123","fullName":"Inactif",
                 "role":"STUDENT","active":false}
                """), "/api/users/");
    }

    private String createAdmin() throws Exception {
        return createdId(postJson("/api/users", """
                {"email":"admin@example.test","password":"secret123","fullName":"Admin","role":"ADMIN"}
                """), "/api/users/");
    }

    private String createRoom(String equipmentId) throws Exception {
        return createdId(postJson("/api/rooms", """
                {"code":"A101","name":"A101","building":"Sciences","capacity":30,"equipmentIds":["%s"]}
                """.formatted(equipmentId)), "/api/rooms/");
    }

    private String createRoomInactive(String equipmentId) throws Exception {
        return createdId(postJson("/api/rooms", """
                {"code":"C303","name":"C303","building":"Sciences","capacity":10,
                 "active":false,"equipmentIds":["%s"]}
                """.formatted(equipmentId)), "/api/rooms/");
    }

    private String createReservation(String roomId, String userAuthorization) throws Exception {
        return createdId(postJsonAs("/api/reservations", userAuthorization, reservationCreateJson(roomId, FUTURE_START)),
                "/api/reservations/");
    }

    private String createdId(ResultActions result, String locationPrefix) throws Exception {
        String body = result.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(body, "$.id");
        result.andExpect(header().string("Location", locationPrefix + id));
        return id;
    }

    private ResultActions postJson(String path, String json) throws Exception {
        return postJsonAs(path, adminAuthorization(), json);
    }

    private ResultActions postJsonAs(String path, String authorization, String json) throws Exception {
        return mvc.perform(post(path)
                .header(HttpHeaders.AUTHORIZATION, authorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json));
    }

    private ResultActions putJson(String path, String json) throws Exception {
        return mvc.perform(put(path)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json));
    }

    private String userJson(String extraFields) {
        return """
                {"email":"amina@example.test","fullName":"Amina Benali","role":"STUDENT"%s}
                """.formatted(extraFields);
    }

    private String reservationCreateJson(String roomId, String startAt) {
        return """
                {"roomId":"%s","startAt":"%s"}
                """.formatted(roomId, startAt);
    }
}
