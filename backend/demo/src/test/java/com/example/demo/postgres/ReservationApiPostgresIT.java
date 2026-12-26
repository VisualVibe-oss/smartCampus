package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.example.demo.postgres.DatabaseFixtures.RESERVATION_DURATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Réservations de bout en bout (HTTP → Spring Security → ReservationService → PostgreSQL 17).
 * Tous les appels utilisent de véritables comptes BCrypt et jetons Bearer issus de {@code POST /api/auth/login}.
 */
class ReservationApiPostgresIT extends AbstractPostgresIT {

    private static final String PASSWORD = "SecretPassword123!";

    private AuthenticatedAccount alice;
    private AuthenticatedAccount bob;
    private AuthenticatedAccount admin;
    private UUID room;
    private UUID secondRoom;
    private Instant start;

    @BeforeEach
    void createBaseFixtures() throws Exception {
        alice = authenticateNewUser("alice.martin@univ.test", "Alice Martin", "STUDENT", PASSWORD);
        bob = authenticateNewUser("bob.durand@univ.test", "Bob Durand", "STAFF", PASSWORD);
        admin = authenticateNewUser("admin.campus@univ.test", "Admin Campus", "ADMIN", PASSWORD);
        room = fixtures.room("Sciences", "A101", 30, true);
        secondRoom = fixtures.room("Lettres", "B202", 25, true);
        start = Instant.now().plus(30, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    }

    @Test
    void creatingAValidReservationReturns201WithAnEndExactly168HoursLater() throws Exception {
        mvc.perform(ReservationApiContract.create(alice.authorization(), room, start))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(alice.id().toString()))
                .andExpect(jsonPath("$.roomId").value(room.toString()))
                .andExpect(jsonPath("$.roomCode").value("A101"))
                .andExpect(jsonPath("$.roomBuilding").value("Sciences"))
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.displayStatus").value("CONFIRMED"))
                .andExpect(jsonPath("$.endAt").value(start.plus(RESERVATION_DURATION).toString()));

        assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT EXTRACT(EPOCH FROM (end_at - start_at))::bigint FROM reservations",
                Long.class)).isEqualTo(RESERVATION_DURATION.toSeconds());
    }

    @Test
    void aOneMinuteOverlapReturns409AndLeavesASingleConfirmedReservationWithoutLeakingHolderData() throws Exception {
        createReservation(alice.authorization(), room, start).andExpect(status().isCreated());

        Instant overlapping = start.plus(RESERVATION_DURATION).minus(1, ChronoUnit.MINUTES);
        String conflictBody = createReservation(bob.authorization(), room, overlapping)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andReturn().getResponse().getContentAsString();

        assertNoPersonalDataLeak(conflictBody, alice);
        assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
    }

    @Test
    void adjacentReservationsAreBothAccepted() throws Exception {
        createReservation(alice.authorization(), room, start).andExpect(status().isCreated());
        createReservation(bob.authorization(), room, start.plus(RESERVATION_DURATION))
                .andExpect(status().isCreated());

        assertThat(fixtures.countConfirmed(room)).isEqualTo(2);
    }

    @Test
    void cancellingReleasesTheSlot() throws Exception {
        String id = createdId(createReservation(alice.authorization(), room, start)
                .andExpect(status().isCreated()).andReturn());
        createReservation(bob.authorization(), room, start).andExpect(status().isConflict());

        mvc.perform(ReservationApiContract.cancel(alice.authorization(), id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.displayStatus").value("CANCELLED"))
                .andExpect(jsonPath("$.cancelledAt").isNotEmpty());

        createReservation(bob.authorization(), room, start)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(bob.id().toString()));
        assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations WHERE room_id = ?", Integer.class, room))
                .isEqualTo(2);
    }

    @Test
    void revokingReleasesTheSlot() throws Exception {
        String id = createdId(createReservation(alice.authorization(), room, start)
                .andExpect(status().isCreated()).andReturn());

        mvc.perform(ReservationApiContract.revoke(admin.authorization(), id, "Maintenance"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"))
                .andExpect(jsonPath("$.displayStatus").value("REVOKED"))
                .andExpect(jsonPath("$.revokedBy").value(admin.id().toString()))
                .andExpect(jsonPath("$.revokedAt").isNotEmpty())
                .andExpect(jsonPath("$.revocationReason").value("Maintenance"));

        createReservation(bob.authorization(), room, start.plus(1, ChronoUnit.MINUTES))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(bob.id().toString()));
        assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations WHERE room_id = ?", Integer.class, room))
                .isEqualTo(2);
    }

    /**
     * Scénario SC-32 : deux comptes authentifiés distincts avec deux sessions Bearer distinctes
     * réservent simultanément la même salle sur le même créneau.
     * Résultats obligatoires : 1×201, 1×409, 1 seule réservation CONFIRMED en base avec le titulaire
     * gagnant, et aucune fuite des données personnelles du titulaire dans la réponse 409.
     */
    @Test
    void twoDistinctAuthenticatedUsersRacingOnTheSameSlotYieldOne201One409AndNoPersonalDataLeak() throws Exception {
        List<AuthenticatedAccount> contenders = List.of(alice, bob);
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<HttpAttempt>> futures = new ArrayList<>();
            for (AuthenticatedAccount account : contenders) {
                futures.add(executor.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    MvcResult result = createReservation(account.authorization(), room, start).andReturn();
                    return new HttpAttempt(account, result.getResponse().getStatus(),
                            result.getResponse().getContentAsString());
                }));
            }
            List<HttpAttempt> attempts = collect(futures);

            List<HttpAttempt> winners = attempts.stream().filter(a -> a.status() == 201).toList();
            List<HttpAttempt> conflicts = attempts.stream().filter(a -> a.status() == 409).toList();

            assertThat(winners).as("exactement une création 201 : %s", attempts).hasSize(1);
            assertThat(conflicts).as("exactement un conflit 409 : %s", attempts).hasSize(1);
            assertThat(attempts).noneMatch(a -> a.status() >= 500);

            AuthenticatedAccount winner = winners.get(0).account();
            String conflictBody = conflicts.get(0).body();

            assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
            UUID persistedOwner = jdbc.queryForObject(
                    "SELECT user_id FROM reservations WHERE room_id = ? AND status = 'CONFIRMED'",
                    UUID.class, room);
            assertThat(persistedOwner).isEqualTo(winner.id());
            assertNoPersonalDataLeak(conflictBody, winner);
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Six requêtes réellement concurrentes avec six comptes authentifiés distincts sur le même créneau :
     * 1×201, 5×409, 0×500 et 1 seule réservation CONFIRMED en base.
     */
    @Test
    void concurrentHttpRequestsFromMultipleAuthenticatedAccountsYieldOne201Five409Zero500() throws Exception {
        int count = 6;
        List<AuthenticatedAccount> accounts = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            String role = (i % 3 == 0) ? "ADMIN" : (i % 2 == 0 ? "STAFF" : "STUDENT");
            accounts.add(authenticateNewUser("contender" + i + "@univ.test", "Candidat Num" + i, role, PASSWORD));
        }

        CyclicBarrier barrier = new CyclicBarrier(count);
        ExecutorService executor = Executors.newFixedThreadPool(count);
        try {
            List<Future<HttpAttempt>> futures = new ArrayList<>();
            for (AuthenticatedAccount account : accounts) {
                Callable<HttpAttempt> task = () -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    MvcResult result = createReservation(account.authorization(), room, start).andReturn();
                    return new HttpAttempt(account, result.getResponse().getStatus(),
                            result.getResponse().getContentAsString());
                };
                futures.add(executor.submit(task));
            }
            List<HttpAttempt> attempts = collect(futures);

            List<HttpAttempt> winners = attempts.stream().filter(a -> a.status() == 201).toList();
            List<HttpAttempt> conflicts = attempts.stream().filter(a -> a.status() == 409).toList();

            assertThat(winners).as("résultats : %s", attempts).hasSize(1);
            assertThat(conflicts).as("résultats : %s", attempts).hasSize(count - 1);
            assertThat(attempts).noneMatch(a -> a.status() >= 500);
            assertThat(fixtures.countConfirmed(room)).isEqualTo(1);

            AuthenticatedAccount winner = winners.get(0).account();
            UUID persistedOwner = jdbc.queryForObject(
                    "SELECT user_id FROM reservations WHERE room_id = ? AND status = 'CONFIRMED'",
                    UUID.class, room);
            assertThat(persistedOwner).isEqualTo(winner.id());
            for (HttpAttempt conflict : conflicts) {
                assertNoPersonalDataLeak(conflict.body(), winner);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Annulation par le titulaire et révocation par un ADMIN lancées simultanément sur la même
     * réservation : le verrou pessimiste sur la ligne garantit exactement une transition réussie (200)
     * et un refus propre (409), sans 500 ni état incohérent en base.
     */
    @Test
    void concurrentCancelAndRevokeOnTheSameReservationYieldsOne200AndOne409() throws Exception {
        String id = createdId(createReservation(alice.authorization(), room, start)
                .andExpect(status().isCreated()).andReturn());

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> cancelFuture = executor.submit(() -> {
                barrier.await(30, TimeUnit.SECONDS);
                return mvc.perform(ReservationApiContract.cancel(alice.authorization(), id))
                        .andReturn().getResponse().getStatus();
            });
            Future<Integer> revokeFuture = executor.submit(() -> {
                barrier.await(30, TimeUnit.SECONDS);
                return mvc.perform(ReservationApiContract.revoke(admin.authorization(), id, "Arbitrage admin"))
                        .andReturn().getResponse().getStatus();
            });

            List<Integer> statuses = List.of(cancelFuture.get(60, TimeUnit.SECONDS),
                    revokeFuture.get(60, TimeUnit.SECONDS));

            assertThat(statuses).containsExactlyInAnyOrder(200, 409);

            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT status, cancelled_at, revoked_by, revoked_at FROM reservations WHERE id = ?",
                    UUID.fromString(id));
            String finalStatus = (String) row.get("status");
            assertThat(finalStatus).isIn("CANCELLED", "REVOKED");
            if ("CANCELLED".equals(finalStatus)) {
                assertThat(row.get("cancelled_at")).isNotNull();
                assertThat(row.get("revoked_by")).isNull();
                assertThat(row.get("revoked_at")).isNull();
            } else {
                assertThat(row.get("revoked_by")).isEqualTo(admin.id());
                assertThat(row.get("revoked_at")).isNotNull();
                assertThat(row.get("cancelled_at")).isNull();
            }

            // Dans les deux cas, le créneau est immédiatement libéré.
            createReservation(bob.authorization(), room, start).andExpect(status().isCreated());
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Deux demandes simultanées sur deux salles distinctes pour le même créneau doivent réussir toutes
     * les deux : le verrou par salle ne bloque pas les autres salles.
     */
    @Test
    void twoConcurrentRequestsOnDistinctRoomsAreBothAccepted() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> firstRoomAttempt = executor.submit(() -> {
                barrier.await(30, TimeUnit.SECONDS);
                return createReservation(alice.authorization(), room, start).andReturn().getResponse().getStatus();
            });
            Future<Integer> secondRoomAttempt = executor.submit(() -> {
                barrier.await(30, TimeUnit.SECONDS);
                return createReservation(bob.authorization(), secondRoom, start).andReturn().getResponse().getStatus();
            });

            assertThat(firstRoomAttempt.get(60, TimeUnit.SECONDS)).isEqualTo(201);
            assertThat(secondRoomAttempt.get(60, TimeUnit.SECONDS)).isEqualTo(201);
            assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
            assertThat(fixtures.countConfirmed(secondRoom)).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    // ---- Outils -----------------------------------------------------------------------------------

    private ResultActions createReservation(String authorization, UUID roomId, Instant startAt) throws Exception {
        return mvc.perform(ReservationApiContract.create(authorization, roomId, startAt));
    }

    private static String createdId(MvcResult result) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    private static List<HttpAttempt> collect(List<Future<HttpAttempt>> futures) throws Exception {
        List<HttpAttempt> results = new ArrayList<>();
        for (Future<HttpAttempt> future : futures) {
            results.add(future.get(60, TimeUnit.SECONDS));
        }
        return results;
    }

    private static void assertNoPersonalDataLeak(String responseBody, AuthenticatedAccount holder) {
        assertThat(responseBody)
                .as("le message 409 ne doit exposer aucune donnée personnelle du titulaire")
                .doesNotContainIgnoringCase(holder.email())
                .doesNotContainIgnoringCase(holder.fullName())
                .doesNotContain(holder.id().toString());
    }

    private record HttpAttempt(AuthenticatedAccount account, int status, String body) {
    }
}
