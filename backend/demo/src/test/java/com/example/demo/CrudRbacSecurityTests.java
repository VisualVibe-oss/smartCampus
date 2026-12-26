package com.example.demo;

import com.example.demo.entity.AuthSession;
import com.example.demo.entity.Equipment;
import com.example.demo.entity.ReservationStatus;
import com.example.demo.entity.Role;
import com.example.demo.entity.Room;
import com.example.demo.entity.User;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import com.jayway.jsonpath.JsonPath;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.function.Supplier;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SC-192 (lot 2) : matrice d'autorisations RBAC globale sur les endpoints CRUD avec sessions opaques réelles.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-crud-rbac-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CrudRbacSecurityTests {

    private static final String PASSWORD = "SecretPassword123!";
    private static final String UNKNOWN_ID = "00000000-0000-0000-0000-000000000000";
    private static final Instant FUTURE_START = Instant.now().plus(Duration.ofDays(20))
            .truncatedTo(ChronoUnit.SECONDS);

    @Autowired MockMvc mvc;
    @Autowired UserRepository userRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired RoomRepository roomRepository;
    @Autowired ReservationRepository reservationRepository;
    @Autowired PasswordEncoder passwordEncoder;

    private SecurityTestSupport security;

    private User adminUser;
    private User staffUser;
    private User studentUser;
    private String adminAuth;
    private String staffAuth;
    private String studentAuth;

    private String equipmentId;
    private String roomId;
    private String reservationId;

    @BeforeEach
    void setUp() throws Exception {
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        authSessionRepository.deleteAll();
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();
        userRepository.deleteAll();

        adminUser = security.seedUser("admin@smartcampus.test", PASSWORD, "Admin Principal", Role.ADMIN, true);
        staffUser = security.seedUser("staff@smartcampus.test", PASSWORD, "Staff Principal", Role.STAFF, true);
        studentUser = security.seedUser("student@smartcampus.test", PASSWORD, "Étudiant Principal", Role.STUDENT, true);

        adminAuth = security.bearerHeader(adminUser.getEmail(), PASSWORD);
        staffAuth = security.bearerHeader(staffUser.getEmail(), PASSWORD);
        studentAuth = security.bearerHeader(studentUser.getEmail(), PASSWORD);

        equipmentId = security.createEquipmentAsAdmin(adminAuth, "Projecteur");
        roomId = security.createRoomAsAdmin(adminAuth, "R101", "Salle R101", "Sciences", 30, true, equipmentId);

        MvcResult reservationResult = mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"roomId":"%s","startAt":"%s"}
                                """.formatted(roomId, FUTURE_START)))
                .andExpect(status().isCreated())
                .andReturn();
        reservationId = JsonPath.read(reservationResult.getResponse().getContentAsString(), "$.id");
    }

    @Test
    void publicEndpointsRemainAccessibleWithoutAuthentication() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
        mvc.perform(head("/actuator/health"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s"}
                                """.formatted(studentUser.getEmail(), PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isString())
                .andExpect(jsonPath("$.user.passwordHash").doesNotExist());
    }

    @Test
    void anonymousCreationOfAdminIsRejectedWith401WithoutPersistingUser() throws Exception {
        long usersBefore = userRepository.count();

        mvc.perform(post("/api/users")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"rogue-admin@smartcampus.test","password":"Password123!",
                                 "fullName":"Rogue Admin","role":"ADMIN","active":true}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.path").value("/api/users"));

        assertThat(userRepository.count()).isEqualTo(usersBefore);
        assertThat(userRepository.findByEmailIgnoreCase("rogue-admin@smartcampus.test")).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"STUDENT", "STAFF"})
    void nonAdminCreationOfAdminIsRejectedWith403WithoutPersistingUser(Role role) throws Exception {
        long usersBefore = userRepository.count();

        mvc.perform(post("/api/users")
                        .header(HttpHeaders.AUTHORIZATION, authFor(role))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"escalated-admin@smartcampus.test","password":"Password123!",
                                 "fullName":"Escalated Admin","role":"ADMIN","active":true}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.path").value("/api/users"));

        assertThat(userRepository.count()).isEqualTo(usersBefore);
        assertThat(userRepository.findByEmailIgnoreCase("escalated-admin@smartcampus.test")).isEmpty();
    }

    @Test
    void anonymousAccessToAllUsersEndpointsIsRejectedWith401WithoutDbChanges() throws Exception {
        long usersBefore = userRepository.count();

        mvc.perform(get("/api/users")).andExpect(status().isUnauthorized());
        mvc.perform(head("/api/users")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/users/{id}", staffUser.getId())).andExpect(status().isUnauthorized());
        mvc.perform(head("/api/users/{id}", staffUser.getId())).andExpect(status().isUnauthorized());
        mvc.perform(put("/api/users/{id}", staffUser.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"staff@smartcampus.test","fullName":"Modifié","role":"ADMIN","active":false}
                                """))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/users/{id}", staffUser.getId())).andExpect(status().isUnauthorized());

        User reloaded = userRepository.findById(staffUser.getId()).orElseThrow();
        assertThat(userRepository.count()).isEqualTo(usersBefore);
        assertThat(reloaded.getFullName()).isEqualTo("Staff Principal");
        assertThat(reloaded.getRole()).isEqualTo(Role.STAFF);
        assertThat(reloaded.isActive()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"STUDENT", "STAFF"})
    void nonAdminCannotReadOtherProfilesOrMutateUsers(Role role) throws Exception {
        String callerAuth = authFor(role);
        User caller = userFor(role);
        User target = role == Role.STUDENT ? staffUser : studentUser;
        long usersBefore = userRepository.count();

        mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden());
        mvc.perform(head("/api/users").header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/users/{id}", target.getId()).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden());
        mvc.perform(head("/api/users/{id}", target.getId()).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/users/{id}", caller.getId()).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/users/{id}", target.getId())
                        .header(HttpHeaders.AUTHORIZATION, callerAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","fullName":"Piraté","role":"ADMIN","active":false}
                                """.formatted(target.getEmail())))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/users/{id}", target.getId()).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/users/{id}", UNKNOWN_ID).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden());

        // Le profil propre reste accessible uniquement via GET /api/auth/me
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(caller.getId().toString()))
                .andExpect(jsonPath("$.email").value(caller.getEmail()))
                .andExpect(jsonPath("$.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.password").doesNotExist());

        User reloadedTarget = userRepository.findById(target.getId()).orElseThrow();
        assertThat(userRepository.count()).isEqualTo(usersBefore);
        assertThat(reloadedTarget.getFullName()).isEqualTo(target.getFullName());
        assertThat(reloadedTarget.getRole()).isEqualTo(target.getRole());
        assertThat(reloadedTarget.isActive()).isTrue();
    }

    @Test
    void adminCanManageUsersWithoutExposingPasswordHash() throws Exception {
        mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[0].passwordHash").doesNotExist())
                .andExpect(jsonPath("$[0].password").doesNotExist());
        mvc.perform(head("/api/users").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk());
        mvc.perform(get("/api/users/{id}", staffUser.getId()).header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(staffUser.getEmail()))
                .andExpect(jsonPath("$.passwordHash").doesNotExist());
        mvc.perform(head("/api/users/{id}", staffUser.getId()).header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk());

        MvcResult created = mvc.perform(post("/api/users")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"nouveau@smartcampus.test","password":"Password123!",
                                 "fullName":"Nouveau Membre","role":"STAFF","active":true}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.passwordHash").doesNotExist())
                .andReturn();
        String createdId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        mvc.perform(put("/api/users/{id}", createdId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"nouveau@smartcampus.test","fullName":"Membre Modifié","role":"STAFF","active":true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fullName").value("Membre Modifié"))
                .andExpect(jsonPath("$.passwordHash").doesNotExist());

        mvc.perform(delete("/api/users/{id}", createdId).header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/users/{id}", createdId).header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isNotFound());
    }

    @Test
    void anonymousRoomAndEquipmentMutationsAndEquipmentReadsAreRejectedWith401WithoutDbChanges() throws Exception {
        long roomsBefore = roomRepository.count();
        long equipmentBefore = equipmentRepository.count();

        mvc.perform(post("/api/rooms")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"Z999","name":"Salle Pirate","building":"B1","capacity":20,"equipmentIds":[]}
                                """))
                .andExpect(status().isUnauthorized());
        mvc.perform(put("/api/rooms/{id}", roomId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"HACK","name":"Piratée","building":"B1","capacity":99,"active":false,"equipmentIds":[]}
                                """))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/rooms/{id}", roomId)).andExpect(status().isUnauthorized());

        mvc.perform(get("/api/equipment")).andExpect(status().isUnauthorized());
        mvc.perform(head("/api/equipment")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/equipment/{id}", equipmentId)).andExpect(status().isUnauthorized());
        mvc.perform(head("/api/equipment/{id}", equipmentId)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/equipment")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Équipement Pirate\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(put("/api/equipment/{id}", equipmentId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Modifié\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/equipment/{id}", equipmentId)).andExpect(status().isUnauthorized());

        assertThat(roomRepository.count()).isEqualTo(roomsBefore);
        assertThat(roomRepository.findById(UUID.fromString(roomId)).orElseThrow().getCode()).isEqualTo("R101");
        assertThat(equipmentRepository.count()).isEqualTo(equipmentBefore);
        assertThat(equipmentRepository.findById(UUID.fromString(equipmentId)).orElseThrow().getName())
                .isEqualTo("Projecteur");
    }

    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"STUDENT", "STAFF"})
    void nonAdminRoomAndEquipmentMutationsAreRejectedWith403WithoutDbChanges(Role role) throws Exception {
        String callerAuth = authFor(role);
        long roomsBefore = roomRepository.count();
        long equipmentBefore = equipmentRepository.count();

        mvc.perform(post("/api/rooms")
                        .header(HttpHeaders.AUTHORIZATION, callerAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"Z999","name":"Salle Non Autorisée","building":"B1","capacity":20,"equipmentIds":[]}
                                """))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, callerAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"HACK","name":"Modifiée","building":"B1","capacity":99,"active":false,"equipmentIds":[]}
                                """))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/rooms/{id}", UNKNOWN_ID).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, callerAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Équipement Non Autorisé\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/equipment/{id}", equipmentId)
                        .header(HttpHeaders.AUTHORIZATION, callerAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Modifié\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/equipment/{id}", equipmentId).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden());

        Room reloadedRoom = roomRepository.findById(UUID.fromString(roomId)).orElseThrow();
        Equipment reloadedEquipment = equipmentRepository.findById(UUID.fromString(equipmentId)).orElseThrow();
        assertThat(roomRepository.count()).isEqualTo(roomsBefore);
        assertThat(reloadedRoom.getCode()).isEqualTo("R101");
        assertThat(reloadedRoom.getCapacity()).isEqualTo(30);
        assertThat(reloadedRoom.isActive()).isTrue();
        assertThat(equipmentRepository.count()).isEqualTo(equipmentBefore);
        assertThat(reloadedEquipment.getName()).isEqualTo("Projecteur");
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    void allThreeRolesCanReadRoomsEquipmentAndDeterministicCatalogue(Role role) throws Exception {
        String zoom = security.createEquipmentAsAdmin(adminAuth, "Zoom");
        String lowerHdmi = security.createEquipmentAsAdmin(adminAuth, "hdmi");
        String upperHdmi = security.createEquipmentAsAdmin(adminAuth, "HDMI");
        String audio = security.createEquipmentAsAdmin(adminAuth, "Audio");
        String sortedRoomId = security.createRoomAsAdmin(
                adminAuth, "A001", "Salle Triée", "Alpha", 25, true, zoom, lowerHdmi, upperHdmi, audio);
        String callerAuth = authFor(role);

        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].code").value("A001"))
                .andExpect(jsonPath("$[0].equipment", hasSize(4)))
                .andExpect(jsonPath("$[0].equipment[0].name").value("Audio"))
                .andExpect(jsonPath("$[0].equipment[1].name").value("HDMI"))
                .andExpect(jsonPath("$[0].equipment[2].name").value("hdmi"))
                .andExpect(jsonPath("$[0].equipment[3].name").value("Zoom"));
        mvc.perform(head("/api/rooms").header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isOk());
        mvc.perform(get("/api/rooms/{id}", sortedRoomId).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("A001"));
        mvc.perform(head("/api/rooms/{id}", sortedRoomId).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isOk());

        mvc.perform(get("/api/equipment").header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(5)));
        mvc.perform(head("/api/equipment").header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isOk());
        mvc.perform(get("/api/equipment/{id}", equipmentId).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Projecteur"));
        mvc.perform(head("/api/equipment/{id}", equipmentId).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isOk());
        mvc.perform(get("/api/equipment/{id}", UNKNOWN_ID).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isNotFound());
    }

    @Test
    void adminCanMutateRoomsAndEquipment() throws Exception {
        String newEquipmentId = security.createEquipmentAsAdmin(adminAuth, "Caméra 4K");
        mvc.perform(put("/api/equipment/{id}", newEquipmentId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Caméra HD\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Caméra HD"));

        String newRoomId = security.createRoomAsAdmin(
                adminAuth, "B202", "Salle B202", "Lettres", 40, true, newEquipmentId);
        mvc.perform(put("/api/rooms/{id}", newRoomId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"B202","name":"Salle B202 Modifiée","building":"Lettres","capacity":45,
                                 "active":true,"equipmentIds":[]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.capacity").value(45));

        mvc.perform(delete("/api/rooms/{id}", newRoomId).header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isNoContent());
        mvc.perform(delete("/api/equipment/{id}", newEquipmentId).header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isNoContent());
    }

    @Test
    void anonymousAccessToAllReservationEndpointsIsRejectedWith401WithoutDbChanges() throws Exception {
        long countBefore = reservationRepository.count();

        mvc.perform(get("/api/reservations")).andExpect(status().isUnauthorized());
        mvc.perform(head("/api/reservations")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/reservations/me")).andExpect(status().isUnauthorized());
        mvc.perform(head("/api/reservations/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/reservations/{id}", reservationId)).andExpect(status().isUnauthorized());
        mvc.perform(head("/api/reservations/{id}", reservationId)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/reservations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"roomId":"%s","startAt":"%s"}
                                """.formatted(roomId, FUTURE_START.plus(Duration.ofDays(14)))))
                .andExpect(status().isUnauthorized());
        mvc.perform(put("/api/reservations/{id}", reservationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"roomId":"%s","startAt":"%s"}
                                """.formatted(roomId, FUTURE_START)))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/reservations/{id}", reservationId)).andExpect(status().isUnauthorized());
        mvc.perform(patch("/api/reservations/{id}/cancel", reservationId)).andExpect(status().isUnauthorized());
        mvc.perform(patch("/api/admin/reservations/{id}/revoke", reservationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Motif\"}"))
                .andExpect(status().isUnauthorized());

        assertThat(reservationRepository.count()).isEqualTo(countBefore);
        assertThat(reservationRepository.findById(UUID.fromString(reservationId)).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.CONFIRMED);
    }

    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"STUDENT", "STAFF"})
    void nonAdminCannotPhysicallyDeleteReservation(Role role) throws Exception {
        String callerAuth = authFor(role);

        if (role == Role.STUDENT) {
            mvc.perform(get("/api/reservations").header(HttpHeaders.AUTHORIZATION, callerAuth))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$", hasSize(1)))
                    .andExpect(jsonPath("$[0].id").value(reservationId));
            mvc.perform(get("/api/reservations/me").header(HttpHeaders.AUTHORIZATION, callerAuth))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$", hasSize(1)));
            mvc.perform(head("/api/reservations").header(HttpHeaders.AUTHORIZATION, callerAuth))
                    .andExpect(status().isOk());
            mvc.perform(get("/api/reservations/{id}", reservationId).header(HttpHeaders.AUTHORIZATION, callerAuth))
                    .andExpect(status().isOk());
            mvc.perform(head("/api/reservations/{id}", reservationId).header(HttpHeaders.AUTHORIZATION, callerAuth))
                    .andExpect(status().isOk());
        } else {
            // STAFF n'est pas titulaire de la réservation de STUDENT : isolation stricte
            mvc.perform(get("/api/reservations").header(HttpHeaders.AUTHORIZATION, callerAuth))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$", hasSize(0)));
            mvc.perform(get("/api/reservations/me").header(HttpHeaders.AUTHORIZATION, callerAuth))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$", hasSize(0)));
            mvc.perform(get("/api/reservations/{id}", reservationId).header(HttpHeaders.AUTHORIZATION, callerAuth))
                    .andExpect(status().isForbidden());
            mvc.perform(head("/api/reservations/{id}", reservationId).header(HttpHeaders.AUTHORIZATION, callerAuth))
                    .andExpect(status().isForbidden());
        }

        mvc.perform(delete("/api/reservations/{id}", reservationId).header(HttpHeaders.AUTHORIZATION, callerAuth))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        assertThat(reservationRepository.existsById(UUID.fromString(reservationId))).isTrue();
    }

    @Test
    void legacyPutAndDeleteOnReservationsAreDisabledEvenForAdmin() throws Exception {
        mvc.perform(put("/api/reservations/{id}", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"roomId":"%s","startAt":"%s"}
                                """.formatted(roomId, FUTURE_START)))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/reservations/{id}", reservationId).header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isForbidden());

        assertThat(reservationRepository.existsById(UUID.fromString(reservationId))).isTrue();
    }

    @Test
    void invalidExpiredRevokedAndDisabledSessionsAreRejectedAcrossProtectedEndpoints() throws Exception {
        // 1. Jeton invalide et en-tête malformé
        String invalidToken = "jeton-secret-invalide-ne-pas-exposer";
        String invalidHeader = "Bearer " + invalidToken;

        MvcResult meInvalid = mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, invalidHeader))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message")
                        .value("Session invalide ou expirée. Veuillez vous reconnecter."))
                .andReturn();
        assertThat(meInvalid.getResponse().getContentAsString()).doesNotContain(invalidToken);

        mvc.perform(post("/api/auth/logout").header(HttpHeaders.AUTHORIZATION, invalidHeader))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message")
                        .value("Session invalide ou expirée. Veuillez vous reconnecter."));
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, "Basic abc"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message")
                        .value("Format d'authentification invalide : utilisez « Authorization: Bearer <jeton> »."));

        assertRejectedWith401OnProtectedEndpoints(invalidHeader);

        // 2. Jeton expiré
        User expiringAdmin = security.seedUser("expiring-admin@smartcampus.test", PASSWORD, Role.ADMIN);
        String expiringToken = security.loginAndGetToken(expiringAdmin.getEmail(), PASSWORD);
        String expiringHeader = "Bearer " + expiringToken;
        for (AuthSession session : authSessionRepository.findAll()) {
            if (session.getUser().getId().equals(expiringAdmin.getId())) {
                session.setExpiresAt(Instant.now().minus(5, ChronoUnit.MINUTES));
                authSessionRepository.saveAndFlush(session);
            }
        }
        assertRejectedWith401OnProtectedEndpoints(expiringHeader);

        // 3. Jeton révoqué par logout
        User logoutAdmin = security.seedUser("logout-admin@smartcampus.test", PASSWORD, Role.ADMIN);
        String revokedHeader = security.bearerHeader(logoutAdmin.getEmail(), PASSWORD);
        mvc.perform(post("/api/auth/logout").header(HttpHeaders.AUTHORIZATION, revokedHeader))
                .andExpect(status().isNoContent());
        assertRejectedWith401OnProtectedEndpoints(revokedHeader);

        // 4. Compte désactivé après connexion : 403 contractuel
        User deactivatedUser = security.seedUser("deactivated@smartcampus.test", PASSWORD, Role.ADMIN);
        String deactivatedHeader = security.bearerHeader(deactivatedUser.getEmail(), PASSWORD);
        deactivatedUser.setActive(false);
        userRepository.saveAndFlush(deactivatedUser);

        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, deactivatedHeader))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message")
                        .value("Ce compte est désactivé. Contactez l'administration."));
        mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, deactivatedHeader))
                .andExpect(status().isForbidden());
    }

    @Test
    void unknownRoutesAndDisallowedMethodsAreDeniedByDefault() throws Exception {
        // Routes inconnues ou non exposées
        assertDeniedByDefault(() -> get("/api/unknown"));
        assertDeniedByDefault(() -> get("/error"));
        assertDeniedByDefault(() -> get("/actuator/env"));
        assertDeniedByDefault(() -> get("/api/rooms/a/b"));
        assertDeniedByDefault(() -> get("/api/equipment/a/b"));
        assertDeniedByDefault(() -> get("/api/users/a/b"));

        // Méthodes HTTP non autorisées sur des routes existantes
        assertDeniedByDefault(() -> get("/api/auth/login"));
        assertDeniedByDefault(() -> delete("/api/auth/login"));
        assertDeniedByDefault(() -> post("/actuator/health"));
        assertDeniedByDefault(() -> patch("/api/rooms/{id}", roomId));
        assertDeniedByDefault(() -> delete("/api/rooms"));
        assertDeniedByDefault(() -> post("/api/users/{id}", staffUser.getId()));
        assertDeniedByDefault(() -> patch("/api/equipment/{id}", equipmentId));
    }

    private void assertRejectedWith401OnProtectedEndpoints(String authorizationHeader) throws Exception {
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, authorizationHeader))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/logout").header(HttpHeaders.AUTHORIZATION, authorizationHeader))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/users").header(HttpHeaders.AUTHORIZATION, authorizationHeader))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, authorizationHeader))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, authorizationHeader))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/equipment").header(HttpHeaders.AUTHORIZATION, authorizationHeader))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/reservations").header(HttpHeaders.AUTHORIZATION, authorizationHeader))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/reservations/{id}", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, authorizationHeader))
                .andExpect(status().isUnauthorized());
    }

    private void assertDeniedByDefault(
            Supplier<org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder> requestFactory)
            throws Exception {
        mvc.perform(requestFactory.get()).andExpect(status().isUnauthorized());
        mvc.perform(requestFactory.get().header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isForbidden());
        mvc.perform(requestFactory.get().header(HttpHeaders.AUTHORIZATION, staffAuth))
                .andExpect(status().isForbidden());
        mvc.perform(requestFactory.get().header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isForbidden());
    }

    private String authFor(Role role) {
        return switch (role) {
            case ADMIN -> adminAuth;
            case STAFF -> staffAuth;
            case STUDENT -> studentAuth;
        };
    }

    private User userFor(Role role) {
        return switch (role) {
            case ADMIN -> adminUser;
            case STAFF -> staffUser;
            case STUDENT -> studentUser;
        };
    }
}
