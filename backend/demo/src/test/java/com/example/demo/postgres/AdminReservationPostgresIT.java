package com.example.demo.postgres;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 23 (SC-42, SC-126, SC-128) : tests d'intégration PostgreSQL 17 réels pour
 * {@code GET /api/admin/reservations} (RBAC, visibilité globale y compris anciennes/annulées/révoquées,
 * filtres combinables en base, statut dérivé COMPLETED sans persistance, chevauchement [from, to)
 * et non-régression des endpoints historiques).
 */
class AdminReservationPostgresIT extends AbstractPostgresIT {

    private static final String PASSWORD = "AdminResPg123!";

    private AuthenticatedAccount admin;
    private AuthenticatedAccount staff;
    private AuthenticatedAccount alice;
    private AuthenticatedAccount bob;

    private UUID roomA;
    private UUID roomB;

    @BeforeEach
    void createFixtures() throws Exception {
        admin = authenticateNewUser("admin.respg@univ.test", "Admin PG", "ADMIN", PASSWORD);
        staff = authenticateNewUser("staff.respg@univ.test", "Staff PG", "STAFF", PASSWORD);
        alice = authenticateNewUser("alice.respg@univ.test", "Alice PG", "STUDENT", PASSWORD);
        bob = authenticateNewUser("bob.respg@univ.test", "Bob PG", "STUDENT", PASSWORD);

        roomA = fixtures.room("Sciences", "S101", "Labo PG", 30, true);
        roomB = fixtures.room("Lettres", "L202", "Amphi PG", 80, false);
    }

    @Test
    void adminListsAllReservationsIncludingPastAndFilteredCombinationsOnPostgresql() throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Instant pastStart = now.minus(21, ChronoUnit.DAYS);
        Instant futureStart1 = now.plus(5, ChronoUnit.DAYS);
        Instant futureStart2 = now.plus(15, ChronoUnit.DAYS);
        Instant futureStart3 = now.plus(30, ChronoUnit.DAYS);

        UUID completedId = fixtures.confirmed(roomA, alice.id(), pastStart);
        UUID confirmedId = fixtures.confirmed(roomA, alice.id(), futureStart1);
        UUID cancelledId = fixtures.cancelled(roomA, bob.id(), futureStart2);
        UUID revokedId = fixtures.revoked(roomB, bob.id(), futureStart3, admin.id(), "Travaux PostgreSQL");

        // Liste complète ADMIN : toutes les réservations triées startAt DESC
        MvcResult fullList = mvc.perform(get("/api/admin/reservations")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(4)))
                .andExpect(jsonPath("$[*].id", contains(
                        revokedId.toString(),
                        cancelledId.toString(),
                        confirmedId.toString(),
                        completedId.toString())))
                .andExpect(jsonPath("$[0].roomCode").value("L202"))
                .andExpect(jsonPath("$[0].userFullName").value("Bob PG"))
                .andExpect(jsonPath("$[0].userEmail").value("bob.respg@univ.test"))
                .andExpect(jsonPath("$[0].status").value("REVOKED"))
                .andExpect(jsonPath("$[0].displayStatus").value("REVOKED"))
                .andExpect(jsonPath("$[0].revokedBy").value(admin.id().toString()))
                .andExpect(jsonPath("$[0].revocationReason").value("Travaux PostgreSQL"))
                .andExpect(jsonPath("$[3].status").value("CONFIRMED"))
                .andExpect(jsonPath("$[3].displayStatus").value("COMPLETED"))
                .andExpect(jsonPath("$[3].userFullName").value("Alice PG"))
                .andExpect(jsonPath("$[3].userEmail").value("alice.respg@univ.test"))
                .andReturn();

        // Aucune donnée sensible exposée
        assertThat(fullList.getResponse().getContentAsString())
                .doesNotContain("password", "passwordHash", "tokenHash", "refreshToken");

        // COMPLETED jamais persisté en base PostgreSQL
        assertThat(jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?", String.class, completedId))
                .isEqualTo("CONFIRMED");

        // Filtre displayStatus=COMPLETED directement en SQL PostgreSQL
        mvc.perform(get("/api/admin/reservations")
                        .param("displayStatus", "COMPLETED")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(completedId.toString()));

        // Filtre displayStatus=CONFIRMED (exclut COMPLETED)
        mvc.perform(get("/api/admin/reservations")
                        .param("displayStatus", "CONFIRMED")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(confirmedId.toString()));

        // Combinaison roomId + userId + status + [from, to)
        mvc.perform(get("/api/admin/reservations")
                        .param("roomId", roomA.toString())
                        .param("userId", alice.id().toString())
                        .param("status", "CONFIRMED")
                        .param("from", futureStart1.plus(1, ChronoUnit.DAYS).toString())
                        .param("to", futureStart1.plus(2, ChronoUnit.DAYS).toString())
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(confirmedId.toString()));

        // Chevauchement [from, to) aux frontières exactes : from == endAt exclut la réservation
        Instant confirmedEnd = futureStart1.plus(DatabaseFixtures.RESERVATION_DURATION);
        mvc.perform(get("/api/admin/reservations")
                        .param("roomId", roomA.toString())
                        .param("userId", alice.id().toString())
                        .param("from", confirmedEnd.toString())
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // Non-régression des endpoints historiques
        mvc.perform(ReservationApiContract.listMine(alice.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].userEmail").doesNotExist());
        mvc.perform(ReservationApiContract.listAll(admin.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(4)))
                .andExpect(jsonPath("$[0].userEmail").doesNotExist());
    }

    @Test
    void rbacAndValidationAreEnforcedOnPostgresql() throws Exception {
        // Anonyme -> 401
        mvc.perform(get("/api/admin/reservations"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));

        // STUDENT et STAFF -> 403
        mvc.perform(get("/api/admin/reservations").header(HttpHeaders.AUTHORIZATION, alice.authorization()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
        mvc.perform(get("/api/admin/reservations").header(HttpHeaders.AUTHORIZATION, staff.authorization()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));

        // Paramètres invalides -> 400
        mvc.perform(get("/api/admin/reservations")
                        .param("roomId", "invalid-uuid")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
        mvc.perform(get("/api/admin/reservations")
                        .param("status", "COMPLETED")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
        mvc.perform(get("/api/admin/reservations")
                        .param("from", "2027-05-10T00:00:00Z")
                        .param("to", "2027-05-01T00:00:00Z")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }
}
