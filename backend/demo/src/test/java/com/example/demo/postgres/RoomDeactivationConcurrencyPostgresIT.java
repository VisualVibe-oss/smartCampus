package com.example.demo.postgres;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 21 (SC-41, SC-125) : concurrence déterministe réelle sur PostgreSQL 17 entre
 * {@code PATCH /api/admin/rooms/{id}} et {@code POST /api/reservations}, ainsi qu'entre deux
 * modifications partielles concurrentes.
 *
 * <p>Aucun {@code Thread.sleep} : les points de blocage sont synchronisés par de véritables verrous
 * PostgreSQL observés via {@code pg_stat_activity} (Awaitility avec délai maximal) et des barrières
 * {@link CyclicBarrier}.
 */
class RoomDeactivationConcurrencyPostgresIT extends AbstractPostgresIT {

    private static final String PASSWORD = "ConcurrencyPg123!";

    private AuthenticatedAccount admin;
    private AuthenticatedAccount student;
    private UUID room;
    private Instant slot;

    @BeforeEach
    void createFixtures() throws Exception {
        admin = authenticateNewUser("admin.conc@univ.test", "Admin Concurrence", "ADMIN", PASSWORD);
        student = authenticateNewUser("student.conc@univ.test", "Student Concurrence", "STUDENT", PASSWORD);
        UUID hdmi = fixtures.equipment("HDMI");
        room = fixtures.room("Sciences", "C101", "Salle Concurrence", 30, true);
        fixtures.equip(room, hdmi);
        slot = Instant.now().plus(40, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    }

    /**
     * Ordre 1 : la création de réservation acquiert le verrou {@code FOR UPDATE} sur {@code rooms}
     * en premier et valide avant la désactivation.
     *
     * <p>Résultat attendu : la réservation est confirmée ({@code 201}) et conservée, la salle est
     * désactivée ({@code 200}), et toute réservation ultérieure est refusée ({@code 400}).
     */
    @Test
    void reservationCommittedBeforeDeactivationIsPreservedWhileRoomBecomesInactive() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (Connection gate = openTransaction()) {
            // Bloque uniquement l'INSERT dans reservations sans bloquer SELECT FOR UPDATE sur rooms ni existsOverlap.
            executeSql(gate, "LOCK TABLE reservations IN SHARE ROW EXCLUSIVE MODE");

            Future<Integer> bookingFuture = executor.submit(() ->
                    mvc.perform(ReservationApiContract.create(student.authorization(), room, slot))
                            .andReturn().getResponse().getStatus());

            // Attend que POST /api/reservations tienne le verrou FOR UPDATE sur rooms et bloque sur INSERT reservations.
            awaitBlockedQuery("insert into reservations");

            Future<Integer> deactivateFuture = executor.submit(() ->
                    mvc.perform(patch("/api/admin/rooms/{id}", room)
                                    .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"active\": false}"))
                            .andReturn().getResponse().getStatus());

            // Attend que PATCH /api/admin/rooms/{id} bloque réellement sur le verrou FOR UPDATE de la ligne rooms.
            awaitBlockedQuery("from rooms");
            assertThat(bookingFuture.isDone()).isFalse();
            assertThat(deactivateFuture.isDone()).isFalse();

            // Libère l'INSERT de la réservation : elle commit d'abord, puis la désactivation s'exécute ensuite.
            gate.rollback();

            assertThat(bookingFuture.get(30, TimeUnit.SECONDS)).isEqualTo(201);
            assertThat(deactivateFuture.get(30, TimeUnit.SECONDS)).isEqualTo(200);

            assertThat(jdbc.queryForObject("SELECT is_active FROM rooms WHERE id = ?", Boolean.class, room))
                    .isFalse();
            assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM reservations WHERE room_id = ? AND status = 'CONFIRMED' AND cancelled_at IS NULL AND revoked_at IS NULL",
                    Long.class, room)).isEqualTo(1L);

            // Une réservation ultérieure sur la salle désormais désactivée doit être refusée.
            mvc.perform(ReservationApiContract.create(student.authorization(), room,
                            slot.plus(DatabaseFixtures.RESERVATION_DURATION)))
                    .andExpect(status().isBadRequest());
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Ordre 2 : la désactivation acquiert le verrou {@code FOR UPDATE} sur {@code rooms} en premier
     * et valide avant la réservation concurrente.
     *
     * <p>Résultat attendu : la désactivation réussit ({@code 200}), la réservation concurrente relit
     * la ligne fraîchement validée ({@code is_active = false}) sous PostgreSQL {@code READ COMMITTED}
     * et est refusée en HTTP {@code 400}, sans aucune réservation persistée.
     */
    @Test
    void deactivationCommittedBeforeReservationRejectsConcurrentBookingWith400() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (Connection gate = openTransaction()) {
            // Bloque la lecture finale de room_equipments dans RoomService.patch (toResponse) pendant que
            // PATCH détient déjà le verrou FOR UPDATE sur rooms et a flushé is_active = false.
            executeSql(gate, "LOCK TABLE room_equipments IN ACCESS EXCLUSIVE MODE");

            Future<Integer> deactivateFuture = executor.submit(() ->
                    mvc.perform(patch("/api/admin/rooms/{id}", room)
                                    .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"active\": false}"))
                            .andReturn().getResponse().getStatus());

            // Attend que PATCH tienne le verrou FOR UPDATE sur rooms et attende room_equipments.
            awaitBlockedQuery("room_equipments");

            Future<Integer> bookingFuture = executor.submit(() ->
                    mvc.perform(ReservationApiContract.create(student.authorization(), room, slot))
                            .andReturn().getResponse().getStatus());

            // Attend que POST /api/reservations bloque réellement sur le verrou FOR UPDATE de rooms.
            awaitBlockedQuery("from rooms");
            assertThat(deactivateFuture.isDone()).isFalse();
            assertThat(bookingFuture.isDone()).isFalse();

            // Libère la fin de PATCH : la désactivation commit d'abord, puis POST /api/reservations voit is_active=false.
            gate.rollback();

            assertThat(deactivateFuture.get(30, TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(bookingFuture.get(30, TimeUnit.SECONDS)).isEqualTo(400);

            assertThat(jdbc.queryForObject("SELECT is_active FROM rooms WHERE id = ?", Boolean.class, room))
                    .isFalse();
            assertThat(fixtures.countConfirmed(room)).isZero();
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Prévention des pertes de mises à jour (lost update) : deux {@code PATCH /api/admin/rooms/{id}}
     * concurrents portant sur des champs distincts ({@code capacity} et {@code name}) sont sérialisés
     * par {@code SELECT ... FOR UPDATE} et les deux modifications sont conservées.
     */
    @Test
    void concurrentPartialPatchesOnDistinctFieldsDoNotLoseUpdates() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (Connection gate = openTransaction()) {
            executeSql(gate, "LOCK TABLE room_equipments IN ACCESS EXCLUSIVE MODE");

            Future<Integer> patchCapacity = executor.submit(() ->
                    mvc.perform(patch("/api/admin/rooms/{id}", room)
                                    .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"capacity\": 75}"))
                            .andReturn().getResponse().getStatus());

            awaitBlockedQuery("room_equipments");

            Future<Integer> patchName = executor.submit(() ->
                    mvc.perform(patch("/api/admin/rooms/{id}", room)
                                    .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"name\": \"Salle Sérialisée\"}"))
                            .andReturn().getResponse().getStatus());

            awaitBlockedQuery("from rooms");
            gate.rollback();

            assertThat(patchCapacity.get(30, TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(patchName.get(30, TimeUnit.SECONDS)).isEqualTo(200);

            assertThat(jdbc.queryForObject("SELECT capacity FROM rooms WHERE id = ?", Integer.class, room))
                    .isEqualTo(75);
            assertThat(jdbc.queryForObject("SELECT name FROM rooms WHERE id = ?", String.class, room))
                    .isEqualTo("Salle Sérialisée");
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Course réelle sans barrière SQL artificielle : {@code PATCH active=false} et
     * {@code POST /api/reservations} démarrent ensemble via {@link CyclicBarrier} et convergent
     * toujours vers l'un des deux invariants métier valides sans erreur serveur ni deadlock.
     */
    @Test
    void simultaneousRaceBetweenDeactivationAndBookingAlwaysPreservesInvariant() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> deactivateFuture = executor.submit(() -> {
                barrier.await(30, TimeUnit.SECONDS);
                return mvc.perform(patch("/api/admin/rooms/{id}", room)
                                .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"active\": false}"))
                        .andReturn().getResponse().getStatus();
            });
            Future<Integer> bookingFuture = executor.submit(() -> {
                barrier.await(30, TimeUnit.SECONDS);
                return mvc.perform(ReservationApiContract.create(student.authorization(), room, slot))
                        .andReturn().getResponse().getStatus();
            });

            int deactivateStatus = deactivateFuture.get(30, TimeUnit.SECONDS);
            int bookingStatus = bookingFuture.get(30, TimeUnit.SECONDS);

            assertThat(deactivateStatus).isEqualTo(200);
            assertThat(bookingStatus).isIn(201, 400);
            assertThat(jdbc.queryForObject("SELECT is_active FROM rooms WHERE id = ?", Boolean.class, room))
                    .isFalse();
            long confirmed = fixtures.countConfirmed(room);
            if (bookingStatus == 201) {
                assertThat(confirmed).isEqualTo(1);
            } else {
                assertThat(confirmed).isZero();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static Connection openTransaction() throws SQLException {
        PostgreSQLContainer container = PostgresContainerSupport.container();
        Connection connection = DriverManager.getConnection(
                container.getJdbcUrl(), container.getUsername(), container.getPassword());
        connection.setAutoCommit(false);
        return connection;
    }

    private static void executeSql(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private void awaitBlockedQuery(String queryFragment) {
        Awaitility.await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(20)).until(() ->
                Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (
                            SELECT 1 FROM pg_stat_activity
                            WHERE datname = current_database()
                              AND pid <> pg_backend_pid()
                              AND wait_event_type = 'Lock'
                              AND query ILIKE ?
                        )
                        """, Boolean.class, "%" + queryFragment + "%")));
    }
}
