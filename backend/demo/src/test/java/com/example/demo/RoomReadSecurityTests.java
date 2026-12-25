package com.example.demo;

import com.example.demo.entity.AuthSession;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SC-192 (lot 1) : la lecture du catalogue et du detail des salles exige un jeton Bearer valide.
 * Les comptes sont crees via l'API puis authentifies avec le vrai POST /api/auth/login.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-room-read-security-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RoomReadSecurityTests {

    private static final String PASSWORD = "secret123";
    private static final String UNKNOWN_ID = "00000000-0000-0000-0000-000000000000";

    @Autowired MockMvc mvc;
    @Autowired RoomRepository roomRepository;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired ReservationRepository reservationRepository;
    @Autowired UserRepository userRepository;
    @Autowired AuthSessionRepository authSessionRepository;

    private String roomId;

    @BeforeEach
    void resetDatabase() throws Exception {
        authSessionRepository.deleteAll();
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();
        userRepository.deleteAll();
        roomId = createRoom();
    }

    @Test
    void anonymousCatalogueIsRejectedWith401() throws Exception {
        mvc.perform(get("/api/rooms"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.timestamp").isString())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.error").value("Unauthorized"))
                .andExpect(jsonPath("$.path").value("/api/rooms"))
                .andExpect(jsonPath("$.message").isString())
                .andExpect(jsonPath("$.details").isMap());
    }

    @Test
    void anonymousDetailIsRejectedWith401() throws Exception {
        mvc.perform(get("/api/rooms/{id}", roomId))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.path").value("/api/rooms/" + roomId));
    }

    @Test
    void anonymousHeadRequestsAreRejectedWith401() throws Exception {
        mvc.perform(head("/api/rooms")).andExpect(status().isUnauthorized());
        mvc.perform(head("/api/rooms/{id}", roomId)).andExpect(status().isUnauthorized());
    }

    @Test
    void anonymousUnknownRoomIsRejectedBeforeLookup() throws Exception {
        mvc.perform(get("/api/rooms/{id}", UNKNOWN_ID)).andExpect(status().isUnauthorized());
    }

    @Test
    void invalidTokenIsRejectedWith401() throws Exception {
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, "Bearer jeton-invalide"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
        mvc.perform(get("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, "Bearer jeton-invalide"))
                .andExpect(status().isUnauthorized());
        mvc.perform(head("/api/rooms").header(HttpHeaders.AUTHORIZATION, "Bearer jeton-invalide"))
                .andExpect(status().isUnauthorized());
        mvc.perform(head("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, "Bearer jeton-invalide"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void expiredTokenIsRejectedWith401() throws Exception {
        createUser("expire@univ.test", "STUDENT");
        String token = login("expire@univ.test");
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk());

        for (AuthSession session : authSessionRepository.findAll()) {
            session.setExpiresAt(Instant.now().minus(1, ChronoUnit.MINUTES));
            authSessionRepository.save(session);
        }

        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
        mvc.perform(head("/api/rooms").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
        mvc.perform(head("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void tokenRevokedByLogoutIsRejectedWith401() throws Exception {
        createUser("logout@univ.test", "STAFF");
        String token = login("logout@univ.test");
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk());

        mvc.perform(post("/api/auth/logout").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
        mvc.perform(head("/api/rooms").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
        mvc.perform(head("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @ParameterizedTest
    @ValueSource(strings = {"STUDENT", "STAFF", "ADMIN"})
    void everyAuthenticatedRoleCanReadCatalogueDetailAndHead(String role) throws Exception {
        String email = role.toLowerCase() + "@univ.test";
        createUser(email, role);
        String auth = "Bearer " + login(email);

        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("S101"))
                .andExpect(jsonPath("$[0].equipment", hasSize(0)))
                .andExpect(jsonPath("$[0].active").doesNotExist())
                .andExpect(jsonPath("$[0].equipmentIds").doesNotExist());
        mvc.perform(get("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(roomId))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.equipmentIds").isArray());
        mvc.perform(head("/api/rooms").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk());
        mvc.perform(head("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk());
    }

    @Test
    void authenticatedUnknownRoomReturns404AndMalformedIdReturns400() throws Exception {
        createUser("lecteur@univ.test", "STUDENT");
        String auth = "Bearer " + login("lecteur@univ.test");

        mvc.perform(get("/api/rooms/{id}", UNKNOWN_ID).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));
        mvc.perform(get("/api/rooms/not-a-uuid").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isBadRequest());
    }

    private String createRoom() throws Exception {
        MvcResult result = mvc.perform(post("/api/rooms")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"S101","name":"Salle securite","building":"Sciences","capacity":12,
                                 "active":true,"equipmentIds":[]}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    private void createUser(String email, String role) throws Exception {
        mvc.perform(post("/api/users")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s","fullName":"Compte de test",
                                 "role":"%s","active":true}
                                """.formatted(email, PASSWORD, role)))
                .andExpect(status().isCreated());
    }

    private String login(String email) throws Exception {
        MvcResult result = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s"}
                                """.formatted(email, PASSWORD)))
                .andExpect(status().isOk())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.token");
    }
}
