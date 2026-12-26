package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Tests temporels et transactionnels déterministes sur PostgreSQL 17 avec {@link Clock} injectable :
 * vérifie notamment qu'une réservation arrivée à échéance pendant l'attente d'un verrou pessimiste
 * ({@code SELECT ... FOR UPDATE}) ne peut plus être annulée ni révoquée, et contrôle les bornes
 * exactes de 168 heures.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("postgres")
@Import({PostgresTestContainerConfiguration.class, ReservationTemporalLockingPostgresIT.TestClockConfig.class})
class ReservationTemporalLockingPostgresIT {

    private static final String PASSWORD = "SecretPassword123!";
    private static final Instant BASE_NOW = Instant.parse("2027-02-01T08:00:00Z");

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClockConfig {
        @Bean
        @Primary
        ControllableClock controllableClock() {
            return new ControllableClock(BASE_NOW);
        }
    }

    static final class ControllableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        ControllableClock(Instant initial) {
            this(initial, ZoneOffset.UTC);
        }

        private ControllableClock(Instant initial, ZoneId zone) {
            this.current = new AtomicReference<>(initial);
            this.zone = zone;
        }

        void setInstant(Instant instant) {
            current.set(instant);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new ControllableClock(current.get(), zone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired ControllableClock clock;

    private DatabaseFixtures fixtures;
    private UUID studentId;
    private UUID adminId;
    private String studentAuth;
    private String adminAuth;
    private UUID room;

    @BeforeEach
    void setUp() throws Exception {
        clock.setInstant(BASE_NOW);
        fixtures = new DatabaseFixtures(jdbc, passwordEncoder);
        fixtures.truncateAll();
        studentId = fixtures.loginUser("horloge.student@univ.test", "Horloge Student", "STUDENT", PASSWORD);
        adminId = fixtures.loginUser("horloge.admin@univ.test", "Horloge Admin", "ADMIN", PASSWORD);
        studentAuth = loginBearer("horloge.student@univ.test");
        adminAuth = loginBearer("horloge.admin@univ.test");
        room = fixtures.room("Sciences", "T101", 30, true);
    }

    /**
     * Une réservation qui arrive à échéance (exactement {@code endAt}) pendant que la requête
     * d'annulation attend le verrou pessimiste doit être rejetée en HTTP 409.
     */
    @Test
    void cancellationIsRejectedWhenReservationExpiresWhileWaitingForPessimisticLock() throws Exception {
        Instant startAt = BASE_NOW.plus(Duration.ofHours(1));
        Instant endAt = startAt.plus(Duration.ofHours(168));
        String id = createReservation(studentAuth, room, startAt);

        // 5 secondes avant la fin : la réservation est encore annulable au départ de la requête.
        clock.setInstant(endAt.minusSeconds(5));

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection locker = openTransaction()) {
            lockRowForUpdate(locker, "reservations", UUID.fromString(id));

            Future<Integer> cancelStatus = executor.submit(() ->
                    mvc.perform(ReservationApiContract.cancel(studentAuth, id))
                            .andReturn().getResponse().getStatus());

            awaitBlockedQuery("reservations");
            assertThat(cancelStatus.isDone()).as("la requête d'annulation attend le verrou PostgreSQL").isFalse();

            // L'horloge franchit l'échéance exacte (168 h) pendant l'attente du verrou.
            clock.setInstant(endAt);
            locker.rollback();

            assertThat(cancelStatus.get(30, TimeUnit.SECONDS)).isEqualTo(409);
            assertThat(jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?", String.class,
                    UUID.fromString(id))).isEqualTo("CONFIRMED");
            assertThat(jdbc.queryForObject("SELECT cancelled_at FROM reservations WHERE id = ?", Instant.class,
                    UUID.fromString(id))).isNull();
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Même scénario déterministe pour la révocation administrative : si la réservation expire
     * pendant l'attente du verrou {@code FOR UPDATE}, la révocation doit être rejetée en HTTP 409.
     */
    @Test
    void revocationIsRejectedWhenReservationExpiresWhileWaitingForPessimisticLock() throws Exception {
        Instant startAt = BASE_NOW.plus(Duration.ofHours(1));
        Instant endAt = startAt.plus(Duration.ofHours(168));
        String id = createReservation(studentAuth, room, startAt);

        clock.setInstant(endAt.minusSeconds(5));

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection locker = openTransaction()) {
            lockRowForUpdate(locker, "reservations", UUID.fromString(id));

            Future<Integer> revokeStatus = executor.submit(() ->
                    mvc.perform(ReservationApiContract.revoke(adminAuth, id, "Test échéance sous verrou"))
                            .andReturn().getResponse().getStatus());

            awaitBlockedQuery("reservations");
            assertThat(revokeStatus.isDone()).as("la requête de révocation attend le verrou PostgreSQL").isFalse();

            clock.setInstant(endAt);
            locker.rollback();

            assertThat(revokeStatus.get(30, TimeUnit.SECONDS)).isEqualTo(409);
            assertThat(jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?", String.class,
                    UUID.fromString(id))).isEqualTo("CONFIRMED");
            assertThat(jdbc.queryForObject("SELECT revoked_by FROM reservations WHERE id = ?", UUID.class,
                    UUID.fromString(id))).isNull();
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Si {@code startAt} passe dans le passé pendant l'attente du verrou pessimiste sur la salle,
     * la création doit être refusée en HTTP 400.
     */
    @Test
    void creationIsRejectedWhenStartAtBecomesPastWhileWaitingForRoomLock() throws Exception {
        Instant startAt = BASE_NOW.plusSeconds(5);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection locker = openTransaction()) {
            lockRowForUpdate(locker, "rooms", room);

            Future<Integer> createStatus = executor.submit(() ->
                    mvc.perform(ReservationApiContract.create(studentAuth, room, startAt))
                            .andReturn().getResponse().getStatus());

            awaitBlockedQuery("rooms");
            assertThat(createStatus.isDone()).as("la création attend le verrou sur rooms").isFalse();

            clock.setInstant(startAt.plusSeconds(1));
            locker.rollback();

            assertThat(createStatus.get(30, TimeUnit.SECONDS)).isEqualTo(400);
            assertThat(fixtures.countConfirmed(room)).isZero();
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Frontières exactes de 168 heures :
     * - {@code startAt == now - 1s} refusé (400), {@code startAt == now} accepté (201) ;
     * - {@code endAt = startAt + 168h} exactes ;
     * - créneau adjacent {@code [endAt, endAt + 168h[} accepté (201), {@code endAt - 1s} refusé (409) ;
     * - à {@code endAt - 1s}, {@code displayStatus = CONFIRMED} ; à {@code endAt}, {@code displayStatus = COMPLETED}
     *   sans jamais persister {@code COMPLETED} en base, et annulation/révocation refusées en 409.
     */
    @Test
    void exact168HourBoundariesAndDerivedCompletedStatusAreEnforcedOnPostgreSql() throws Exception {
        mvc.perform(ReservationApiContract.create(studentAuth, room, BASE_NOW.minusSeconds(1)))
                .andExpect(status().isBadRequest());

        String firstId = createReservation(studentAuth, room, BASE_NOW);
        Instant firstEnd = BASE_NOW.plus(Duration.ofHours(168));

        // 1 seconde avant la fin → chevauchement 409 ; exactement à la fin → adjacent 201.
        mvc.perform(ReservationApiContract.create(adminAuth, room, firstEnd.minusSeconds(1)))
                .andExpect(status().isConflict());
        mvc.perform(ReservationApiContract.create(adminAuth, room, firstEnd))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.endAt").value(firstEnd.plus(Duration.ofHours(168)).toString()));

        // À endAt - 1s : encore CONFIRMED.
        clock.setInstant(firstEnd.minusSeconds(1));
        mvc.perform(ReservationApiContract.getById(studentAuth, firstId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.displayStatus").value("CONFIRMED"));

        // À endAt exact : COMPLETED dérivé uniquement, CONFIRMED conservé en base, annulation & révocation refusées.
        clock.setInstant(firstEnd);
        mvc.perform(ReservationApiContract.getById(studentAuth, firstId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.displayStatus").value("COMPLETED"));
        assertThat(jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?", String.class,
                UUID.fromString(firstId))).isEqualTo("CONFIRMED");

        mvc.perform(ReservationApiContract.cancel(studentAuth, firstId)).andExpect(status().isConflict());
        mvc.perform(ReservationApiContract.revoke(adminAuth, firstId, "Trop tard")).andExpect(status().isConflict());
        assertThat(studentId).isNotNull();
        assertThat(adminId).isNotNull();
    }

    // ---- Outils -----------------------------------------------------------------------------------

    private String loginBearer(String email) throws Exception {
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, PASSWORD)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return "Bearer " + JsonPath.<String>read(body, "$.token");
    }

    private String createReservation(String authorization, UUID roomId, Instant startAt) throws Exception {
        String body = mvc.perform(ReservationApiContract.create(authorization, roomId, startAt))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private static Connection openTransaction() throws SQLException {
        PostgreSQLContainer container = PostgresContainerSupport.container();
        Connection connection = DriverManager.getConnection(
                container.getJdbcUrl(), container.getUsername(), container.getPassword());
        connection.setAutoCommit(false);
        return connection;
    }

    private static void lockRowForUpdate(Connection connection, String table, UUID id) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT id FROM " + table + " WHERE id = ? FOR UPDATE")) {
            ps.setObject(1, id);
            ps.executeQuery().close();
        }
    }

    private void awaitBlockedQuery(String table) {
        Awaitility.await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(20)).until(() ->
                Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (
                            SELECT 1 FROM pg_stat_activity
                            WHERE datname = current_database()
                              AND pid <> pg_backend_pid()
                              AND wait_event_type = 'Lock'
                              AND query ILIKE ?
                        )
                        """, Boolean.class, "%" + table + "%")));
    }
}
