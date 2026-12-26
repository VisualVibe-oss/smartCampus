package com.example.demo.postgres;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static com.example.demo.postgres.DatabaseFixtures.RESERVATION_DURATION;
import static com.example.demo.postgres.DatabaseFixtures.ts;
import static com.example.demo.postgres.SqlViolation.CHECK_VIOLATION;
import static com.example.demo.postgres.SqlViolation.EXCLUSION_VIOLATION;
import static com.example.demo.postgres.SqlViolation.assertViolation;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** Règles métier des réservations garanties par PostgreSQL, indépendamment de la couche service. */
class ReservationConstraintsPostgresIT extends AbstractPostgresIT {

    private static final Instant START = Instant.parse("2031-06-02T08:00:00Z");
    private static final String OVERLAP = "no_overlapping_reservations";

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
    void aValidReservationLasts168HoursExactly() {
        UUID id = fixtures.confirmed(room, student, START);

        Long seconds = jdbc.queryForObject(
                "SELECT EXTRACT(EPOCH FROM (end_at - start_at))::bigint FROM reservations WHERE id = ?", Long.class,
                id);
        assertThat(seconds).isEqualTo(Duration.ofHours(168).toSeconds());
        assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
    }

    @ParameterizedTest(name = "durée de {0} secondes refusée")
    @ValueSource(longs = {0, 60, 604_799, 604_801, 604_860, 3_600, 1_209_600, -604_800})
    void anyDurationOtherThan168HoursIsRejectedBySql(long seconds) {
        assertViolation(() -> fixtures.reservation(room, student, START, START.plusSeconds(seconds), "CONFIRMED",
                null), CHECK_VIOLATION, "ck_reservations_duration_168h");
        assertViolation(() -> fixtures.reservation(room, student, START, START.plusSeconds(seconds), "CANCELLED",
                null), CHECK_VIOLATION, "ck_reservations_duration_168h");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations", Integer.class)).isZero();
    }

    @Test
    void aOneMinuteOverlapIsRejected() {
        fixtures.confirmed(room, student, START);

        Instant endOfFirst = START.plus(RESERVATION_DURATION);
        // Le second créneau commence 1 minute avant la fin du premier.
        assertViolation(() -> fixtures.confirmed(room, admin, endOfFirst.minus(1, ChronoUnit.MINUTES)),
                EXCLUSION_VIOLATION, OVERLAP);
        // Le second créneau se termine 1 minute après le début du premier.
        assertViolation(() -> fixtures.confirmed(room, admin, START.minus(RESERVATION_DURATION).plus(1,
                ChronoUnit.MINUTES)), EXCLUSION_VIOLATION, OVERLAP);
        // Chevauchement total (même créneau) et partiel de 1 seconde.
        assertViolation(() -> fixtures.confirmed(room, admin, START), EXCLUSION_VIOLATION, OVERLAP);
        assertViolation(() -> fixtures.confirmed(room, admin, endOfFirst.minusSeconds(1)), EXCLUSION_VIOLATION,
                OVERLAP);
        assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
    }

    @Test
    void adjacentSlotsAreAcceptedOnBothSides() {
        fixtures.confirmed(room, student, START);

        assertThatCode(() -> fixtures.confirmed(room, admin, START.plus(RESERVATION_DURATION)))
                .as("début = fin du précédent : intervalle semi-ouvert [début, fin[")
                .doesNotThrowAnyException();
        assertThatCode(() -> fixtures.confirmed(room, admin, START.minus(RESERVATION_DURATION)))
                .as("fin = début du suivant")
                .doesNotThrowAnyException();
        assertThat(fixtures.countConfirmed(room)).isEqualTo(3);
    }

    @Test
    void sameSlotInAnotherRoomIsAccepted() {
        UUID otherRoom = fixtures.room("Sciences", "A102", 20, true);
        fixtures.confirmed(room, student, START);

        assertThatCode(() -> fixtures.confirmed(otherRoom, admin, START)).doesNotThrowAnyException();
    }

    @Test
    void cancellingAReservationFreesItsSlot() {
        UUID first = fixtures.confirmed(room, student, START);
        assertViolation(() -> fixtures.confirmed(room, admin, START), EXCLUSION_VIOLATION, OVERLAP);

        jdbc.update("UPDATE reservations SET status = 'CANCELLED', cancelled_at = NOW() WHERE id = ?", first);

        assertThatCode(() -> fixtures.confirmed(room, admin, START)).doesNotThrowAnyException();
        assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
    }

    @Test
    void revokingAReservationFreesItsSlot() {
        UUID first = fixtures.confirmed(room, student, START);
        assertViolation(() -> fixtures.confirmed(room, admin, START), EXCLUSION_VIOLATION, OVERLAP);

        jdbc.update("""
                UPDATE reservations SET status = 'REVOKED', revoked_by = ?, revoked_at = NOW(),
                       revocation_reason = 'Maintenance' WHERE id = ?
                """, admin, first);

        assertThatCode(() -> fixtures.confirmed(room, student, START.plus(1, ChronoUnit.MINUTES)))
                .doesNotThrowAnyException();
        assertThat(fixtures.countConfirmed(room)).isEqualTo(1);
    }

    @Test
    void cancelledAndRevokedReservationsNeverBlockEachOther() {
        fixtures.cancelled(room, student, START);
        fixtures.cancelled(room, student, START);
        fixtures.revoked(room, student, START, admin);
        fixtures.revoked(room, student, START, admin);

        assertThatCode(() -> fixtures.confirmed(room, admin, START)).doesNotThrowAnyException();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations", Integer.class)).isEqualTo(5);
    }

    @Test
    void reconfirmingACancelledReservationIsRefusedWhenTheSlotWasTaken() {
        UUID cancelled = fixtures.cancelled(room, student, START);
        fixtures.confirmed(room, admin, START);

        assertViolation(() -> jdbc.update("""
                UPDATE reservations SET status = 'CONFIRMED', cancelled_at = NULL WHERE id = ?
                """, cancelled), EXCLUSION_VIOLATION, OVERLAP);
    }

    @Test
    void statusAndDateCoherenceIsEnforced() {
        Instant end = START.plus(RESERVATION_DURATION);
        assertViolation(() -> insertRaw("PENDING", null, null, null), CHECK_VIOLATION, "reservations_status_check");
        assertViolation(() -> insertRaw("CANCELLED", null, null, null), CHECK_VIOLATION,
                "ck_reservations_cancelled_state");
        assertViolation(() -> insertRaw("REVOKED", null, admin, null), CHECK_VIOLATION,
                "ck_reservations_revoked_state");
        assertViolation(() -> insertRaw("REVOKED", null, null, Instant.now()), CHECK_VIOLATION,
                "ck_reservations_revoked_state");
        assertViolation(() -> insertRaw("CONFIRMED", Instant.now(), null, null), CHECK_VIOLATION,
                "ck_reservations_confirmed_state");
        assertViolation(() -> insertRaw("CONFIRMED", null, admin, Instant.now()), CHECK_VIOLATION,
                "ck_reservations_confirmed_state");
        assertViolation(() -> insertRaw("CANCELLED", Instant.now(), admin, Instant.now()), CHECK_VIOLATION,
                "ck_reservations_cancelled_state");
        assertThat(end).isAfter(START);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations", Integer.class)).isZero();
    }

    private void insertRaw(String status, Instant cancelledAt, UUID revokedBy, Instant revokedAt) {
        jdbc.update("""
                INSERT INTO reservations (id, user_id, room_id, start_at, end_at, status, created_at,
                                          cancelled_at, revoked_by, revoked_at)
                VALUES (?, ?, ?, ?, ?, ?, NOW(), ?, ?, ?)
                """, UUID.randomUUID(), student, room, ts(START), ts(START.plus(RESERVATION_DURATION)), status,
                cancelledAt == null ? null : ts(cancelledAt), revokedBy, revokedAt == null ? null : ts(revokedAt));
    }
}
