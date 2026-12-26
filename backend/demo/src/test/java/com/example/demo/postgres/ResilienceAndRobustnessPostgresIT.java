package com.example.demo.postgres;

import com.example.demo.config.DemoReferenceDataInitializer;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import static com.example.demo.postgres.DatabaseFixtures.RESERVATION_DURATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SC-59 — Suite de tests de robustesse et résilience sur bases PostgreSQL 17 éphémères et isolées
 * ({@link IsolatedDatabase}, {@link ApplicationOnDatabase}) avec un véritable serveur HTTP Tomcat
 * sur port aléatoire ({@code --server.port=0}) et un véritable client HTTP ({@link HttpClient}).
 *
 * <p>Ne touche jamais aux conteneurs personnels ni aux bases de développement existantes.
 */
class ResilienceAndRobustnessPostgresIT {

    private static final String PASSWORD = "RobustPassword123!";

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    /**
     * Scénario A — Redémarrage applicatif complet sur la même base PostgreSQL 17 isolée :
     * persistance intégrale, zéro doublon, historique Flyway strictement inchangé, réservations
     * consultables et API pleinement opérationnelle après redémarrage.
     */
    @Test
    void scenarioA_applicationRestartPreservesDataFlywayHistoryAndApiOperability() throws Exception {
        try (IsolatedDatabase db = IsolatedDatabase.create("sc59_restart")) {
            JdbcTemplate jdbc = db.jdbc();
            Instant slot1 = Instant.now().plus(20, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
            Instant slot2 = slot1.plus(RESERVATION_DURATION);

            String studentToken;
            String customUserId;
            String roomId;
            String firstReservationId;
            List<Map<String, Object>> flywayBeforeRestart;
            int usersBefore;
            int roomsBefore;
            int equipmentsBefore;
            int roomLinksBefore;

            // 1 & 2. Démarrage initial avec profils postgres + demo, création de comptes et réservations.
            try (ConfigurableApplicationContext firstContext =
                         ApplicationOnDatabase.start(db, List.of("postgres", "demo"))) {
                String baseUrl = baseUrl(firstContext);
                String adminToken = login(baseUrl, "admin.demo@smartcampus.test", "DemoAdmin123!");
                studentToken = login(baseUrl, "student.demo@smartcampus.test", "DemoStudent123!");

                HttpResponse<String> createdUser = postJson(baseUrl + "/api/users", adminToken, """
                        {
                          "email": "resilience.staff@univ.test",
                          "password": "%s",
                          "fullName": "Staff Résilience",
                          "role": "STAFF"
                        }
                        """.formatted(PASSWORD));
                assertThat(createdUser.statusCode()).isEqualTo(201);
                customUserId = JsonPath.read(createdUser.body(), "$.id");

                HttpResponse<String> catalogue = get(baseUrl + "/api/rooms", studentToken);
                assertThat(catalogue.statusCode()).isEqualTo(200);
                roomId = JsonPath.read(catalogue.body(), "$[0].id");

                HttpResponse<String> booking = postJson(baseUrl + "/api/reservations", studentToken,
                        "{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, slot1));
                assertThat(booking.statusCode()).isEqualTo(201);
                firstReservationId = JsonPath.read(booking.body(), "$.id");

                flywayBeforeRestart = readFlywayHistory(jdbc);
                assertThat(flywayBeforeRestart).hasSize(10);
                usersBefore = count(jdbc, "users");
                roomsBefore = count(jdbc, "rooms");
                equipmentsBefore = count(jdbc, "equipments");
                roomLinksBefore = count(jdbc, "room_equipments");
                assertThat(usersBefore).isEqualTo(4); // 3 démo + 1 créé
                assertThat(roomsBefore).isEqualTo(DemoReferenceDataInitializer.DEFAULT_ROOMS.size());
                assertThat(equipmentsBefore).isEqualTo(DemoReferenceDataInitializer.DEFAULT_EQUIPMENTS.size());
                assertThat(count(jdbc, "reservations")).isEqualTo(1);
            }
            // 3. Contexte Spring fermé proprement.

            // 4. Redémarrage complet sur la même base isolée.
            try (ConfigurableApplicationContext secondContext =
                         ApplicationOnDatabase.start(db, List.of("postgres", "demo"))) {
                String baseUrl = baseUrl(secondContext);

                // 5, 6 & 7. Persistance, zéro doublon et cohérence stricte de l'historique Flyway.
                assertThat(readFlywayHistory(jdbc)).isEqualTo(flywayBeforeRestart);
                assertThat(count(jdbc, "users")).isEqualTo(usersBefore);
                assertThat(count(jdbc, "rooms")).isEqualTo(roomsBefore);
                assertThat(count(jdbc, "equipments")).isEqualTo(equipmentsBefore);
                assertThat(count(jdbc, "room_equipments")).isEqualTo(roomLinksBefore);
                assertThat(count(jdbc, "reservations")).isEqualTo(1);

                // 8. Réservations consultables après redémarrage (session persistée + reconnexion).
                HttpResponse<String> health = get(baseUrl + "/actuator/health", null);
                assertThat(health.statusCode()).isEqualTo(200);
                assertThat(health.body()).contains("\"UP\"");

                HttpResponse<String> mineWithPersistedSession = get(baseUrl + "/api/reservations/me", studentToken);
                assertThat(mineWithPersistedSession.statusCode()).isEqualTo(200);
                assertThat((Integer) JsonPath.read(mineWithPersistedSession.body(), "$.length()")).isEqualTo(1);
                assertThat((String) JsonPath.read(mineWithPersistedSession.body(), "$[0].id"))
                        .isEqualTo(firstReservationId);

                // 9. L'API reste pleinement opérationnelle : login du compte créé avant redémarrage,
                // réservation adjacente acceptée et consultation admin complète.
                String customStaffToken = login(baseUrl, "resilience.staff@univ.test", PASSWORD);
                HttpResponse<String> adjacentBooking = postJson(baseUrl + "/api/reservations", customStaffToken,
                        "{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, slot2));
                assertThat(adjacentBooking.statusCode()).isEqualTo(201);
                assertThat((String) JsonPath.read(adjacentBooking.body(), "$.userId")).isEqualTo(customUserId);

                String adminToken = login(baseUrl, "admin.demo@smartcampus.test", "DemoAdmin123!");
                HttpResponse<String> adminList = get(baseUrl + "/api/admin/reservations", adminToken);
                assertThat(adminList.statusCode()).isEqualTo(200);
                assertThat((Integer) JsonPath.read(adminList.body(), "$.length()")).isEqualTo(2);
            }
        }
    }

    /**
     * Scénario B — Indisponibilité temporaire réelle et contrôlée de l'API locale de test :
     * échec maîtrisé pendant l'arrêt, aucune réservation involontaire, puis reprise complète
     * après redémarrage sur la même base isolée.
     */
    @Test
    void scenarioB_temporaryApiOutageFailsCleanlyAndRecoversWithoutDuplicateBookings() throws Exception {
        try (IsolatedDatabase db = IsolatedDatabase.create("sc59_outage")) {
            JdbcTemplate jdbc = db.jdbc();
            Instant slot1 = Instant.now().plus(25, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
            Instant slot2 = slot1.plus(RESERVATION_DURATION);

            String stoppedBaseUrl;
            String studentToken;
            UUID roomId;
            String reservationId;

            // Phase 1 : serveur opérationnel, création d'une réservation.
            try (ConfigurableApplicationContext firstServer = ApplicationOnDatabase.start(db)) {
                DatabaseFixtures fixtures = new DatabaseFixtures(jdbc, firstServer.getBean(PasswordEncoder.class));
                fixtures.loginUser("outage.student@univ.test", "Student Outage", "STUDENT", PASSWORD);
                roomId = fixtures.room("Sciences", "OUT-101", "Salle Résilience", 25, true);

                stoppedBaseUrl = baseUrl(firstServer);
                studentToken = login(stoppedBaseUrl, "outage.student@univ.test", PASSWORD);

                HttpResponse<String> created = postJson(stoppedBaseUrl + "/api/reservations", studentToken,
                        "{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, slot1));
                assertThat(created.statusCode()).isEqualTo(201);
                reservationId = JsonPath.read(created.body(), "$.id");
            }

            // Phase 2 : API arrêtée — chaque tentative HTTP échoue proprement (IOException) sans altérer la base.
            assertThatThrownBy(() -> get(stoppedBaseUrl + "/actuator/health", null))
                    .isInstanceOf(IOException.class);
            assertThatThrownBy(() -> get(stoppedBaseUrl + "/api/reservations/me", studentToken))
                    .isInstanceOf(IOException.class);
            assertThatThrownBy(() -> postJson(stoppedBaseUrl + "/api/reservations", studentToken,
                    "{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, slot2)))
                    .isInstanceOf(IOException.class);

            assertThat(count(jdbc, "reservations")).isEqualTo(1);

            // Phase 3 : reprise du service sur la même base isolée.
            try (ConfigurableApplicationContext recoveredServer = ApplicationOnDatabase.start(db)) {
                String recoveredBaseUrl = baseUrl(recoveredServer);

                HttpResponse<String> health = get(recoveredBaseUrl + "/actuator/health", null);
                assertThat(health.statusCode()).isEqualTo(200);

                // Les données initiales sont conservées et lisibles.
                HttpResponse<String> mine = get(recoveredBaseUrl + "/api/reservations/me", studentToken);
                assertThat(mine.statusCode()).isEqualTo(200);
                assertThat((Integer) JsonPath.read(mine.body(), "$.length()")).isEqualTo(1);
                assertThat((String) JsonPath.read(mine.body(), "$[0].id")).isEqualTo(reservationId);

                // Rejouer la réservation déjà existante renvoie 409 sans duplication.
                HttpResponse<String> duplicateAttempt = postJson(recoveredBaseUrl + "/api/reservations", studentToken,
                        "{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, slot1));
                assertThat(duplicateAttempt.statusCode()).isEqualTo(409);
                assertThat(count(jdbc, "reservations")).isEqualTo(1);

                // Un nouveau créneau libre est désormais réservable normalement.
                HttpResponse<String> newBooking = postJson(recoveredBaseUrl + "/api/reservations", studentToken,
                        "{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, slot2));
                assertThat(newBooking.statusCode()).isEqualTo(201);
                assertThat(count(jdbc, "reservations")).isEqualTo(2);
            }
        }
    }

    /**
     * Scénario C — Requêtes invalides : JSON mal formé, champs obligatoires absents, UUID invalides,
     * dates invalides, capacité négative/nulle, intervalle temporel incohérent, champs inconnus et
     * références inexistantes → réponses HTTP cohérentes (400/404), aucune fuite de stacktrace,
     * aucune persistance partielle en PostgreSQL.
     */
    @Test
    void scenarioC_invalidRequestsReturnConsistentHttpErrorsWithoutPartialPersistence() throws Exception {
        try (IsolatedDatabase db = IsolatedDatabase.create("sc59_invalid");
             ConfigurableApplicationContext ctx = ApplicationOnDatabase.start(db)) {

            JdbcTemplate jdbc = db.jdbc();
            DatabaseFixtures fixtures = new DatabaseFixtures(jdbc, ctx.getBean(PasswordEncoder.class));
            UUID studentId = fixtures.loginUser("invalid.student@univ.test", "Student Invalid", "STUDENT", PASSWORD);
            fixtures.loginUser("invalid.admin@univ.test", "Admin Invalid", "ADMIN", PASSWORD);
            UUID existingEq = fixtures.equipment("Projecteur");
            UUID existingRoom = fixtures.room("Sciences", "VAL-101", "Salle Validation", 30, true);
            fixtures.equip(existingRoom, existingEq);

            String baseUrl = baseUrl(ctx);
            String studentToken = login(baseUrl, "invalid.student@univ.test", PASSWORD);
            String adminToken = login(baseUrl, "invalid.admin@univ.test", PASSWORD);
            Instant futureStart = Instant.now().plus(10, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
            Instant pastStart = Instant.now().minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);

            int roomsBefore = count(jdbc, "rooms");
            int roomLinksBefore = count(jdbc, "room_equipments");
            int equipmentsBefore = count(jdbc, "equipments");
            int usersBefore = count(jdbc, "users");
            int reservationsBefore = count(jdbc, "reservations");

            // 1. JSON mal formé -> 400.
            assertError(postJson(baseUrl + "/api/reservations", studentToken, "{not-valid-json"), 400);
            assertError(postJson(baseUrl + "/api/admin/rooms", adminToken, "{\"code\":\"A1\","), 400);
            assertError(postJson(baseUrl + "/api/auth/login", null, "{broken"), 400);

            // 2. Champs obligatoires absents -> 400.
            assertError(postJson(baseUrl + "/api/reservations", studentToken, "{}"), 400);
            assertError(postJson(baseUrl + "/api/admin/rooms", adminToken, "{}"), 400);
            assertError(postJson(baseUrl + "/api/equipment", adminToken, "{}"), 400);
            assertError(postJson(baseUrl + "/api/users", adminToken, "{}"), 400);
            assertError(get(baseUrl + "/api/rooms/" + existingRoom + "/availability", studentToken), 400);

            // 3. UUID invalide -> 400.
            assertError(get(baseUrl + "/api/rooms/not-a-uuid", studentToken), 400);
            assertError(get(baseUrl + "/api/rooms/not-a-uuid/availability?startAt=" + futureStart, studentToken), 400);
            assertError(get(baseUrl + "/api/reservations/not-a-uuid", studentToken), 400);
            assertError(postJson(baseUrl + "/api/reservations", studentToken,
                    "{\"roomId\":\"not-a-uuid\",\"startAt\":\"%s\"}".formatted(futureStart)), 400);
            assertError(get(baseUrl + "/api/admin/reservations?roomId=not-a-uuid", adminToken), 400);

            // 4. Dates invalides ou dans le passé -> 400.
            assertError(postJson(baseUrl + "/api/reservations", studentToken,
                    "{\"roomId\":\"%s\",\"startAt\":\"2027-05-01\"}".formatted(existingRoom)), 400);
            assertError(postJson(baseUrl + "/api/reservations", studentToken,
                    "{\"roomId\":\"%s\",\"startAt\":\"date-invalide\"}".formatted(existingRoom)), 400);
            assertError(postJson(baseUrl + "/api/reservations", studentToken,
                    "{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(existingRoom, pastStart)), 400);
            assertError(get(baseUrl + "/api/rooms/" + existingRoom + "/availability?startAt=date-invalide",
                    studentToken), 400);
            assertError(get(baseUrl + "/api/admin/reservations?from=not-a-date", adminToken), 400);

            // 5. Capacité négative ou nulle -> 400.
            assertError(postJson(baseUrl + "/api/admin/rooms", adminToken, """
                    {"code":"NEG-1","name":"Capacité négative","building":"Sciences","capacity":-5,"equipmentIds":[]}
                    """), 400);
            assertError(postJson(baseUrl + "/api/admin/rooms", adminToken, """
                    {"code":"ZERO-1","name":"Capacité nulle","building":"Sciences","capacity":0,"equipmentIds":[]}
                    """), 400);
            assertError(patchJson(baseUrl + "/api/admin/rooms/" + existingRoom, adminToken,
                    "{\"capacity\":-10}"), 400);

            // 6. Intervalle temporel incohérent (from > to et from == to) -> 400.
            assertError(get(baseUrl + "/api/admin/reservations?from=2027-06-10T00:00:00Z&to=2027-06-01T00:00:00Z",
                    adminToken), 400);
            assertError(get(baseUrl + "/api/admin/reservations?from=2027-06-10T00:00:00Z&to=2027-06-10T00:00:00Z",
                    adminToken), 400);

            // 7. Champs inconnus (rejet strict fail-on-unknown-properties) -> 400.
            assertError(postJson(baseUrl + "/api/reservations", studentToken, """
                    {"roomId":"%s","startAt":"%s","userId":"%s"}
                    """.formatted(existingRoom, futureStart, studentId)), 400);
            assertError(postJson(baseUrl + "/api/reservations", studentToken, """
                    {"roomId":"%s","startAt":"%s","unexpectedField":"boom"}
                    """.formatted(existingRoom, futureStart)), 400);
            assertError(postJson(baseUrl + "/api/admin/rooms", adminToken, """
                    {"id":"%s","code":"UNK-1","name":"Salle Inconnue","building":"Sciences","capacity":20,"equipmentIds":[]}
                    """.formatted(UUID.randomUUID())), 400);
            assertError(patchJson(baseUrl + "/api/admin/rooms/" + existingRoom, adminToken,
                    "{\"is_active\":false}"), 400);

            // 8. Références inexistantes -> 404 sans persistance partielle.
            UUID unknownId = UUID.randomUUID();
            assertError(postJson(baseUrl + "/api/reservations", studentToken,
                    "{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(unknownId, futureStart)), 404);
            assertError(postJson(baseUrl + "/api/admin/rooms", adminToken, """
                    {"code":"MISS-EQ","name":"Salle Équipement Absent","building":"Sciences","capacity":20,"equipmentIds":["%s","%s"]}
                    """.formatted(existingEq, unknownId)), 404);
            assertError(get(baseUrl + "/api/rooms/" + unknownId, studentToken), 404);
            assertError(get(baseUrl + "/api/rooms/" + unknownId + "/availability?startAt=" + futureStart,
                    studentToken), 404);
            assertError(patchJson(baseUrl + "/api/reservations/" + unknownId + "/cancel", studentToken, null), 404);
            assertError(patchJson(baseUrl + "/api/admin/reservations/" + unknownId + "/revoke", adminToken,
                    "{\"reason\":\"Inexistante\"}"), 404);

            // Vérification finale : ZERO donnée partielle persistée en PostgreSQL.
            assertThat(count(jdbc, "rooms")).isEqualTo(roomsBefore);
            assertThat(count(jdbc, "room_equipments")).isEqualTo(roomLinksBefore);
            assertThat(count(jdbc, "equipments")).isEqualTo(equipmentsBefore);
            assertThat(count(jdbc, "users")).isEqualTo(usersBefore);
            assertThat(count(jdbc, "reservations")).isEqualTo(reservationsBefore);
            assertThat(jdbc.queryForObject("SELECT capacity FROM rooms WHERE id = ?", Integer.class, existingRoom))
                    .isEqualTo(30);
            assertThat(jdbc.queryForObject("SELECT is_active FROM rooms WHERE id = ?", Boolean.class, existingRoom))
                    .isTrue();
        }
    }

    /**
     * Scénario D — Tentatives répétées de réservation (séquentielles, simultanées et après redémarrage) :
     * conflit métier 409 attendu, une seule réservation confirmée par salle et créneau, contrainte
     * PostgreSQL anti-chevauchement préservée avant et après redémarrage.
     */
    @Test
    void scenarioD_repeatedReservationSubmissionsNeverDuplicateBeforeOrAfterRestart() throws Exception {
        try (IsolatedDatabase db = IsolatedDatabase.create("sc59_retries")) {
            JdbcTemplate jdbc = db.jdbc();
            Instant slot1 = Instant.now().plus(30, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
            Instant slot2 = slot1.plus(RESERVATION_DURATION);

            UUID roomId;
            String firstReservationId;
            String studentToken;
            String staffToken;

            try (ConfigurableApplicationContext firstContext = ApplicationOnDatabase.start(db)) {
                DatabaseFixtures fixtures = new DatabaseFixtures(jdbc, firstContext.getBean(PasswordEncoder.class));
                fixtures.loginUser("retry.student@univ.test", "Student Retry", "STUDENT", PASSWORD);
                fixtures.loginUser("retry.staff@univ.test", "Staff Retry", "STAFF", PASSWORD);
                roomId = fixtures.room("Informatique", "RET-101", "Salle Retries", 24, true);

                String baseUrl = baseUrl(firstContext);
                studentToken = login(baseUrl, "retry.student@univ.test", PASSWORD);
                staffToken = login(baseUrl, "retry.staff@univ.test", PASSWORD);

                String payload1 = "{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, slot1);

                // 1. Première demande valide -> 201 Created.
                HttpResponse<String> first = postJson(baseUrl + "/api/reservations", studentToken, payload1);
                assertThat(first.statusCode()).isEqualTo(201);
                firstReservationId = JsonPath.read(first.body(), "$.id");

                // 2. Répétitions séquentielles identiques (même utilisateur puis second utilisateur) -> 409.
                for (int i = 0; i < 3; i++) {
                    HttpResponse<String> retry = postJson(baseUrl + "/api/reservations", studentToken, payload1);
                    assertThat(retry.statusCode()).isEqualTo(409);
                }
                HttpResponse<String> otherUserRetry = postJson(baseUrl + "/api/reservations", staffToken, payload1);
                assertThat(otherUserRetry.statusCode()).isEqualTo(409);

                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM reservations WHERE room_id = ? AND start_at = ? AND status = 'CONFIRMED'",
                        Integer.class, roomId, DatabaseFixtures.ts(slot1))).isEqualTo(1);

                // 3. Rafale simultanée (4 requêtes HTTP identiques du même compte sur slot2) -> 1×201, 3×409, 0×500.
                String payload2 = "{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, slot2);
                int burst = 4;
                CyclicBarrier barrier = new CyclicBarrier(burst);
                ExecutorService executor = Executors.newFixedThreadPool(burst);
                try {
                    List<Future<Integer>> futures = new ArrayList<>();
                    for (int i = 0; i < burst; i++) {
                        futures.add(executor.submit(() -> {
                            barrier.await(30, TimeUnit.SECONDS);
                            return postJson(baseUrl + "/api/reservations", studentToken, payload2).statusCode();
                        }));
                    }
                    List<Integer> statuses = new ArrayList<>();
                    for (Future<Integer> future : futures) {
                        statuses.add(future.get(60, TimeUnit.SECONDS));
                    }
                    assertThat(statuses).filteredOn(code -> code == 201).hasSize(1);
                    assertThat(statuses).filteredOn(code -> code == 409).hasSize(burst - 1);
                    assertThat(statuses).noneMatch(code -> code >= 500);
                } finally {
                    executor.shutdownNow();
                }

                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM reservations WHERE room_id = ? AND status = 'CONFIRMED'",
                        Integer.class, roomId)).isEqualTo(2);
            }

            // 4. Vérification après redémarrage complet sur la même base.
            try (ConfigurableApplicationContext secondContext = ApplicationOnDatabase.start(db)) {
                String baseUrl = baseUrl(secondContext);
                String payload1 = "{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, slot1);

                HttpResponse<String> retryAfterRestart =
                        postJson(baseUrl + "/api/reservations", studentToken, payload1);
                assertThat(retryAfterRestart.statusCode()).isEqualTo(409);

                // Une seule réservation confirmée pour slot1, toujours avec l'identifiant initial.
                UUID persistedSlot1Id = jdbc.queryForObject("""
                        SELECT id FROM reservations
                        WHERE room_id = ? AND start_at = ? AND status = 'CONFIRMED'
                        """, UUID.class, roomId, DatabaseFixtures.ts(slot1));
                assertThat(persistedSlot1Id).isEqualTo(UUID.fromString(firstReservationId));

                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM reservations WHERE room_id = ? AND status = 'CONFIRMED'",
                        Integer.class, roomId)).isEqualTo(2);

                // La contrainte d'exclusion PostgreSQL anti-chevauchement est toujours active.
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM pg_constraint
                        WHERE conrelid = 'reservations'::regclass AND conname = 'no_overlapping_reservations'
                        """, Integer.class)).isEqualTo(1);
            }
        }
    }

    // ---- Outils HTTP et SQL -----------------------------------------------------------------------

    private static String baseUrl(ConfigurableApplicationContext context) {
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        return "http://127.0.0.1:" + port;
    }

    private String login(String baseUrl, String email, String password) throws Exception {
        HttpResponse<String> response = postJson(baseUrl + "/api/auth/login", null,
                "{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password));
        assertThat(response.statusCode()).isEqualTo(200);
        return JsonPath.read(response.body(), "$.token");
    }

    private HttpResponse<String> get(String url, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(String url, String bearerToken, String json) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patchJson(String url, String bearerToken, String json) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        if (json != null) {
            builder.header("Content-Type", "application/json")
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(json));
        } else {
            builder.method("PATCH", HttpRequest.BodyPublishers.noBody());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertError(HttpResponse<String> response, int expectedStatus) {
        assertThat(response.statusCode())
                .as("réponse HTTP inattendue : status=%d body=%s", response.statusCode(), response.body())
                .isEqualTo(expectedStatus);
        assertThat((Integer) JsonPath.read(response.body(), "$.status")).isEqualTo(expectedStatus);
        assertThat((String) JsonPath.read(response.body(), "$.message")).isNotBlank();
        assertThat(response.body())
                .doesNotContain("java.lang.")
                .doesNotContain("org.springframework.")
                .doesNotContain("stacktrace");
    }

    private static int count(JdbcTemplate jdbc, String table) {
        Integer value = jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
        return value == null ? 0 : value;
    }

    private static List<Map<String, Object>> readFlywayHistory(JdbcTemplate jdbc) {
        return jdbc.queryForList("""
                SELECT installed_rank, version, description, script, checksum, success
                FROM flyway_schema_history
                ORDER BY installed_rank ASC
                """);
    }
}
