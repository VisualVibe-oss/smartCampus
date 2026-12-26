package com.example.demo;

import com.example.demo.dto.ReservationRevokeRequest;
import com.example.demo.entity.Reservation;
import com.example.demo.entity.ReservationStatus;
import com.example.demo.entity.Role;
import com.example.demo.entity.User;
import com.example.demo.exception.ConflictException;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import com.example.demo.service.ReservationService;
import com.jayway.jsonpath.JsonPath;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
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
 * Mission 06 (SC-192, SC-29, SC-30, SC-31, SC-33, SC-35, SC-36, SC-37, SC-43, SC-44, SC-56) :
 * sécurité complète, isolation de propriété et cycle de vie déterministe des réservations.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-reservation-lifecycle-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@Import(ReservationLifecycleSecurityTests.TestClockConfig.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ReservationLifecycleSecurityTests {

    private static final String PASSWORD = "SecretPassword123!";
    private static final String UNKNOWN_ID = "00000000-0000-0000-0000-000000000000";
    private static final Instant BASE_NOW = Instant.parse("2027-01-10T08:00:00Z");

    @TestConfiguration
    static class TestClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(BASE_NOW);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired MutableClock mutableClock;
    @Autowired UserRepository userRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired RoomRepository roomRepository;
    @Autowired ReservationRepository reservationRepository;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired ReservationService reservationService;

    private SecurityTestSupport security;

    private User adminUser;
    private User staffUser;
    private User studentOne;
    private User studentTwo;
    private String adminAuth;
    private String staffAuth;
    private String studentOneAuth;
    private String studentTwoAuth;

    private String roomId;
    private String secondRoomId;

    @BeforeEach
    void setUp() throws Exception {
        mutableClock.setInstant(BASE_NOW);
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        authSessionRepository.deleteAll();
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();
        userRepository.deleteAll();

        adminUser = security.seedUser("admin@campus.test", PASSWORD, "Admin Campus", Role.ADMIN, true);
        staffUser = security.seedUser("staff@campus.test", PASSWORD, "Staff Campus", Role.STAFF, true);
        studentOne = security.seedUser("etudiant1@campus.test", PASSWORD, "Étudiant Un", Role.STUDENT, true);
        studentTwo = security.seedUser("etudiant2@campus.test", PASSWORD, "Étudiant Deux", Role.STUDENT, true);

        adminAuth = security.bearerHeader(adminUser.getEmail(), PASSWORD);
        staffAuth = security.bearerHeader(staffUser.getEmail(), PASSWORD);
        studentOneAuth = security.bearerHeader(studentOne.getEmail(), PASSWORD);
        studentTwoAuth = security.bearerHeader(studentTwo.getEmail(), PASSWORD);

        roomId = security.createRoomAsAdmin(adminAuth, "A101", "Salle Alpha", "Sciences", 30, true);
        secondRoomId = security.createRoomAsAdmin(adminAuth, "B202", "Salle Beta", "Lettres", 20, true);
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    void createDerivesOwnerFromPrincipalAndComputesExact168HoursForAllRoles(Role role) throws Exception {
        Instant startAt = BASE_NOW.plus(Duration.ofHours(2));
        Instant expectedEndAt = startAt.plus(Duration.ofHours(168));
        User expectedHolder = userFor(role);

        mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, authFor(role))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload(roomId, startAt)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(expectedHolder.getId().toString()))
                .andExpect(jsonPath("$.roomId").value(roomId))
                .andExpect(jsonPath("$.roomCode").value("A101"))
                .andExpect(jsonPath("$.roomName").value("Salle Alpha"))
                .andExpect(jsonPath("$.roomBuilding").value("Sciences"))
                .andExpect(jsonPath("$.startAt").value(startAt.toString()))
                .andExpect(jsonPath("$.endAt").value(expectedEndAt.toString()))
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.displayStatus").value("CONFIRMED"))
                .andExpect(jsonPath("$.createdAt").value(BASE_NOW.toString()))
                .andExpect(jsonPath("$.cancelledAt").doesNotExist())
                .andExpect(jsonPath("$.revokedBy").doesNotExist())
                .andExpect(jsonPath("$.revokedAt").doesNotExist())
                .andExpect(jsonPath("$.user").doesNotExist())
                .andExpect(jsonPath("$.room").doesNotExist());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"userId\":\"00000000-0000-0000-0000-000000000001\"",
            "\"revokedBy\":\"00000000-0000-0000-0000-000000000001\"",
            "\"status\":\"REVOKED\"",
            "\"endAt\":\"2027-02-01T00:00:00Z\"",
            "\"cancelledAt\":\"2027-01-10T09:00:00Z\"",
            "\"revokedAt\":\"2027-01-10T09:00:00Z\"",
            "\"revocationReason\":\"Tentative\""
    })
    void createRejectsForbiddenServerControlledFieldsWithoutPersisting(String forbiddenField) throws Exception {
        long countBefore = reservationRepository.count();
        String payload = """
                {"roomId":"%s","startAt":"%s",%s}
                """.formatted(roomId, BASE_NOW.plus(Duration.ofHours(1)), forbiddenField);

        mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, studentOneAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        // Même un ADMIN ne peut pas injecter userId ou des champs serveur à la création
        mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isBadRequest());

        assertThat(reservationRepository.count()).isEqualTo(countBefore);
    }

    @Test
    void timeBoundariesRejectPastStartAndOneMinuteOverlapAndAllowAdjacentSlots() throws Exception {
        // Date strictement passée -> 400
        mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, studentOneAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload(roomId, BASE_NOW.minusSeconds(1))))
                .andExpect(status().isBadRequest());
        assertThat(reservationRepository.count()).isZero();

        // Date égale à now + 168h (slot [T+168h, T+336h]) -> autorisée
        Instant secondStart = BASE_NOW.plus(Duration.ofHours(168));
        createReservation(studentOneAuth, roomId, secondStart);

        // Créneau adjacent juste avant : [T, T+168h] (endAt == secondStart) -> autorisé
        createReservation(studentTwoAuth, roomId, BASE_NOW);

        // Créneau adjacent juste après : [T+336h, T+504h] (startAt == secondEnd) -> autorisé
        createReservation(staffAuth, roomId, secondStart.plus(Duration.ofHours(168)));

        // Chevauchement d'une seule minute -> 409 sans fuite des données du titulaire
        MvcResult conflictResult = mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload(roomId, secondStart.minusSeconds(60))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andReturn();
        String body = conflictResult.getResponse().getContentAsString();
        assertThat(body).doesNotContain(studentOne.getEmail());
        assertThat(body).doesNotContain(studentOne.getFullName());
        assertThat(body).doesNotContain(studentOne.getId().toString());
        assertThat(reservationRepository.count()).isEqualTo(3);
    }

    @Test
    void isolationBetweenTwoStudentsStaffAndAdminOnListMeAndDetailEndpoints() throws Exception {
        Instant slot1 = BASE_NOW.plus(Duration.ofHours(1));
        Instant slot2 = slot1.plus(Duration.ofHours(168));
        Instant slot3 = slot2.plus(Duration.ofHours(168));

        String resStudent1 = createReservation(studentOneAuth, roomId, slot1);
        String resStudent2 = createReservation(studentTwoAuth, roomId, slot2);
        String resStaff = createReservation(staffAuth, roomId, slot3);
        String resAdmin = createReservation(adminAuth, secondRoomId, slot1);

        // Étudiant 1 ne voit que sa réservation
        mvc.perform(get("/api/reservations").header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(resStudent1));
        mvc.perform(get("/api/reservations/me").header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(resStudent1));

        // Étudiant 2 ne voit que sa réservation et reçoit 403 sur celles d'autrui
        mvc.perform(get("/api/reservations").header(HttpHeaders.AUTHORIZATION, studentTwoAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(resStudent2));
        mvc.perform(get("/api/reservations/{id}", resStudent1).header(HttpHeaders.AUTHORIZATION, studentTwoAuth))
                .andExpect(status().isForbidden());
        mvc.perform(head("/api/reservations/{id}", resStudent1).header(HttpHeaders.AUTHORIZATION, studentTwoAuth))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/reservations/{id}", resStaff).header(HttpHeaders.AUTHORIZATION, studentTwoAuth))
                .andExpect(status().isForbidden());

        // STAFF ne voit que sa réservation et reçoit 403 sur celles des étudiants
        mvc.perform(get("/api/reservations").header(HttpHeaders.AUTHORIZATION, staffAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(resStaff));
        mvc.perform(get("/api/reservations/me").header(HttpHeaders.AUTHORIZATION, staffAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(resStaff));
        mvc.perform(get("/api/reservations/{id}", resStudent1).header(HttpHeaders.AUTHORIZATION, staffAuth))
                .andExpect(status().isForbidden());
        mvc.perform(head("/api/reservations/{id}", resStudent1).header(HttpHeaders.AUTHORIZATION, staffAuth))
                .andExpect(status().isForbidden());

        // Ressource inexistante -> 404 pour utilisateur authentifié
        mvc.perform(get("/api/reservations/{id}", UNKNOWN_ID).header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isNotFound());
        mvc.perform(head("/api/reservations/{id}", UNKNOWN_ID).header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isNotFound());

        // ADMIN voit toutes les réservations sur GET /api/reservations,
        // mais UNIQUEMENT les siennes sur GET /api/reservations/me
        mvc.perform(get("/api/reservations").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(4)));
        mvc.perform(get("/api/reservations/me").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(resAdmin))
                .andExpect(jsonPath("$[0].userId").value(adminUser.getId().toString()));
        mvc.perform(head("/api/reservations/me").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk());
        mvc.perform(get("/api/reservations/{id}", resStudent1).header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(studentOne.getId().toString()));
    }

    @Test
    void cancellationIsRestrictedToHolderPreservesHistoryAndFreesSlotImmediately() throws Exception {
        Instant startAt = BASE_NOW.plus(Duration.ofHours(1));
        String reservationId = createReservation(studentOneAuth, roomId, startAt);

        // Autre étudiant, STAFF et même ADMIN non-titulaire reçoivent 403
        for (String otherAuth : List.of(studentTwoAuth, staffAuth, adminAuth)) {
            mvc.perform(patch("/api/reservations/{id}/cancel", reservationId)
                            .header(HttpHeaders.AUTHORIZATION, otherAuth))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.status").value(403));
        }
        Reservation stillConfirmed = reservationRepository.findById(UUID.fromString(reservationId)).orElseThrow();
        assertThat(stillConfirmed.getStatus()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(stillConfirmed.getCancelledAt()).isNull();

        // Annulation autorisée par le titulaire pendant la réservation (réservation en cours)
        Instant duringReservation = startAt.plus(Duration.ofHours(24));
        mutableClock.setInstant(duringReservation);

        mvc.perform(patch("/api/reservations/{id}/cancel", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.displayStatus").value("CANCELLED"))
                .andExpect(jsonPath("$.cancelledAt").value(duringReservation.toString()));

        // Double annulation refusée (409) sans modifier cancelledAt
        mutableClock.advance(Duration.ofMinutes(10));
        mvc.perform(patch("/api/reservations/{id}/cancel", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isConflict());
        assertThat(reservationRepository.findById(UUID.fromString(reservationId)).orElseThrow().getCancelledAt())
                .isEqualTo(duringReservation);

        // Révocation d'une réservation déjà annulée refusée (409)
        mvc.perform(patch("/api/admin/reservations/{id}/revoke", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Trop tard\"}"))
                .andExpect(status().isConflict());
        assertThat(reservationRepository.findById(UUID.fromString(reservationId)).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.CANCELLED);

        // Libération immédiate du créneau : un autre utilisateur peut réserver sur le créneau libéré
        String newReservationId = createReservation(studentTwoAuth, roomId, duringReservation.plus(Duration.ofHours(1)));
        assertThat(newReservationId).isNotEqualTo(reservationId);

        // Conservation de l'historique : la réservation annulée reste visible dans /me
        mvc.perform(get("/api/reservations/me").header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(reservationId))
                .andExpect(jsonPath("$[0].status").value("CANCELLED"))
                .andExpect(jsonPath("$[0].displayStatus").value("CANCELLED"));
    }

    @Test
    void adminRevocationEnforcesRoleDerivesPrincipalPreservesHistoryAndFreesSlot() throws Exception {
        Instant startAt = BASE_NOW.plus(Duration.ofHours(2));
        String reservationId = createReservation(studentOneAuth, roomId, startAt);

        // STUDENT et STAFF ne peuvent pas révoquer -> 403 + base intacte
        for (String nonAdminAuth : List.of(studentOneAuth, studentTwoAuth, staffAuth)) {
            mvc.perform(patch("/api/admin/reservations/{id}/revoke", reservationId)
                            .header(HttpHeaders.AUTHORIZATION, nonAdminAuth)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reason\":\"Tentative\"}"))
                    .andExpect(status().isForbidden());
        }
        assertThat(reservationRepository.findById(UUID.fromString(reservationId)).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.CONFIRMED);

        // Tentative de forger revokedBy par ADMIN -> 400 + base intacte
        mvc.perform(patch("/api/admin/reservations/{id}/revoke", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"revokedBy":"%s","reason":"Usurpation"}
                                """.formatted(staffUser.getId())))
                .andExpect(status().isBadRequest());

        // Motif trop long (> 1000 caractères) -> 400 + base intacte
        mvc.perform(patch("/api/admin/reservations/{id}/revoke", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + "x".repeat(1001) + "\"}"))
                .andExpect(status().isBadRequest());
        assertThat(reservationRepository.findById(UUID.fromString(reservationId)).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.CONFIRMED);

        // Révocation valide par ADMIN pendant que la réservation est en cours
        Instant revokeTime = startAt.plus(Duration.ofHours(10));
        mutableClock.setInstant(revokeTime);

        mvc.perform(patch("/api/admin/reservations/{id}/revoke", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"  Maintenance urgente  \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"))
                .andExpect(jsonPath("$.displayStatus").value("REVOKED"))
                .andExpect(jsonPath("$.revokedBy").value(adminUser.getId().toString()))
                .andExpect(jsonPath("$.revokedAt").value(revokeTime.toString()))
                .andExpect(jsonPath("$.revocationReason").value("Maintenance urgente"));

        // Double révocation et annulation post-révocation refusées (409)
        mvc.perform(patch("/api/admin/reservations/{id}/revoke", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Deuxième tentative\"}"))
                .andExpect(status().isConflict());
        mvc.perform(patch("/api/reservations/{id}/cancel", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isConflict());

        // L'ancien titulaire voit la réservation révoquée avec date et motif dans son historique
        mvc.perform(get("/api/reservations/me").header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].status").value("REVOKED"))
                .andExpect(jsonPath("$[0].displayStatus").value("REVOKED"))
                .andExpect(jsonPath("$[0].revokedAt").value(revokeTime.toString()))
                .andExpect(jsonPath("$[0].revocationReason").value("Maintenance urgente"));

        // Le créneau est immédiatement libéré pour une nouvelle réservation
        createReservation(studentTwoAuth, roomId, revokeTime.plus(Duration.ofHours(1)));
        assertThat(reservationRepository.count()).isEqualTo(2);

        // Révocation sans motif (corps vide) autorisée
        String secondResId = createReservation(staffAuth, secondRoomId, revokeTime.plus(Duration.ofHours(2)));
        mvc.perform(patch("/api/admin/reservations/{id}/revoke", secondResId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"))
                .andExpect(jsonPath("$.revokedBy").value(adminUser.getId().toString()))
                .andExpect(jsonPath("$.revocationReason").doesNotExist());
    }

    @Test
    void completedStateIsDerivedAtExactEndAtAndBlocksCancelAndRevokeWithoutMutatingDbEnum() throws Exception {
        Instant startAt = BASE_NOW;
        Instant endAt = startAt.plus(Duration.ofHours(168));
        String reservationId = createReservation(studentOneAuth, roomId, startAt);

        // 1 seconde avant la fin : toujours CONFIRMED
        mutableClock.setInstant(endAt.minusSeconds(1));
        mvc.perform(get("/api/reservations/{id}", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.displayStatus").value("CONFIRMED"));

        // À l'instant exact now == endAt : displayStatus dérivé à COMPLETED, base toujours CONFIRMED
        mutableClock.setInstant(endAt);
        mvc.perform(get("/api/reservations/{id}", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.displayStatus").value("COMPLETED"));
        mvc.perform(get("/api/reservations/me").header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("CONFIRMED"))
                .andExpect(jsonPath("$[0].displayStatus").value("COMPLETED"));

        // Annulation et révocation refusées à now == endAt (409)
        mvc.perform(patch("/api/reservations/{id}/cancel", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isConflict());
        mvc.perform(patch("/api/admin/reservations/{id}/revoke", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Après échéance\"}"))
                .andExpect(status().isConflict());

        // Après endAt : toujours COMPLETED dérivé, jamais persisté en COMPLETED dans ReservationStatus
        mutableClock.advance(Duration.ofDays(2));
        mvc.perform(patch("/api/reservations/{id}/cancel", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isConflict());
        mvc.perform(patch("/api/admin/reservations/{id}/revoke", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isConflict());

        Reservation persisted = reservationRepository.findById(UUID.fromString(reservationId)).orElseThrow();
        assertThat(persisted.getStatus()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(persisted.getCancelledAt()).isNull();
        assertThat(persisted.getRevokedBy()).isNull();
        assertThat(persisted.getRevokedAt()).isNull();
    }

    @Test
    void reactivationAndLegacyMutationsViaPutOrDeleteAreBlockedForEveryRole() throws Exception {
        String reservationId = createReservation(studentOneAuth, roomId, BASE_NOW.plus(Duration.ofHours(1)));
        mvc.perform(patch("/api/reservations/{id}/cancel", reservationId)
                        .header(HttpHeaders.AUTHORIZATION, studentOneAuth))
                .andExpect(status().isOk());

        for (String auth : List.of(studentOneAuth, staffAuth, adminAuth)) {
            mvc.perform(put("/api/reservations/{id}", reservationId)
                            .header(HttpHeaders.AUTHORIZATION, auth)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"roomId":"%s","startAt":"%s","status":"CONFIRMED"}
                                    """.formatted(roomId, BASE_NOW.plus(Duration.ofHours(1)))))
                    .andExpect(status().isForbidden());
            mvc.perform(delete("/api/reservations/{id}", reservationId)
                            .header(HttpHeaders.AUTHORIZATION, auth))
                    .andExpect(status().isForbidden());
        }

        Reservation persisted = reservationRepository.findById(UUID.fromString(reservationId)).orElseThrow();
        assertThat(persisted.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
    }

    @Test
    void concurrentCancelAndRevokeAllowsExactlyOneTransitionOnH2() throws Exception {
        String reservationId = createReservation(studentOneAuth, roomId, BASE_NOW.plus(Duration.ofHours(1)));
        UUID uuid = UUID.fromString(reservationId);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> cancelTask = pool.submit(() -> {
                ready.countDown();
                awaitQuietly(start);
                try {
                    reservationService.cancel(uuid, studentOne);
                    successes.incrementAndGet();
                } catch (ConflictException expected) {
                    conflicts.incrementAndGet();
                }
            });
            Future<?> revokeTask = pool.submit(() -> {
                ready.countDown();
                awaitQuietly(start);
                try {
                    reservationService.revoke(uuid, new ReservationRevokeRequest("Concurrence"), adminUser);
                    successes.incrementAndGet();
                } catch (ConflictException expected) {
                    conflicts.incrementAndGet();
                }
            });

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            cancelTask.get(10, TimeUnit.SECONDS);
            revokeTask.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(successes.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(1);

        Reservation persisted = reservationRepository.findById(uuid).orElseThrow();
        if (persisted.getStatus() == ReservationStatus.CANCELLED) {
            assertThat(persisted.getCancelledAt()).isNotNull();
            assertThat(persisted.getRevokedAt()).isNull();
            assertThat(persisted.getRevocationReason()).isNull();
        } else {
            assertThat(persisted.getStatus()).isEqualTo(ReservationStatus.REVOKED);
            assertThat(persisted.getRevokedAt()).isNotNull();
            assertThat(persisted.getCancelledAt()).isNull();
        }
    }

    private String createReservation(String authorization, String targetRoomId, Instant startAt) throws Exception {
        MvcResult result = mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, authorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload(targetRoomId, startAt)))
                .andExpect(status().isCreated())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    private String createPayload(String targetRoomId, Instant startAt) {
        return """
                {"roomId":"%s","startAt":"%s"}
                """.formatted(targetRoomId, startAt);
    }

    private String authFor(Role role) {
        return switch (role) {
            case ADMIN -> adminAuth;
            case STAFF -> staffAuth;
            case STUDENT -> studentOneAuth;
        };
    }

    private User userFor(Role role) {
        return switch (role) {
            case ADMIN -> adminUser;
            case STAFF -> staffUser;
            case STUDENT -> studentOne;
        };
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }
}
