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
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SC-193 — Administration sécurisée des utilisateurs (/api/users) :
 * RBAC strict ADMIN (dont refus d'auto-escalade et d'auto-modification sur /api/users/{self}),
 * validation stricte des DTO, unicité e-mail insensible à la casse, absence de fuite de passwordHash,
 * révocation immédiate des sessions opaques et intégrité des suppressions (user_id et revoked_by).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-user-admin-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UserAdminSecurityTests {

    private static final String PASSWORD = "SecretPassword123!";
    private static final Instant FUTURE_START = Instant.now().plus(Duration.ofDays(25))
            .truncatedTo(ChronoUnit.SECONDS);

    @Autowired MockMvc mvc;
    @Autowired UserRepository userRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired RefreshTokenFamilyRepository familyRepository;
    @Autowired RefreshTokenRepository refreshTokenRepository;
    @Autowired LoginAttemptRepository loginAttemptRepository;
    @Autowired ReservationRepository reservationRepository;
    @Autowired RoomRepository roomRepository;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired PasswordEncoder passwordEncoder;

    private SecurityTestSupport security;
    private User admin;
    private User staff;
    private User student;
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

        admin = security.seedUser("admin@smartcampus.test", PASSWORD, "Admin Principal", Role.ADMIN, true);
        staff = security.seedUser("staff@smartcampus.test", PASSWORD, "Staff Principal", Role.STAFF, true);
        student = security.seedUser("student@smartcampus.test", PASSWORD, "Étudiant Principal", Role.STUDENT, true);

        adminAuth = security.bearerHeader(admin.getEmail(), PASSWORD);
        staffAuth = security.bearerHeader(staff.getEmail(), PASSWORD);
        studentAuth = security.bearerHeader(student.getEmail(), PASSWORD);
    }

    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"STUDENT", "STAFF"})
    void nonAdminCannotSelfEscalateOrAdministerOwnProfileViaAdminRoutes(Role role) throws Exception {
        User caller = role == Role.STUDENT ? student : staff;
        String callerAuth = role == Role.STUDENT ? studentAuth : staffAuth;
        long countBefore = userRepository.count();

        mvc.perform(get("/api/users/{id}", caller.getId())
                        .header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden());
        mvc.perform(head("/api/users/{id}", caller.getId())
                        .header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/users/{id}", caller.getId())
                        .header(HttpHeaders.AUTHORIZATION, callerAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","fullName":"Self Escalated","role":"ADMIN","active":true}
                                """.formatted(caller.getEmail())))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/users/{id}", caller.getId())
                        .header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden());

        // GET /api/auth/me reste accessible pour le profil propre sans exposer passwordHash
        MvcResult meResult = mvc.perform(get("/api/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(caller.getId().toString()))
                .andExpect(jsonPath("$.role").value(role.name()))
                .andExpect(jsonPath("$.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.password").doesNotExist())
                .andReturn();
        assertThat(meResult.getResponse().getContentAsString()).doesNotContain("passwordHash");

        // Aucune modification en base
        User reloaded = userRepository.findById(caller.getId()).orElseThrow();
        assertThat(userRepository.count()).isEqualTo(countBefore);
        assertThat(reloaded.getRole()).isEqualTo(role);
        assertThat(reloaded.getFullName()).isEqualTo(caller.getFullName());
        assertThat(reloaded.isActive()).isTrue();
    }

    @Test
    void adminCrudNormalizesWhitespaceEnforcesCaseInsensitiveEmailUniquenessAndNeverExposesSecrets() throws Exception {
        MvcResult created = mvc.perform(post("/api/users")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"  Amina.Benali@SmartCampus.Test  ","password":"StrongPassword123!",
                                 "fullName":"  Amina Benali  ","role":"STAFF"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.email").value("Amina.Benali@SmartCampus.Test"))
                .andExpect(jsonPath("$.fullName").value("Amina Benali"))
                .andExpect(jsonPath("$.role").value("STAFF"))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.password").doesNotExist())
                .andReturn();
        String createdBody = created.getResponse().getContentAsString();
        String createdId = JsonPath.read(createdBody, "$.id");
        assertThat(created.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/api/users/" + createdId);
        assertThat(createdBody).doesNotContain("passwordHash").doesNotContain("StrongPassword123!");

        long countAfterCreate = userRepository.count();

        // Doublon insensible à la casse + espaces en création -> 409 sans modification DB
        mvc.perform(post("/api/users")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"  amina.benali@smartcampus.test  ","password":"OtherPassword123!",
                                 "fullName":"Homonyme","role":"STUDENT"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));
        assertThat(userRepository.count()).isEqualTo(countAfterCreate);

        // Doublon insensible à la casse en mise à jour vers l'e-mail d'un autre compte -> 409 sans modification DB
        mvc.perform(put("/api/users/{id}", createdId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"  STAFF@SMARTCAMPUS.TEST  ","fullName":"Pirate","role":"ADMIN","active":false}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));
        User unchanged = userRepository.findById(UUID.fromString(createdId)).orElseThrow();
        assertThat(unchanged.getEmail()).isEqualTo("Amina.Benali@SmartCampus.Test");
        assertThat(unchanged.getFullName()).isEqualTo("Amina Benali");
        assertThat(unchanged.getRole()).isEqualTo(Role.STAFF);
        assertThat(unchanged.isActive()).isTrue();

        // Mise à jour conservant le même e-mail avec une casse différente -> 200 OK
        MvcResult updated = mvc.perform(put("/api/users/{id}", createdId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"  amina.benali@smartcampus.test  ","fullName":"  Amina Modifiée  ",
                                 "role":"STAFF","active":true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("amina.benali@smartcampus.test"))
                .andExpect(jsonPath("$.fullName").value("Amina Modifiée"))
                .andExpect(jsonPath("$.passwordHash").doesNotExist())
                .andReturn();
        assertThat(updated.getResponse().getContentAsString()).doesNotContain("passwordHash");

        // Vérification sur GET /api/users, GET /api/users/{id} et GET /api/admin/users
        for (String endpoint : new String[]{"/api/users", "/api/users/" + createdId, "/api/admin/users"}) {
            String body = mvc.perform(get(endpoint).header(HttpHeaders.AUTHORIZATION, adminAuth))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).doesNotContain("passwordHash").doesNotContain("$2a$").doesNotContain("$2b$");
        }
    }

    @Test
    void strictInputValidationRejectsMalformedPayloadsWithoutModifyingDatabase() throws Exception {
        long countBefore = userRepository.count();
        String over255Email = "a".repeat(245) + "@smartcampus.test";
        String over150Name = "N".repeat(151);

        // Création : champs invalides
        for (String payload : new String[]{
                "{\"email\":\"   \",\"password\":\"Password123!\",\"fullName\":\"Nom\",\"role\":\"STUDENT\"}",
                "{\"email\":\"invalide\",\"password\":\"Password123!\",\"fullName\":\"Nom\",\"role\":\"STUDENT\"}",
                "{\"email\":\"" + over255Email + "\",\"password\":\"Password123!\",\"fullName\":\"Nom\",\"role\":\"STUDENT\"}",
                "{\"email\":\"ok@smartcampus.test\",\"password\":\"short\",\"fullName\":\"Nom\",\"role\":\"STUDENT\"}",
                "{\"email\":\"ok@smartcampus.test\",\"password\":\"        \",\"fullName\":\"Nom\",\"role\":\"STUDENT\"}",
                "{\"email\":\"ok@smartcampus.test\",\"password\":\"" + "é".repeat(37) + "\",\"fullName\":\"Nom\",\"role\":\"STUDENT\"}",
                "{\"email\":\"ok@smartcampus.test\",\"password\":\"Password123!\",\"fullName\":\"   \",\"role\":\"STUDENT\"}",
                "{\"email\":\"ok@smartcampus.test\",\"password\":\"Password123!\",\"fullName\":\"" + over150Name + "\",\"role\":\"STUDENT\"}",
                "{\"email\":\"ok@smartcampus.test\",\"password\":\"Password123!\",\"fullName\":\"Nom\"}",
                "{\"email\":\"ok@smartcampus.test\",\"password\":\"Password123!\",\"fullName\":\"Nom\",\"role\":\"SUPERADMIN\"}",
                "{\"id\":\"" + UUID.randomUUID() + "\",\"email\":\"ok@smartcampus.test\",\"password\":\"Password123!\",\"fullName\":\"Nom\",\"role\":\"STUDENT\"}",
                "{\"email\":\"ok@smartcampus.test\",\"password\":\"Password123!\",\"passwordHash\":\"$2a$10$hack\",\"fullName\":\"Nom\",\"role\":\"STUDENT\"}"
        }) {
            mvc.perform(post("/api/users")
                            .header(HttpHeaders.AUTHORIZATION, adminAuth)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value(400));
        }

        // Mise à jour : champs invalides (dont mot de passe de 8 espaces et > 72 octets UTF-8)
        for (String payload : new String[]{
                "{\"email\":\"   \",\"fullName\":\"Nom\",\"role\":\"STAFF\",\"active\":true}",
                "{\"email\":\"invalide\",\"fullName\":\"Nom\",\"role\":\"STAFF\",\"active\":true}",
                "{\"email\":\"staff@smartcampus.test\",\"fullName\":\"   \",\"role\":\"STAFF\",\"active\":true}",
                "{\"email\":\"staff@smartcampus.test\",\"fullName\":\"" + over150Name + "\",\"role\":\"STAFF\",\"active\":true}",
                "{\"email\":\"staff@smartcampus.test\",\"fullName\":\"Nom\",\"role\":\"SUPERADMIN\",\"active\":true}",
                "{\"email\":\"staff@smartcampus.test\",\"fullName\":\"Nom\",\"role\":\"STAFF\",\"password\":\"court\"}",
                "{\"email\":\"staff@smartcampus.test\",\"fullName\":\"Nom\",\"role\":\"STAFF\",\"password\":\"        \"}",
                "{\"email\":\"staff@smartcampus.test\",\"fullName\":\"Nom\",\"role\":\"STAFF\",\"password\":\"" + "é".repeat(37) + "\"}",
                "{\"email\":\"staff@smartcampus.test\",\"fullName\":\"Nom\",\"role\":\"STAFF\",\"passwordHash\":\"fake\"}"
        }) {
            mvc.perform(put("/api/users/{id}", staff.getId())
                            .header(HttpHeaders.AUTHORIZATION, adminAuth)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value(400));
        }

        mvc.perform(get("/api/users/not-a-uuid").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest());

        assertThat(userRepository.count()).isEqualTo(countBefore);
        User reloadedStaff = userRepository.findById(staff.getId()).orElseThrow();
        assertThat(reloadedStaff.getEmail()).isEqualTo("staff@smartcampus.test");
        assertThat(reloadedStaff.getFullName()).isEqualTo("Staff Principal");
        assertThat(reloadedStaff.getRole()).isEqualTo(Role.STAFF);
    }

    @Test
    void deactivationPasswordChangeAndRoleChangeRevokeAllOpaqueSessionsAndPreserveOtherUsers() throws Exception {
        // Deux sessions opaques simultanées pour staff + sessions pour student (bystander) et admin
        String staffSession1 = security.bearerHeader(staff.getEmail(), PASSWORD);
        String staffSession2 = security.bearerHeader(staff.getEmail(), PASSWORD);

        // 1. Désactivation du compte staff
        mvc.perform(put("/api/users/{id}", staff.getId())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"staff@smartcampus.test","fullName":"Staff Principal","role":"STAFF","active":false}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));

        // Toutes les sessions de staff (initiale + 1 + 2) sont immédiatement révoquées -> 401
        for (String revokedHeader : new String[]{staffAuth, staffSession1, staffSession2}) {
            mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, revokedHeader))
                    .andExpect(status().isUnauthorized());
            mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, revokedHeader))
                    .andExpect(status().isUnauthorized());
        }

        // Nouvelle connexion refusée en 403 après désactivation
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"staff@smartcampus.test","password":"%s"}
                                """.formatted(PASSWORD)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message")
                        .value("Ce compte est désactivé. Contactez l'administration."));

        // Sessions des autres utilisateurs (student, admin) intégralement préservées
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk());

        // Réactivation : les anciennes sessions révoquées ne sont jamais ressuscitées !
        mvc.perform(put("/api/users/{id}", staff.getId())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"staff@smartcampus.test","fullName":"Staff Principal","role":"STAFF","active":true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true));
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, staffSession1))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, staffSession2))
                .andExpect(status().isUnauthorized());

        // 2. Changement de mot de passe -> révocation immédiate des sessions opaques
        String staffSession3 = security.bearerHeader(staff.getEmail(), PASSWORD);
        mvc.perform(put("/api/users/{id}", staff.getId())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"staff@smartcampus.test","fullName":"Staff Principal","role":"STAFF",
                                 "active":true,"password":"UpdatedPassword456!"}
                                """))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, staffSession3))
                .andExpect(status().isUnauthorized());

        // 3. Changement de rôle -> révocation immédiate des sessions opaques
        String staffSession4 = security.bearerHeader(staff.getEmail(), "UpdatedPassword456!");
        mvc.perform(put("/api/users/{id}", staff.getId())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"staff@smartcampus.test","fullName":"Staff Principal","role":"STUDENT","active":true}
                                """))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, staffSession4))
                .andExpect(status().isUnauthorized());

        // Les sessions des autres comptes restent valides après toutes ces mutations
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk());
    }

    @Test
    void deletingUserReferencedAsReservationOwnerOrRevokerReturns409WithoutModifyingDbOrSessions() throws Exception {
        User revokerAdmin = security.seedUser("revoker.admin@smartcampus.test", PASSWORD, "Admin Révocateur", Role.ADMIN, true);
        String revokerAdminAuth = security.bearerHeader(revokerAdmin.getEmail(), PASSWORD);

        String roomId = security.createRoomAsAdmin(adminAuth, "U101", "Salle U101", "Sciences", 20, true);
        MvcResult createdReservation = mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"roomId":"%s","startAt":"%s"}
                                """.formatted(roomId, FUTURE_START)))
                .andExpect(status().isCreated())
                .andReturn();
        String reservationId = JsonPath.read(createdReservation.getResponse().getContentAsString(), "$.id");

        // Révocation par revokerAdmin (qui n'a aucune réservation propre en user_id)
        mvc.perform(patch("/api/admin/reservations/{id}/revoke", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, revokerAdminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Audit SC-193\"}"))
                .andExpect(status().isOk());

        // 1. Suppression du titulaire référencé (user_id) -> 409, compte et session intacts
        mvc.perform(delete("/api/users/{id}", student.getId())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message")
                        .value("Cet utilisateur est encore référencé par une réservation."));
        assertThat(userRepository.existsById(student.getId())).isTrue();
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk());

        // 2. Suppression de l'administrateur référencé comme révocateur (revoked_by) -> 409, compte et session intacts
        mvc.perform(delete("/api/users/{id}", revokerAdmin.getId())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message")
                        .value("Cet utilisateur est encore référencé par une réservation."));
        assertThat(userRepository.existsById(revokerAdmin.getId())).isTrue();
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, revokerAdminAuth))
                .andExpect(status().isOk());

        // 3. Suppression d'un utilisateur non référencé (staff) -> 204 et invalidation immédiate de sa session
        mvc.perform(delete("/api/users/{id}", staff.getId())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isNoContent());
        assertThat(userRepository.existsById(staff.getId())).isFalse();
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, staffAuth))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)));
    }
}
