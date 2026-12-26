package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static com.example.demo.postgres.DatabaseFixtures.RESERVATION_DURATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SC-45 — Scénarios de régression métier sur PostgreSQL 17 avec horloge contrôlée ({@code Clock},
 * sans {@code Thread.sleep}), réutilisant le contexte {@link ReservationTemporalLockingPostgresIT.TestClockConfig}.
 *
 * <p>Couvre :
 * <ul>
 *   <li>Scénario A : cycle complet d'une salle inactive (création, désactivation, absence catalogue,
 *       disponibilité {@code UNAVAILABLE}, refus de réservation, réactivation, retour catalogue).</li>
 *   <li>Scénario B (concurrence) : déjà couvert sans duplication par
 *       {@link ReservationApiPostgresIT#twoDistinctAuthenticatedUsersRacingOnTheSameSlotYieldOne201One409AndNoPersonalDataLeak()},
 *       {@link ReservationApiPostgresIT#concurrentHttpRequestsFromMultipleAuthenticatedAccountsYieldOne201Five409Zero500()}
 *       et {@link ReservationConcurrencyPostgresIT}.</li>
 *   <li>Scénario C : révocation administrative pendant le 3e jour ({@code startAt + 60h}) et à la
 *       frontière exacte {@code startAt + 72h}.</li>
 *   <li>Scénario D : expiration naturelle à {@code endAt} exact ({@code displayStatus = COMPLETED},
 *       statut SQL {@code CONFIRMED} conservé, blocage d'annulation/révocation, réservation adjacente).</li>
 *   <li>Scénario E : démonstration complète administrative (création salle → réservation STUDENT →
 *       désactivation → conservation réservation → révocation en cours → constatation titulaire →
 *       salle UNAVAILABLE → réactivation → disponibilité AVAILABLE → nouvelle réservation STAFF →
 *       audit complet {@code GET /api/admin/reservations}).</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("postgres")
@Import({PostgresTestContainerConfiguration.class, ReservationTemporalLockingPostgresIT.TestClockConfig.class})
class BusinessRegressionPostgresIT {

    private static final String PASSWORD = "RegressionPassword123!";
    private static final Instant BASE_NOW = Instant.parse("2027-03-01T08:00:00Z");

    private static final String STUDENT_EMAIL = "nadia.student@univ.test";
    private static final String STAFF_EMAIL = "karim.staff@univ.test";
    private static final String ADMIN_EMAIL = "sophie.admin@univ.test";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired ReservationTemporalLockingPostgresIT.ControllableClock clock;

    private DatabaseFixtures fixtures;
    private UUID studentId;
    private UUID staffId;
    private UUID adminId;
    private String studentAuth;
    private String staffAuth;
    private String adminAuth;

    @BeforeEach
    void setUp() throws Exception {
        clock.setInstant(BASE_NOW);
        fixtures = new DatabaseFixtures(jdbc, passwordEncoder);
        fixtures.truncateAll();

        studentId = fixtures.loginUser(STUDENT_EMAIL, "Nadia Benali", "STUDENT", PASSWORD);
        staffId = fixtures.loginUser(STAFF_EMAIL, "Karim Mansour", "STAFF", PASSWORD);
        adminId = fixtures.loginUser(ADMIN_EMAIL, "Sophie Laurent", "ADMIN", PASSWORD);

        reauthenticateAll();
    }

    /**
     * Scénario A — Salle inactive : création, désactivation, disparition du catalogue,
     * disponibilité UNAVAILABLE, réservation refusée, puis réactivation et retour au catalogue.
     */
    @Test
    void scenarioA_inactiveRoomLifecycleBlocksCatalogueAvailabilityAndBookingUntilReactivated() throws Exception {
        UUID projectorEq = fixtures.equipment("Projecteur");

        String createdBody = mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "REG-A01",
                                  "name": "Salle Régression A",
                                  "building": "Sciences",
                                  "capacity": 36,
                                  "equipmentIds": ["%s"]
                                }
                                """.formatted(projectorEq)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.active").value(true))
                .andReturn().getResponse().getContentAsString();
        UUID roomId = UUID.fromString(JsonPath.read(createdBody, "$.id"));

        // Visible dans le catalogue actif avant désactivation.
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(roomId.toString()));

        // Désactivation administrative.
        mvc.perform(patch("/api/admin/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));

        // Absente du catalogue utilisateur, mais retrouvable côté administration.
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .param("active", "false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(roomId.toString()));

        // Disponibilité UNAVAILABLE et réservation refusée (HTTP 400).
        Instant slotStart = BASE_NOW.plus(Duration.ofHours(2));
        mvc.perform(get("/api/rooms/{id}/availability", roomId)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth)
                        .param("startAt", slotStart.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("UNAVAILABLE"));

        mvc.perform(ReservationApiContract.create(studentAuth, roomId, slotStart))
                .andExpect(status().isBadRequest());
        assertThat(fixtures.countConfirmed(roomId)).isZero();

        // Réactivation : retour immédiat dans le catalogue, disponibilité AVAILABLE et réservation acceptée.
        mvc.perform(patch("/api/admin/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true));

        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(roomId.toString()));

        mvc.perform(get("/api/rooms/{id}/availability", roomId)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth)
                        .param("startAt", slotStart.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        mvc.perform(ReservationApiContract.create(studentAuth, roomId, slotStart))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("CONFIRMED"));
    }

    /**
     * Scénario C — Révocation pendant le troisième jour ({@code startAt + 60h}) ainsi qu'à la
     * frontière exacte {@code startAt + 72h} : traçabilité complète, visibilité côté titulaire,
     * libération immédiate du créneau restant, nouvelle réservation compatible et conservation
     * de l'historique initial en PostgreSQL.
     */
    @Test
    void scenarioC_adminRevocationOnThirdDayAndAtExact72HourBoundaryReleasesSlotAndPreservesHistory() throws Exception {
        UUID roomDay3 = fixtures.room("Sciences", "REG-C01", "Salle Jour 3", 30, true);
        UUID roomH72 = fixtures.room("Sciences", "REG-C02", "Salle Frontière 72h", 30, true);

        Instant startAt = BASE_NOW.plus(Duration.ofHours(1));
        Instant expectedEndAt = startAt.plus(RESERVATION_DURATION);

        String day3ReservationId = createReservation(studentAuth, roomDay3, startAt);
        String h72ReservationId = createReservation(studentAuth, roomH72, startAt);

        // --- Partie 1 : révocation pendant le 3e jour (startAt + 60h) ---
        Instant duringDay3 = startAt.plus(Duration.ofHours(60));
        clock.setInstant(duringDay3);
        reauthenticateAll();

        String day3Reason = "Incident électrique bâtiment Sciences";
        mvc.perform(ReservationApiContract.revoke(adminAuth, day3ReservationId, day3Reason))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"))
                .andExpect(jsonPath("$.displayStatus").value("REVOKED"))
                .andExpect(jsonPath("$.revokedBy").value(adminId.toString()))
                .andExpect(jsonPath("$.revokedAt").value(duringDay3.toString()))
                .andExpect(jsonPath("$.revocationReason").value(day3Reason))
                .andExpect(jsonPath("$.cancelledAt").isEmpty());

        // Visibilité immédiate pour le titulaire (STUDENT).
        String studentMineBody = mvc.perform(ReservationApiContract.listMine(studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andReturn().getResponse().getContentAsString();
        List<String> matchedStatuses = JsonPath.read(studentMineBody, "$[?(@.id=='" + day3ReservationId + "')].status");
        List<String> matchedReasons = JsonPath.read(studentMineBody, "$[?(@.id=='" + day3ReservationId + "')].revocationReason");
        assertThat(matchedStatuses).containsExactly("REVOKED");
        assertThat(matchedReasons).containsExactly(day3Reason);

        mvc.perform(ReservationApiContract.getById(studentAuth, day3ReservationId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"))
                .andExpect(jsonPath("$.displayStatus").value("REVOKED"))
                .andExpect(jsonPath("$.revocationReason").value(day3Reason));

        // Libération immédiate du créneau restant et reprise par STAFF dès duringDay3.
        mvc.perform(get("/api/rooms/{id}/availability", roomDay3)
                        .header(HttpHeaders.AUTHORIZATION, staffAuth)
                        .param("startAt", duringDay3.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        String replacementDay3Id = createReservation(staffAuth, roomDay3, duringDay3);
        assertThat(replacementDay3Id).isNotEqualTo(day3ReservationId);
        assertThat(fixtures.countConfirmed(roomDay3)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations WHERE room_id = ?",
                Integer.class, roomDay3)).isEqualTo(2);

        // --- Partie 2 : frontière exacte startAt + 72h ---
        Instant boundary72h = startAt.plus(Duration.ofHours(72));
        clock.setInstant(boundary72h);
        reauthenticateAll();

        String h72Reason = "Réquisition pédagogique à H+72";
        mvc.perform(ReservationApiContract.revoke(adminAuth, h72ReservationId, h72Reason))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"))
                .andExpect(jsonPath("$.displayStatus").value("REVOKED"))
                .andExpect(jsonPath("$.revokedBy").value(adminId.toString()))
                .andExpect(jsonPath("$.revokedAt").value(boundary72h.toString()))
                .andExpect(jsonPath("$.revocationReason").value(h72Reason));

        mvc.perform(get("/api/rooms/{id}/availability", roomH72)
                        .header(HttpHeaders.AUTHORIZATION, staffAuth)
                        .param("startAt", boundary72h.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        mvc.perform(ReservationApiContract.create(staffAuth, roomH72, boundary72h))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(staffId.toString()))
                .andExpect(jsonPath("$.endAt").value(boundary72h.plus(RESERVATION_DURATION).toString()));

        // Vérification SQL de la conservation de l'historique sur les deux salles.
        Map<String, Object> revokedSqlRow = jdbc.queryForMap("""
                SELECT status, revoked_by, revocation_reason, cancelled_at, end_at
                FROM reservations WHERE id = ?
                """, UUID.fromString(day3ReservationId));
        assertThat(revokedSqlRow.get("status")).isEqualTo("REVOKED");
        assertThat(revokedSqlRow.get("revoked_by")).isEqualTo(adminId);
        assertThat(revokedSqlRow.get("revocation_reason")).isEqualTo(day3Reason);
        assertThat(revokedSqlRow.get("cancelled_at")).isNull();
        assertThat(expectedEndAt).isEqualTo(startAt.plus(Duration.ofHours(168)));
    }

    /**
     * Scénario D — Expiration naturelle : CONFIRMED à {@code endAt - 1s}, puis {@code displayStatus = COMPLETED}
     * à {@code endAt} exact tout en conservant {@code status = CONFIRMED} en PostgreSQL ; annulation et
     * révocation refusées en 409 ; réservation adjacente immédiatement possible.
     */
    @Test
    void scenarioD_naturalExpirationTransitionsDisplayStatusToCompletedWhileKeepingConfirmedInSql() throws Exception {
        UUID roomId = fixtures.room("Lettres", "REG-D01", "Salle Expiration", 28, true);
        Instant startAt = BASE_NOW.plus(Duration.ofHours(1));
        Instant endAt = startAt.plus(RESERVATION_DURATION);

        String reservationId = createReservation(studentAuth, roomId, startAt);

        // Juste avant endAt : toujours active et CONFIRMED.
        clock.setInstant(endAt.minusSeconds(1));
        reauthenticateAll();

        mvc.perform(ReservationApiContract.getById(studentAuth, reservationId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.displayStatus").value("CONFIRMED"));

        // Exactement à endAt : displayStatus devient COMPLETED, statut SQL reste CONFIRMED.
        clock.setInstant(endAt);
        reauthenticateAll();

        mvc.perform(ReservationApiContract.getById(studentAuth, reservationId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.displayStatus").value("COMPLETED"));

        mvc.perform(ReservationApiContract.listMine(studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].status").value("CONFIRMED"))
                .andExpect(jsonPath("$[0].displayStatus").value("COMPLETED"));

        mvc.perform(get("/api/admin/reservations")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .param("displayStatus", "COMPLETED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(reservationId))
                .andExpect(jsonPath("$[0].status").value("CONFIRMED"))
                .andExpect(jsonPath("$[0].displayStatus").value("COMPLETED"));

        assertThat(jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?",
                String.class, UUID.fromString(reservationId))).isEqualTo("CONFIRMED");

        // Une réservation terminée ne peut plus être annulée ni révoquée.
        mvc.perform(ReservationApiContract.cancel(studentAuth, reservationId))
                .andExpect(status().isConflict());
        mvc.perform(ReservationApiContract.revoke(adminAuth, reservationId, "Trop tard"))
                .andExpect(status().isConflict());

        // Créneau adjacent [endAt, endAt + 168h) immédiatement libre et réservable.
        mvc.perform(get("/api/rooms/{id}/availability", roomId)
                        .header(HttpHeaders.AUTHORIZATION, staffAuth)
                        .param("startAt", endAt.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        mvc.perform(ReservationApiContract.create(staffAuth, roomId, endAt))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(staffId.toString()))
                .andExpect(jsonPath("$.startAt").value(endAt.toString()))
                .andExpect(jsonPath("$.endAt").value(endAt.plus(RESERVATION_DURATION).toString()))
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.displayStatus").value("CONFIRMED"));

        assertThat(fixtures.countConfirmed(roomId)).isEqualTo(2);
    }

    /**
     * Scénario E — Démonstration complète administrative (critère produit SC-45) :
     * 1) ADMIN crée une salle ; 2) STUDENT réserve ; 3) ADMIN désactive la salle ;
     * 4) la réservation existante reste CONFIRMED ; 5) ADMIN révoque pendant le déroulement ;
     * 6) STUDENT constate la révocation et son motif ; 7) la salle reste UNAVAILABLE ;
     * 8) ADMIN réactive ; 9) disponibilité redevient AVAILABLE ; 10) STAFF réserve ;
     * 11) ADMIN consulte l'historique complet via {@code GET /api/admin/reservations}.
     */
    @Test
    void scenarioE_fullAdminDemonstrationCreateBookDeactivateRevokeReactivateRebookAndAudit() throws Exception {
        UUID hdmiEq = fixtures.equipment("HDMI");

        // 1. ADMIN crée une salle.
        String createdRoomBody = mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "DEMO-E01",
                                  "name": "Salle Démonstration Admin",
                                  "building": "Administration",
                                  "capacity": 24,
                                  "equipmentIds": ["%s"]
                                }
                                """.formatted(hdmiEq)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.active").value(true))
                .andReturn().getResponse().getContentAsString();
        UUID roomId = UUID.fromString(JsonPath.read(createdRoomBody, "$.id"));

        // 2. STUDENT réserve cette salle.
        Instant firstSlotStart = BASE_NOW.plus(Duration.ofHours(1));
        String studentResId = createReservation(studentAuth, roomId, firstSlotStart);

        // 3. ADMIN désactive la salle.
        mvc.perform(patch("/api/admin/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));

        // 4. La réservation existante reste CONFIRMED malgré la désactivation de la salle.
        mvc.perform(ReservationApiContract.getById(studentAuth, studentResId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.displayStatus").value("CONFIRMED"));
        assertThat(fixtures.countConfirmed(roomId)).isEqualTo(1);

        // 5. ADMIN révoque la réservation pendant son déroulement (ex. au cours du 3e jour).
        Instant revocationInstant = firstSlotStart.plus(Duration.ofHours(54));
        clock.setInstant(revocationInstant);
        reauthenticateAll();

        String reason = "Travaux de mise aux normes électriques";
        mvc.perform(ReservationApiContract.revoke(adminAuth, studentResId, reason))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"))
                .andExpect(jsonPath("$.displayStatus").value("REVOKED"))
                .andExpect(jsonPath("$.revokedBy").value(adminId.toString()))
                .andExpect(jsonPath("$.revokedAt").value(revocationInstant.toString()))
                .andExpect(jsonPath("$.revocationReason").value(reason));

        // 6. STUDENT constate la révocation et son motif dans Mes réservations.
        mvc.perform(ReservationApiContract.listMine(studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(studentResId))
                .andExpect(jsonPath("$[0].status").value("REVOKED"))
                .andExpect(jsonPath("$[0].displayStatus").value("REVOKED"))
                .andExpect(jsonPath("$[0].revokedBy").value(adminId.toString()))
                .andExpect(jsonPath("$[0].revocationReason").value(reason));

        // 7. La salle reste UNAVAILABLE tant qu'elle est désactivée, et non réservable.
        Instant secondSlotStart = revocationInstant.plus(Duration.ofHours(2));
        mvc.perform(get("/api/rooms/{id}/availability", roomId)
                        .header(HttpHeaders.AUTHORIZATION, staffAuth)
                        .param("startAt", secondSlotStart.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("UNAVAILABLE"));
        mvc.perform(ReservationApiContract.create(staffAuth, roomId, secondSlotStart))
                .andExpect(status().isBadRequest());

        // 8. ADMIN réactive la salle.
        mvc.perform(patch("/api/admin/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true));

        // 9. La disponibilité redevient AVAILABLE pour un créneau futur libre et la salle revient au catalogue.
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, staffAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(roomId.toString()));

        mvc.perform(get("/api/rooms/{id}/availability", roomId)
                        .header(HttpHeaders.AUTHORIZATION, staffAuth)
                        .param("startAt", secondSlotStart.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        // 10. STAFF effectue une nouvelle réservation.
        String staffResId = createReservation(staffAuth, roomId, secondSlotStart);

        // 11. ADMIN consulte l'historique complet via GET /api/admin/reservations.
        // Tri déterministe : startAt DESC -> la nouvelle réservation STAFF apparaît en index 0,
        // l'ancienne réservation révoquée STUDENT en index 1.
        mvc.perform(get("/api/admin/reservations")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .param("roomId", roomId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value(staffResId))
                .andExpect(jsonPath("$[0].userId").value(staffId.toString()))
                .andExpect(jsonPath("$[0].userFullName").value("Karim Mansour"))
                .andExpect(jsonPath("$[0].userEmail").value(STAFF_EMAIL))
                .andExpect(jsonPath("$[0].status").value("CONFIRMED"))
                .andExpect(jsonPath("$[0].displayStatus").value("CONFIRMED"))
                .andExpect(jsonPath("$[1].id").value(studentResId))
                .andExpect(jsonPath("$[1].userId").value(studentId.toString()))
                .andExpect(jsonPath("$[1].userFullName").value("Nadia Benali"))
                .andExpect(jsonPath("$[1].userEmail").value(STUDENT_EMAIL))
                .andExpect(jsonPath("$[1].status").value("REVOKED"))
                .andExpect(jsonPath("$[1].displayStatus").value("REVOKED"))
                .andExpect(jsonPath("$[1].revokedBy").value(adminId.toString()))
                .andExpect(jsonPath("$[1].revokedAt").value(revocationInstant.toString()))
                .andExpect(jsonPath("$[1].revocationReason").value(reason));

        assertThat(fixtures.countConfirmed(roomId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations WHERE room_id = ?",
                Integer.class, roomId)).isEqualTo(2);
    }

    // ---- Outils -----------------------------------------------------------------------------------

    private void reauthenticateAll() throws Exception {
        studentAuth = loginBearer(STUDENT_EMAIL);
        staffAuth = loginBearer(STAFF_EMAIL);
        adminAuth = loginBearer(ADMIN_EMAIL);
    }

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
}
