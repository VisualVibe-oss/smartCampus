package com.example.demo.postgres;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static com.example.demo.postgres.DatabaseFixtures.RESERVATION_DURATION;
import static com.example.demo.postgres.DatabaseFixtures.ts;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrence au niveau SQL : chaque transaction possède sa propre connexion physique.
 * Aucun {@code Thread.sleep} : les points de rendez-vous sont des barrières, et l'attente d'un
 * verrou est observée dans {@code pg_stat_activity} (Awaitility, avec délai maximal).
 */
class ReservationConcurrencyPostgresIT extends AbstractPostgresIT {

    private static final Instant START = Instant.parse("2031-09-01T08:00:00Z");

    private UUID student;
    private UUID admin;
    private UUID room;

    @BeforeEach
    void createBaseFixtures() {
        student = fixtures.user("etudiant@univ.test", "STUDENT");
        admin = fixtures.user("admin@univ.test", "ADMIN");
        room = fixtures.room("Sciences", "A101", 30, true);
    }

    @Test
    void secondTransactionWaitsForTheFirstThenFailsWhenTheFirstCommits() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection first = newTransaction(); Connection second = newTransaction()) {
            UUID winner = insert(first, student, START);

            Future<SQLException> loser = executor.submit(() -> tryInsert(second, admin, START.plusSeconds(60)));
            awaitBlockedInsert();
            assertThat(loser.isDone()).as("la seconde transaction attend le verrou de la première").isFalse();

            first.commit();
            SQLException failure = loser.get(30, TimeUnit.SECONDS);
            second.rollback();

            assertThat((Throwable) failure).isNotNull();
            assertThat(failure.getSQLState()).isEqualTo(SqlViolation.EXCLUSION_VIOLATION);
            assertThat(SqlViolation.rootPsql(failure).getServerErrorMessage().getConstraint())
                    .isEqualTo("no_overlapping_reservations");
            assertThat(confirmedIds()).containsExactly(winner);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void secondTransactionSucceedsWhenTheFirstRollsBack() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection first = newTransaction(); Connection second = newTransaction()) {
            insert(first, student, START);

            Future<SQLException> contender = executor.submit(() -> {
                SQLException error = tryInsert(second, admin, START.plusSeconds(60));
                if (error == null) {
                    second.commit();
                }
                return error;
            });
            awaitBlockedInsert();

            first.rollback();

            assertThat((Throwable) contender.get(30, TimeUnit.SECONDS)).as("le créneau est libéré par le rollback").isNull();
            assertThat(confirmedIds()).hasSize(1);
            assertThat(jdbc.queryForObject("SELECT user_id FROM reservations WHERE status = 'CONFIRMED'",
                    UUID.class)).isEqualTo(admin);
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Course réelle entre 8 transactions brutes (sans verrou applicatif sur {@code rooms}).
     *
     * <p>Sur PostgreSQL, une contrainte {@code EXCLUDE USING gist} insère l'entrée d'index avant
     * de vérifier les conflits (contrairement à l'insertion spéculative B-tree) : lorsque plusieurs
     * transactions insèrent simultanément des créneaux qui se chevauchent, PostgreSQL rejette les
     * perdantes par {@code 23P01} ({@code exclusion_violation}) ou {@code 40P01}
     * ({@code deadlock_detected}). Dans tous les cas, une seule transaction valide son commit et une
     * seule réservation confirmée subsiste en base.
     */
    @Test
    void manyIndependentTransactionsRacingOnTheSameSlotYieldExactlyOneConfirmedReservation() throws Exception {
        int contenders = 8;
        Set<String> expectedRejections = Set.of(SqlViolation.EXCLUSION_VIOLATION, SqlViolation.DEADLOCK_DETECTED);
        CyclicBarrier barrier = new CyclicBarrier(contenders);
        ExecutorService executor = Executors.newFixedThreadPool(contenders);
        try {
            List<Future<String>> outcomes = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                int index = i;
                outcomes.add(executor.submit(() -> {
                    try (Connection connection = newTransaction()) {
                        barrier.await(30, TimeUnit.SECONDS);
                        try {
                            insert(connection, student, START.plusSeconds(index));
                            connection.commit();
                            return "COMMITTED";
                        } catch (SQLException error) {
                            connection.rollback();
                            return error.getSQLState();
                        }
                    }
                }));
            }
            List<String> results = new ArrayList<>();
            for (Future<String> outcome : outcomes) {
                results.add(outcome.get(60, TimeUnit.SECONDS));
            }

            assertThat(results).as("résultats des %d transactions concurrentes : %s", contenders, results)
                    .filteredOn("COMMITTED"::equals).hasSize(1);
            assertThat(results).as("les %d transactions perdantes doivent échouer en 23P01 ou 40P01 : %s",
                            contenders - 1, results)
                    .filteredOn(expectedRejections::contains).hasSize(contenders - 1);
            assertThat(confirmedIds()).hasSize(1);
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Sérialisation par verrou de ligne sur la salle ({@code SELECT ... FOR UPDATE}, motif introduit
     * par la mission 06 / PR #15) : même en contournant la vérification applicative {@code existsOverlap},
     * les transactions concurrentes ne déclenchent aucun deadlock {@code 40P01} et échouent toutes
     * proprement sur la contrainte d'exclusion {@code 23P01}.
     */
    @Test
    void concurrentTransactionsSerializedByRoomRowLockFailCleanlyWithExclusionViolation() throws Exception {
        int contenders = 4;
        CyclicBarrier barrier = new CyclicBarrier(contenders);
        ExecutorService executor = Executors.newFixedThreadPool(contenders);
        try {
            List<Future<String>> outcomes = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                int index = i;
                outcomes.add(executor.submit(() -> {
                    try (Connection connection = newTransaction()) {
                        barrier.await(30, TimeUnit.SECONDS);
                        try {
                            lockRoomForUpdate(connection);
                            insert(connection, student, START.plusSeconds(index));
                            connection.commit();
                            return "COMMITTED";
                        } catch (SQLException error) {
                            connection.rollback();
                            return error.getSQLState() + ":"
                                    + SqlViolation.rootPsql(error).getServerErrorMessage().getConstraint();
                        }
                    }
                }));
            }
            List<String> results = new ArrayList<>();
            for (Future<String> outcome : outcomes) {
                results.add(outcome.get(60, TimeUnit.SECONDS));
            }

            assertThat(results).as("résultats avec verrou FOR UPDATE sur rooms : %s", results)
                    .filteredOn("COMMITTED"::equals).hasSize(1);
            assertThat(results).as("toutes les perdantes doivent violer no_overlapping_reservations : %s", results)
                    .filteredOn((SqlViolation.EXCLUSION_VIOLATION + ":no_overlapping_reservations")::equals)
                    .hasSize(contenders - 1);
            assertThat(confirmedIds()).hasSize(1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void adjacentSlotsCommittedConcurrentlyAreBothAccepted() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<Boolean>> outcomes = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                Instant slot = START.plus(RESERVATION_DURATION.multipliedBy(i));
                outcomes.add(executor.submit(() -> {
                    try (Connection connection = newTransaction()) {
                        barrier.await(30, TimeUnit.SECONDS);
                        insert(connection, student, slot);
                        connection.commit();
                        return true;
                    }
                }));
            }
            for (Future<Boolean> outcome : outcomes) {
                assertThat(outcome.get(60, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(confirmedIds()).hasSize(2);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void cancellingInOneTransactionWhileAnotherInsertsTheSameSlotNeverLeavesTwoConfirmed() throws Exception {
        UUID original = fixtures.confirmed(room, student, START);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection canceller = newTransaction(); Connection booker = newTransaction()) {
            try (PreparedStatement cancel = canceller.prepareStatement(
                    "UPDATE reservations SET status = 'CANCELLED', cancelled_at = NOW() WHERE id = ?")) {
                cancel.setObject(1, original);
                cancel.executeUpdate();
            }

            Future<SQLException> contender = executor.submit(() -> {
                SQLException error = tryInsert(booker, admin, START);
                if (error == null) {
                    booker.commit();
                }
                return error;
            });
            // Tant que l'annulation n'est pas validée, le créneau est encore occupé : l'insertion attend.
            awaitBlockedInsert();
            canceller.commit();

            assertThat((Throwable) contender.get(30, TimeUnit.SECONDS)).as("créneau libéré après commit de l'annulation")
                    .isNull();
            assertThat(confirmedIds()).hasSize(1).doesNotContain(original);
        } finally {
            executor.shutdownNow();
        }
    }

    // ---- Outils -----------------------------------------------------------------------------------

    private Connection newTransaction() throws SQLException {
        PostgreSQLContainer container = PostgresContainerSupport.container();
        Connection connection = DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(),
                container.getPassword());
        connection.setAutoCommit(false);
        return connection;
    }

    private void lockRoomForUpdate(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id FROM rooms WHERE id = ? FOR UPDATE")) {
            statement.setObject(1, room);
            statement.executeQuery().close();
        }
    }

    private UUID insert(Connection connection, UUID userId, Instant startAt) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO reservations (id, user_id, room_id, start_at, end_at, status, created_at)
                VALUES (?, ?, ?, ?, ?, 'CONFIRMED', NOW())
                """)) {
            statement.setObject(1, id);
            statement.setObject(2, userId);
            statement.setObject(3, room);
            statement.setObject(4, ts(startAt));
            statement.setObject(5, ts(startAt.plus(RESERVATION_DURATION)));
            statement.executeUpdate();
        }
        return id;
    }

    private SQLException tryInsert(Connection connection, UUID userId, Instant startAt) {
        try {
            insert(connection, userId, startAt);
            return null;
        } catch (SQLException error) {
            return error;
        }
    }

    /** Attend, sans dormir, qu'un INSERT de réservation soit réellement bloqué sur un verrou. */
    private void awaitBlockedInsert() {
        Awaitility.await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(20)).until(() ->
                Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (
                            SELECT 1 FROM pg_stat_activity
                            WHERE datname = current_database() AND pid <> pg_backend_pid()
                              AND wait_event_type = 'Lock' AND query LIKE 'INSERT INTO reservations%'
                        )
                        """, Boolean.class)));
    }

    private List<UUID> confirmedIds() {
        return jdbc.queryForList("SELECT id FROM reservations WHERE room_id = ? AND status = 'CONFIRMED'",
                UUID.class, room);
    }
}
