package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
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
 * Réservations de bout en bout (HTTP → service → PostgreSQL 17).
 * Toute la construction des requêtes passe par {@link ReservationApiContract}.
 */
class ReservationApiPostgresIT extends AbstractPostgresIT {

    private UUID student;
    private UUID admin;
    private UUID room;
    private Instant start;

    @BeforeEach
    void createBaseFixtures() {
        student = fixtures.user("etudiant@univ.test", "STUDENT");
        admin = fixtures.user("admin@univ.test", "ADMIN");
        room = fixtures.room("Sciences", "A101", 30, true);
        // Dans le futur (le service refuse un début dans le passé) et à la seconde près.
        start = Instant.now().plus(30, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    }

    @Test
    void creatingAValidReservationReturns201WithAnEndExactly168HoursLater() throws Exception {
        mvc.perform(ReservationApiContract.create(null, room, student, start))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.endAt").value(start.plus(RESERVATION_DURATION).toString()));

        assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT EXTRACT(EPOCH FROM (end_at - start_at))::bigint FROM reservations",
                Long.class)).isEqualTo(RESERVATION_DURATION.toSeconds());
    }

    @Test
    void aOneMinuteOverlapReturns409AndLeavesASingleConfirmedReservation() throws Exception {
        createReservation(start).andExpect(status().isCreated());

        Instant overlapping = start.plus(RESERVATION_DURATION).minus(1, ChronoUnit.MINUTES);
        createReservation(overlapping)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));

        assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
    }

    @Test
    void adjacentReservationsAreBothAccepted() throws Exception {
        createReservation(start).andExpect(status().isCreated());
        createReservation(start.plus(RESERVATION_DURATION)).andExpect(status().isCreated());

        assertThat(fixtures.countConfirmed(room)).isEqualTo(2);
    }

    @Test
    void cancellingReleasesTheSlot() throws Exception {
        String id = createdId(createReservation(start).andExpect(status().isCreated()).andReturn());
        createReservation(start).andExpect(status().isConflict());

        mvc.perform(ReservationApiContract.cancel(null, id, room, student, start))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        createReservation(start).andExpect(status().isCreated());
        assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
    }

    @Test
    void revokingReleasesTheSlot() throws Exception {
        String id = createdId(createReservation(start).andExpect(status().isCreated()).andReturn());

        mvc.perform(ReservationApiContract.revoke(null, id, room, student, start, admin, "Maintenance"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"))
                .andExpect(jsonPath("$.revokedBy").value(admin.toString()));

        createReservation(start.plus(1, ChronoUnit.MINUTES)).andExpect(status().isCreated());
        assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
    }

    /**
     * Course réelle entre plusieurs requêtes HTTP sur le même créneau : le contrôle applicatif
     * (existsOverlap) peut être franchi par plusieurs, la contrainte EXCLUDE tranche et le
     * gestionnaire d'erreurs doit traduire le rejet SQL en 409 (jamais en 500).
     */
    @Test
    void concurrentHttpRequestsOnTheSameSlotYieldOneCreatedAndTheOthersConflict() throws Exception {
        int requests = 6;
        CyclicBarrier barrier = new CyclicBarrier(requests);
        ExecutorService executor = Executors.newFixedThreadPool(requests);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                Callable<Integer> request = () -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    return createReservation(start).andReturn().getResponse().getStatus();
                };
                futures.add(executor.submit(request));
            }
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get(60, TimeUnit.SECONDS));
            }

            assertThat(statuses).filteredOn(code -> code == 201).hasSize(1);
            assertThat(statuses).filteredOn(code -> code == 409).hasSize(requests - 1);
            assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    private org.springframework.test.web.servlet.ResultActions createReservation(Instant startAt) throws Exception {
        return mvc.perform(ReservationApiContract.create(null, room, student, startAt));
    }

    private static String createdId(MvcResult result) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }
}
