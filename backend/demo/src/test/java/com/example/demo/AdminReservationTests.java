package com.example.demo;

import com.example.demo.entity.Reservation;
import com.example.demo.entity.ReservationStatus;
import com.example.demo.entity.Role;
import com.example.demo.entity.Room;
import com.example.demo.entity.User;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import com.example.demo.service.ReservationService;
import com.jayway.jsonpath.JsonPath;
import jakarta.persistence.EntityManagerFactory;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 23 (SC-42, SC-126, SC-128) : consultation administrative globale des réservations,
 * filtres combinables en base, statut dérivé COMPLETED déterministe, frontières [from, to),
 * RBAC strict, absence de fuite de données sensibles, non-régression historique et absence de N+1.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-admin-reservations-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.properties.hibernate.generate_statistics=true"
})
@Import(AdminReservationTests.TestClockConfig.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminReservationTests {

    private static final String PASSWORD = "AdminResSecret123!";
    private static final Instant BASE_NOW = Instant.parse("2027-02-15T12:00:00Z");

    @TestConfiguration
    static class TestClockConfig {
        @Bean
        @Primary
        MutableClock adminReservationTestClock() {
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
    @Autowired EntityManagerFactory entityManagerFactory;

    private SecurityTestSupport security;
    private User admin;
    private User secondAdmin;
    private User staff;
    private User alice;
    private User bob;
    private String adminAuth;
    private String staffAuth;
    private String aliceAuth;

    private Room roomA;
    private Room roomB;

    @BeforeEach
    void setUp() throws Exception {
        mutableClock.setInstant(BASE_NOW);
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        authSessionRepository.deleteAll();
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();
        userRepository.deleteAll();

        admin = security.seedUser("admin.res@univ.test", PASSWORD, "Admin Principal", Role.ADMIN, true);
        secondAdmin = security.seedUser("admin2.res@univ.test", PASSWORD, "Admin Adjoint", Role.ADMIN, true);
        staff = security.seedUser("staff.res@univ.test", PASSWORD, "Claire Staff", Role.STAFF, true);
        alice = security.seedUser("alice.res@univ.test", PASSWORD, "Alice Martin", Role.STUDENT, true);
        bob = security.seedUser("bob.res@univ.test", PASSWORD, "Bob Durand", Role.STUDENT, true);

        adminAuth = security.bearerHeader(admin.getEmail(), PASSWORD);
        staffAuth = security.bearerHeader(staff.getEmail(), PASSWORD);
        aliceAuth = security.bearerHeader(alice.getEmail(), PASSWORD);

        roomA = seedRoom("A101", "Labo IA", "Sciences", 30, true);
        roomB = seedRoom("B202", "Amphi Lettres", "Lettres", 80, false);
    }

    @Test
    void adminListsAllReservationsAcrossUsersIncludingPastCancelledRevokedWithDeterministicOrder()
            throws Exception {
        // Ancienne réservation terminée (endAt < BASE_NOW)
        Reservation completed = persistReservation(
                roomA, alice,
                BASE_NOW.minus(14, ChronoUnit.DAYS),
                ReservationStatus.CONFIRMED,
                BASE_NOW.minus(20, ChronoUnit.DAYS),
                null, null, null, null);

        // Réservation révoquée (y compris sur une salle désormais inactive)
        Reservation revoked = persistReservation(
                roomB, bob,
                BASE_NOW.minus(3, ChronoUnit.DAYS),
                ReservationStatus.REVOKED,
                BASE_NOW.minus(5, ChronoUnit.DAYS),
                null,
                secondAdmin,
                BASE_NOW.minus(2, ChronoUnit.DAYS),
                "Maintenance électrique");

        // Réservation annulée
        Reservation cancelled = persistReservation(
                roomA, staff,
                BASE_NOW.plus(2, ChronoUnit.DAYS),
                ReservationStatus.CANCELLED,
                BASE_NOW.minus(1, ChronoUnit.DAYS),
                BASE_NOW.minus(6, ChronoUnit.HOURS),
                null, null, null);

        // Deux réservations futures avec même startAt pour vérifier le tie-breaker createdAt DESC, id ASC
        Instant sharedFutureStart = BASE_NOW.plus(10, ChronoUnit.DAYS);
        Reservation confirmedOlderCreated = persistReservation(
                roomA, alice,
                sharedFutureStart,
                ReservationStatus.CONFIRMED,
                BASE_NOW.minus(2, ChronoUnit.HOURS),
                null, null, null, null);
        Reservation confirmedNewerCreated = persistReservation(
                roomB, bob,
                sharedFutureStart,
                ReservationStatus.CONFIRMED,
                BASE_NOW.minus(1, ChronoUnit.HOURS),
                null, null, null, null);

        MvcResult result = mvc.perform(get("/api/admin/reservations")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(5)))
                // Tri déterministe : startAt DESC, createdAt DESC, id ASC
                .andExpect(jsonPath("$[*].id", contains(
                        confirmedNewerCreated.getId().toString(),
                        confirmedOlderCreated.getId().toString(),
                        cancelled.getId().toString(),
                        revoked.getId().toString(),
                        completed.getId().toString())))
                // Vérifie les champs complets d'une réservation CONFIRMED
                .andExpect(jsonPath("$[0].roomId").value(roomB.getId().toString()))
                .andExpect(jsonPath("$[0].roomCode").value("B202"))
                .andExpect(jsonPath("$[0].roomName").value("Amphi Lettres"))
                .andExpect(jsonPath("$[0].roomBuilding").value("Lettres"))
                .andExpect(jsonPath("$[0].userId").value(bob.getId().toString()))
                .andExpect(jsonPath("$[0].userFullName").value("Bob Durand"))
                .andExpect(jsonPath("$[0].userEmail").value("bob.res@univ.test"))
                .andExpect(jsonPath("$[0].status").value("CONFIRMED"))
                .andExpect(jsonPath("$[0].displayStatus").value("CONFIRMED"))
                .andExpect(jsonPath("$[0].cancelledAt").value(nullValue()))
                .andExpect(jsonPath("$[0].revokedAt").value(nullValue()))
                .andExpect(jsonPath("$[0].revokedBy").value(nullValue()))
                .andExpect(jsonPath("$[0].revocationReason").value(nullValue()))
                // Vérifie CANCELLED
                .andExpect(jsonPath("$[2].status").value("CANCELLED"))
                .andExpect(jsonPath("$[2].displayStatus").value("CANCELLED"))
                .andExpect(jsonPath("$[2].userFullName").value("Claire Staff"))
                .andExpect(jsonPath("$[2].userEmail").value("staff.res@univ.test"))
                .andExpect(jsonPath("$[2].cancelledAt").isNotEmpty())
                // Vérifie REVOKED
                .andExpect(jsonPath("$[3].status").value("REVOKED"))
                .andExpect(jsonPath("$[3].displayStatus").value("REVOKED"))
                .andExpect(jsonPath("$[3].revokedBy").value(secondAdmin.getId().toString()))
                .andExpect(jsonPath("$[3].revokedAt").isNotEmpty())
                .andExpect(jsonPath("$[3].revocationReason").value("Maintenance électrique"))
                // Vérifie COMPLETED dérivé (status persisté CONFIRMED, displayStatus COMPLETED)
                .andExpect(jsonPath("$[4].status").value("CONFIRMED"))
                .andExpect(jsonPath("$[4].displayStatus").value("COMPLETED"))
                .andExpect(jsonPath("$[4].userFullName").value("Alice Martin"))
                .andExpect(jsonPath("$[4].userEmail").value("alice.res@univ.test"))
                .andReturn();

        // Vérifie que COMPLETED n'est jamais persisté en base
        Reservation reloaded = reservationRepository.findById(completed.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(ReservationStatus.CONFIRMED);

        // Aucune donnée sensible exposée dans la réponse JSON
        String rawBody = result.getResponse().getContentAsString();
        assertThat(rawBody).doesNotContain("password", "passwordHash", "tokenHash", "refreshToken", "secret");
        List<Map<String, Object>> rows = JsonPath.read(rawBody, "$");
        assertThat(rows).allSatisfy(row -> assertThat(row.keySet()).containsExactlyInAnyOrder(
                "id", "roomId", "roomCode", "roomName", "roomBuilding",
                "userId", "userFullName", "userEmail",
                "startAt", "endAt", "status", "displayStatus",
                "createdAt", "cancelledAt", "revokedAt", "revokedBy", "revocationReason"));

        // HEAD autorisé pour ADMIN
        mvc.perform(head("/api/admin/reservations").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk());
    }

    @Test
    void individualAndCombinedFiltersWorkWithStrictAndLogic() throws Exception {
        Reservation completedAliceRoomA = persistReservation(
                roomA, alice,
                BASE_NOW.minus(14, ChronoUnit.DAYS),
                ReservationStatus.CONFIRMED,
                BASE_NOW.minus(15, ChronoUnit.DAYS),
                null, null, null, null);
        Reservation activeAliceRoomA = persistReservation(
                roomA, alice,
                BASE_NOW.plus(1, ChronoUnit.DAYS),
                ReservationStatus.CONFIRMED,
                BASE_NOW.minus(1, ChronoUnit.HOURS),
                null, null, null, null);
        Reservation cancelledBobRoomA = persistReservation(
                roomA, bob,
                BASE_NOW.plus(10, ChronoUnit.DAYS),
                ReservationStatus.CANCELLED,
                BASE_NOW.minus(2, ChronoUnit.HOURS),
                BASE_NOW.minus(1, ChronoUnit.HOURS),
                null, null, null);
        Reservation revokedBobRoomB = persistReservation(
                roomB, bob,
                BASE_NOW.plus(20, ChronoUnit.DAYS),
                ReservationStatus.REVOKED,
                BASE_NOW.minus(3, ChronoUnit.HOURS),
                null, admin, BASE_NOW.minus(1, ChronoUnit.HOURS), "Motif admin");

        // Filtre par roomId
        mvc.perform(get("/api/admin/reservations")
                        .param("roomId", roomB.getId().toString())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(revokedBobRoomB.getId().toString()));

        // Filtre par userId
        mvc.perform(get("/api/admin/reservations")
                        .param("userId", alice.getId().toString())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[*].id", contains(
                        activeAliceRoomA.getId().toString(),
                        completedAliceRoomA.getId().toString())));

        // Filtre par status persisté CONFIRMED (retourne active ET completed)
        mvc.perform(get("/api/admin/reservations")
                        .param("status", "CONFIRMED")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[*].id", contains(
                        activeAliceRoomA.getId().toString(),
                        completedAliceRoomA.getId().toString())));

        // Filtre par displayStatus=COMPLETED (dérivé uniquement)
        mvc.perform(get("/api/admin/reservations")
                        .param("displayStatus", "COMPLETED")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(completedAliceRoomA.getId().toString()))
                .andExpect(jsonPath("$[0].status").value("CONFIRMED"))
                .andExpect(jsonPath("$[0].displayStatus").value("COMPLETED"));

        // Filtre par displayStatus=CONFIRMED (exclut COMPLETED)
        mvc.perform(get("/api/admin/reservations")
                        .param("displayStatus", "CONFIRMED")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(activeAliceRoomA.getId().toString()));

        // Filtre par displayStatus=CANCELLED et REVOKED
        mvc.perform(get("/api/admin/reservations")
                        .param("displayStatus", "CANCELLED")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(cancelledBobRoomA.getId().toString()));

        mvc.perform(get("/api/admin/reservations")
                        .param("displayStatus", "REVOKED")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(revokedBobRoomB.getId().toString()));

        // Combinaison de plusieurs filtres en logique AND (roomId + userId + status + displayStatus + from + to)
        mvc.perform(get("/api/admin/reservations")
                        .param("roomId", roomA.getId().toString())
                        .param("userId", alice.getId().toString())
                        .param("status", "CONFIRMED")
                        .param("displayStatus", "CONFIRMED")
                        .param("from", BASE_NOW.toString())
                        .param("to", BASE_NOW.plus(5, ChronoUnit.DAYS).toString())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(activeAliceRoomA.getId().toString()));

        // Combinaison contradictoire status=CANCELLED & displayStatus=COMPLETED -> HTTP 200 avec []
        mvc.perform(get("/api/admin/reservations")
                        .param("status", "CANCELLED")
                        .param("displayStatus", "COMPLETED")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$", hasSize(0)));

        // Aucun résultat (roomId inconnu) -> HTTP 200 avec []
        mvc.perform(get("/api/admin/reservations")
                        .param("roomId", UUID.randomUUID().toString())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void exactTemporalBoundariesForCompletedDerivationAndHalfOpenFromToOverlapAreEnforced()
            throws Exception {
        // Réservation A : endAt == BASE_NOW exactement -> doit être COMPLETED
        Instant startEndingExactlyNow = BASE_NOW.minus(ReservationService.RESERVATION_DURATION);
        Reservation endsAtNow = persistReservation(
                roomA, alice,
                startEndingExactlyNow,
                ReservationStatus.CONFIRMED,
                startEndingExactlyNow.minus(1, ChronoUnit.HOURS),
                null, null, null, null);

        // Réservation B : endAt == BASE_NOW + 1 seconde -> doit rester CONFIRMED
        Instant startEndingOneSecondLater = startEndingExactlyNow.plusSeconds(1);
        Reservation endsOneSecondAfterNow = persistReservation(
                roomB, bob,
                startEndingOneSecondLater,
                ReservationStatus.CONFIRMED,
                startEndingOneSecondLater.minus(1, ChronoUnit.HOURS),
                null, null, null, null);

        mvc.perform(get("/api/admin/reservations")
                        .param("displayStatus", "COMPLETED")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(endsAtNow.getId().toString()))
                .andExpect(jsonPath("$[0].displayStatus").value("COMPLETED"));

        mvc.perform(get("/api/admin/reservations")
                        .param("displayStatus", "CONFIRMED")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(endsOneSecondAfterNow.getId().toString()))
                .andExpect(jsonPath("$[0].displayStatus").value("CONFIRMED"));

        // Avance l'horloge d'une seconde : les deux deviennent COMPLETED
        mutableClock.advance(Duration.ofSeconds(1));
        mvc.perform(get("/api/admin/reservations")
                        .param("displayStatus", "COMPLETED")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)));
        mvc.perform(get("/api/admin/reservations")
                        .param("displayStatus", "CONFIRMED")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // Vérification stricte du chevauchement semi-ouvert [from, to) sur endsAtNow : [startEndingExactlyNow, BASE_NOW)
        // from == endAt (BASE_NOW) -> exclut endsAtNow, inclut endsOneSecondAfterNow (endAt = BASE_NOW + 1s > BASE_NOW)
        mvc.perform(get("/api/admin/reservations")
                        .param("from", BASE_NOW.toString())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(endsOneSecondAfterNow.getId().toString()));

        // from == endAt - 1s -> inclut les deux
        mvc.perform(get("/api/admin/reservations")
                        .param("from", BASE_NOW.minusSeconds(1).toString())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)));

        // to == startAt de endsAtNow -> exclut les deux (startAt < to faux)
        mvc.perform(get("/api/admin/reservations")
                        .param("to", startEndingExactlyNow.toString())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // to == startAt + 1s (== startEndingOneSecondLater) -> inclut uniquement endsAtNow
        mvc.perform(get("/api/admin/reservations")
                        .param("to", startEndingOneSecondLater.toString())
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(endsAtNow.getId().toString()));

        // Offset non-UTC valide (+02:00 équivalent à BASE_NOW)
        mvc.perform(get("/api/admin/reservations")
                        .param("from", "2027-02-15T14:00:00+02:00")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(endsOneSecondAfterNow.getId().toString()));
    }

    @Test
    void invalidParametersReturn400WithStructuredApiError() throws Exception {
        // UUID invalides
        mvc.perform(get("/api/admin/reservations")
                        .param("roomId", "not-a-uuid")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.path").value("/api/admin/reservations"));

        mvc.perform(get("/api/admin/reservations")
                        .param("userId", "12345")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        // Statuts invalides (y compris COMPLETED sur le paramètre persisté status)
        mvc.perform(get("/api/admin/reservations")
                        .param("status", "INVALID")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        mvc.perform(get("/api/admin/reservations")
                        .param("status", "COMPLETED")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        mvc.perform(get("/api/admin/reservations")
                        .param("displayStatus", "UNKNOWN")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        // Dates invalides (format erroné ou sans fuseau horaire)
        mvc.perform(get("/api/admin/reservations")
                        .param("from", "not-a-date")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        mvc.perform(get("/api/admin/reservations")
                        .param("from", "2027-02-15T12:00:00")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        mvc.perform(get("/api/admin/reservations")
                        .param("to", "2027-02-15")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        // Intervalle incohérent : from == to et from > to
        mvc.perform(get("/api/admin/reservations")
                        .param("from", "2027-02-15T12:00:00Z")
                        .param("to", "2027-02-15T12:00:00Z")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.path").value("/api/admin/reservations"));

        mvc.perform(get("/api/admin/reservations")
                        .param("from", "2027-02-20T12:00:00Z")
                        .param("to", "2027-02-15T12:00:00Z")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void anonymousStudentStaffAndDisabledAdminAreRejected() throws Exception {
        // Anonyme -> 401 (même avec paramètres invalides : la sécurité passe avant la validation)
        mvc.perform(get("/api/admin/reservations"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.path").value("/api/admin/reservations"));

        mvc.perform(get("/api/admin/reservations").param("roomId", "not-a-uuid"))
                .andExpect(status().isUnauthorized());

        // STUDENT -> 403
        mvc.perform(get("/api/admin/reservations").header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.path").value("/api/admin/reservations"));

        // STAFF -> 403
        mvc.perform(get("/api/admin/reservations")
                        .param("status", "CONFIRMED")
                        .header(HttpHeaders.AUTHORIZATION, staffAuth))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        // ADMIN désactivé -> 403
        User disabledAdmin = security.seedUser("disabled.admin@univ.test", PASSWORD, "Disabled Admin", Role.ADMIN, true);
        String disabledAdminAuth = security.bearerHeader(disabledAdmin.getEmail(), PASSWORD);
        disabledAdmin.setActive(false);
        userRepository.saveAndFlush(disabledAdmin);

        mvc.perform(get("/api/admin/reservations").header(HttpHeaders.AUTHORIZATION, disabledAdminAuth))
                .andExpect(status().isForbidden());
    }

    @Test
    void historicalReservationEndpointsKeepExactContractsAndOwnershipIsolation() throws Exception {
        Reservation aliceRes = persistReservation(
                roomA, alice,
                BASE_NOW.plus(1, ChronoUnit.DAYS),
                ReservationStatus.CONFIRMED,
                BASE_NOW.minus(1, ChronoUnit.HOURS),
                null, null, null, null);
        persistReservation(
                roomB, bob,
                BASE_NOW.plus(2, ChronoUnit.DAYS),
                ReservationStatus.CONFIRMED,
                BASE_NOW.minus(1, ChronoUnit.HOURS),
                null, null, null, null);

        // GET /api/reservations : non-admin ne voit que les siennes, contrat historique sans userEmail/userFullName
        mvc.perform(get("/api/reservations").header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(aliceRes.getId().toString()))
                .andExpect(jsonPath("$[0].userEmail").doesNotExist())
                .andExpect(jsonPath("$[0].userFullName").doesNotExist());

        // GET /api/reservations pour ADMIN : conserve son contrat historique (toutes les réservations, ReservationResponse)
        mvc.perform(get("/api/reservations").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].userEmail").doesNotExist())
                .andExpect(jsonPath("$[0].userFullName").doesNotExist());

        // GET /api/reservations/me : strictement isolé même pour ADMIN
        mvc.perform(get("/api/reservations/me").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // GET /api/reservations/{id} : contrat inchangé
        mvc.perform(get("/api/reservations/{id}", aliceRes.getId())
                        .header(HttpHeaders.AUTHORIZATION, aliceAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(aliceRes.getId().toString()))
                .andExpect(jsonPath("$.userEmail").doesNotExist())
                .andExpect(jsonPath("$.userFullName").doesNotExist());
    }

    @Test
    void sqlStatementCountRemainsConstantAcrossSmallAndLargeDatasetsNoNPlusOne() throws Exception {
        // Jeu de données 1 : 2 réservations (dont 1 révoquée) sur 2 salles et 2 titulaires
        persistReservation(roomA, alice, BASE_NOW.plus(1, ChronoUnit.DAYS),
                ReservationStatus.CONFIRMED, BASE_NOW, null, null, null, null);
        persistReservation(roomB, bob, BASE_NOW.plus(2, ChronoUnit.DAYS),
                ReservationStatus.REVOKED, BASE_NOW, null, secondAdmin, BASE_NOW, "Raison 1");

        long smallDatasetQueries = measureAdminReservationsSqlCount(2);

        // Jeu de données 2 : ajoute 10 réservations supplémentaires sur de nouvelles salles et nouveaux utilisateurs
        for (int i = 0; i < 10; i++) {
            Room extraRoom = seedRoom("C" + (100 + i), "Salle Extra " + i, "Bat" + (i % 3), 25, true);
            User extraUser = security.seedUser("extra" + i + "@univ.test", PASSWORD, "User " + i, Role.STUDENT, true);
            ReservationStatus status = (i % 3 == 0) ? ReservationStatus.REVOKED
                    : (i % 3 == 1 ? ReservationStatus.CANCELLED : ReservationStatus.CONFIRMED);
            persistReservation(
                    extraRoom,
                    extraUser,
                    BASE_NOW.plus(10 + i * 8L, ChronoUnit.DAYS),
                    status,
                    BASE_NOW.minus(i, ChronoUnit.MINUTES),
                    status == ReservationStatus.CANCELLED ? BASE_NOW : null,
                    status == ReservationStatus.REVOKED ? (i % 2 == 0 ? admin : secondAdmin) : null,
                    status == ReservationStatus.REVOKED ? BASE_NOW : null,
                    status == ReservationStatus.REVOKED ? "Motif " + i : null);
        }

        long largeDatasetQueries = measureAdminReservationsSqlCount(12);

        // Nombre de requêtes SQL constant (1 requête auth session + 1 requête reservations join fetch room/user/revokedBy)
        assertThat(smallDatasetQueries).isLessThanOrEqualTo(3);
        assertThat(largeDatasetQueries).isEqualTo(smallDatasetQueries);
    }

    private long measureAdminReservationsSqlCount(int expectedSize) throws Exception {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();

        mvc.perform(get("/api/admin/reservations").header(HttpHeaders.AUTHORIZATION, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(expectedSize)));

        return statistics.getPrepareStatementCount();
    }

    private Room seedRoom(String code, String name, String building, int capacity, boolean active) {
        Room room = new Room();
        room.setCode(code);
        room.setName(name);
        room.setBuilding(building);
        room.setCapacity(capacity);
        room.setActive(active);
        return roomRepository.saveAndFlush(room);
    }

    private Reservation persistReservation(
            Room room,
            User user,
            Instant startAt,
            ReservationStatus status,
            Instant createdAt,
            Instant cancelledAt,
            User revokedBy,
            Instant revokedAt,
            String revocationReason) {
        Reservation reservation = new Reservation();
        reservation.setRoom(room);
        reservation.setUser(user);
        reservation.setStartAt(startAt);
        reservation.setEndAt(startAt.plus(ReservationService.RESERVATION_DURATION));
        reservation.setStatus(status);
        reservation.setCreatedAt(createdAt);
        reservation.setCancelledAt(cancelledAt);
        reservation.setRevokedBy(revokedBy);
        reservation.setRevokedAt(revokedAt);
        reservation.setRevocationReason(revocationReason);
        return reservationRepository.saveAndFlush(reservation);
    }
}
