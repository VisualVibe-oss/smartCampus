package com.example.demo.postgres;

import com.example.demo.config.DemoAccountInitializer;
import com.example.demo.config.DemoReferenceDataInitializer;
import com.jayway.jsonpath.JsonPath;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Validation PostgreSQL 17 réelle du chargement des données de référence de démonstration (SC-26) :
 * profils {@code postgres,demo} avec Flyway V1–V10 + {@code ddl-auto=validate}, idempotence sur
 * redémarrage réel, préservation des données existantes/modifiées, compatibilité avec les comptes
 * de démonstration et le catalogue, et absence totale de seed sous {@code postgres} seul.
 */
class DemoReferenceDataPostgresIT {

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Test
    void postgresProfileAloneDoesNotSeedDemoAccountsOrReferenceData() {
        try (IsolatedDatabase db = IsolatedDatabase.create("sc26_no_seed");
             ConfigurableApplicationContext ctx = ApplicationOnDatabase.start(db)) {

            assertThat(ctx.getBeanProvider(DemoAccountInitializer.class).getIfAvailable()).isNull();
            assertThat(ctx.getBeanProvider(DemoReferenceDataInitializer.class).getIfAvailable()).isNull();

            JdbcTemplate jdbc = db.jdbc();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM equipments", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM rooms", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM room_equipments", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations", Integer.class)).isZero();
        }
    }

    @Test
    void postgresAndDemoProfilesSeedIdempotentlyPreserveManualEditsAndServeCatalogue() throws Exception {
        try (IsolatedDatabase db = IsolatedDatabase.create("sc26_demo_pg")) {
            JdbcTemplate jdbc = db.jdbc();
            int expectedLinks = DemoReferenceDataInitializer.DEFAULT_ROOMS.stream()
                    .mapToInt(spec -> spec.equipmentNames().size())
                    .sum();

            // 1) Premier démarrage complet (Flyway V1–V10 + Hibernate validate + DemoAccount + DemoReferenceData).
            try (ConfigurableApplicationContext firstRun =
                         ApplicationOnDatabase.start(db, List.of("postgres", "demo"))) {
                assertThat(firstRun.getBean(DemoAccountInitializer.class)).isNotNull();
                assertThat(firstRun.getBean(DemoReferenceDataInitializer.class)).isNotNull();

                assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isEqualTo(3);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM equipments", Integer.class))
                        .isEqualTo(DemoReferenceDataInitializer.DEFAULT_EQUIPMENTS.size());
                assertThat(jdbc.queryForObject("SELECT count(*) FROM rooms", Integer.class))
                        .isEqualTo(DemoReferenceDataInitializer.DEFAULT_ROOMS.size());
                assertThat(jdbc.queryForObject("SELECT count(*) FROM room_equipments", Integer.class))
                        .isEqualTo(expectedLinks);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations", Integer.class)).isZero();

                // Vérification HTTP réelle via les comptes de démonstration.
                String baseUrl = baseUrl(firstRun);
                String studentToken = login(baseUrl, "student.demo@smartcampus.test", "DemoStudent123!");
                String adminToken = login(baseUrl, "admin.demo@smartcampus.test", "DemoAdmin123!");

                HttpResponse<String> catalogue = get(baseUrl + "/api/rooms", studentToken);
                assertThat(catalogue.statusCode()).isEqualTo(200);
                assertThat((Integer) JsonPath.read(catalogue.body(), "$.length()")).isEqualTo(10);

                HttpResponse<String> adminRooms = get(baseUrl + "/api/admin/rooms", adminToken);
                assertThat(adminRooms.statusCode()).isEqualTo(200);
                assertThat((Integer) JsonPath.read(adminRooms.body(), "$.length()")).isEqualTo(12);

                String activeRoomId = JsonPath.read(catalogue.body(), "$[0].id");
                String futureStart = Instant.now().plus(14, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString();
                HttpResponse<String> availability = get(
                        baseUrl + "/api/rooms/" + activeRoomId + "/availability?startAt=" + futureStart,
                        studentToken);
                assertThat(availability.statusCode()).isEqualTo(200);
                assertThat((String) JsonPath.read(availability.body(), "$.status")).isEqualTo("AVAILABLE");

                // Modifications manuelles persistées en PostgreSQL avant redémarrage :
                // - création d'une salle et d'un équipement manuels ;
                // - modification d'une salle de démonstration via PATCH admin.
                HttpResponse<String> createdEq = postJson(baseUrl + "/api/equipment", adminToken,
                        "{\"name\":\"Caméra 4K\"}");
                assertThat(createdEq.statusCode()).isEqualTo(201);
                String customEqId = JsonPath.read(createdEq.body(), "$.id");

                HttpResponse<String> createdRoom = postJson(baseUrl + "/api/admin/rooms", adminToken,
                        """
                        {"code":"LAB-99","name":"Salle Spéciale","building":"Innovation","capacity":15,"equipmentIds":["%s"]}
                        """.formatted(customEqId));
                assertThat(createdRoom.statusCode()).isEqualTo(201);

                UUID sci101Id = jdbc.queryForObject(
                        "SELECT id FROM rooms WHERE building = 'Sciences' AND code = 'SCI-101'", UUID.class);
                HttpResponse<String> patched = patchJson(baseUrl + "/api/admin/rooms/" + sci101Id, adminToken,
                        """
                        {"name":"Salle Lavoisier Modifiée","capacity":48,"active":false,"equipmentIds":["%s"]}
                        """.formatted(customEqId));
                assertThat(patched.statusCode()).isEqualTo(200);
            }

            // 2) Second démarrage réel sur la même base PostgreSQL : zéro doublon, zéro écrasement.
            try (ConfigurableApplicationContext secondRun =
                         ApplicationOnDatabase.start(db, List.of("postgres", "demo"))) {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isEqualTo(3);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM equipments", Integer.class))
                        .isEqualTo(DemoReferenceDataInitializer.DEFAULT_EQUIPMENTS.size() + 1);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM rooms", Integer.class))
                        .isEqualTo(DemoReferenceDataInitializer.DEFAULT_ROOMS.size() + 1);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations", Integer.class)).isZero();

                Map<String, Object> modifiedSeeded = jdbc.queryForMap(
                        "SELECT name, capacity, is_active FROM rooms WHERE building = 'Sciences' AND code = 'SCI-101'");
                assertThat(modifiedSeeded.get("name")).isEqualTo("Salle Lavoisier Modifiée");
                assertThat(modifiedSeeded.get("capacity")).isEqualTo(48);
                assertThat(modifiedSeeded.get("is_active")).isEqualTo(false);

                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM rooms WHERE building = 'Innovation' AND code = 'LAB-99'", Integer.class))
                        .isEqualTo(1);

                // Vérifie que les comptes démo et le catalogue restent opérationnels après redémarrage.
                String baseUrl = baseUrl(secondRun);
                String studentToken = login(baseUrl, "student.demo@smartcampus.test", "DemoStudent123!");
                HttpResponse<String> catalogue = get(baseUrl + "/api/rooms", studentToken);
                assertThat(catalogue.statusCode()).isEqualTo(200);
                // 10 actives initiales - 1 désactivée (SCI-101) + 1 ajoutée (LAB-99) = 10 actives.
                assertThat((Integer) JsonPath.read(catalogue.body(), "$.length()")).isEqualTo(10);
                assertThat(catalogue.body()).contains("LAB-99").doesNotContain("SCI-101");
            }
        }
    }

    @Test
    void demoReferenceDataCanBeDisabledIndependentlyEvenWhenDemoSeedIsEnabled() {
        try (IsolatedDatabase db = IsolatedDatabase.create("sc26_ref_off");
             ConfigurableApplicationContext ctx = ApplicationOnDatabase.start(
                     db,
                     List.of("postgres"),
                     "--smartcampus.demo.seed=true",
                     "--smartcampus.demo.reference-data.seed=false")) {

            assertThat(ctx.getBeanProvider(DemoAccountInitializer.class).getIfAvailable()).isNotNull();
            assertThat(ctx.getBeanProvider(DemoReferenceDataInitializer.class).getIfAvailable()).isNull();

            JdbcTemplate jdbc = db.jdbc();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isEqualTo(3);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM equipments", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM rooms", Integer.class)).isZero();
        }
    }

    @Test
    void globalSeedFalseOverridesDemoProfileOnPostgres() {
        try (IsolatedDatabase db = IsolatedDatabase.create("sc26_demo_off");
             ConfigurableApplicationContext ctx = ApplicationOnDatabase.start(
                     db,
                     List.of("postgres", "demo"),
                     "--smartcampus.demo.seed=false")) {

            assertThat(ctx.getBeanProvider(DemoAccountInitializer.class).getIfAvailable()).isNull();
            assertThat(ctx.getBeanProvider(DemoReferenceDataInitializer.class).getIfAvailable()).isNull();

            JdbcTemplate jdbc = db.jdbc();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM equipments", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM rooms", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM room_equipments", Integer.class)).isZero();
        }
    }

    @Test
    void globalSeedFalseWinsOverReferenceDataSeedTrueOnPostgres() {
        try (IsolatedDatabase db = IsolatedDatabase.create("sc26_global_wins");
             ConfigurableApplicationContext ctx = ApplicationOnDatabase.start(
                     db,
                     List.of("postgres"),
                     "--smartcampus.demo.seed=false",
                     "--smartcampus.demo.reference-data.seed=true")) {

            assertThat(ctx.getBeanProvider(DemoAccountInitializer.class).getIfAvailable()).isNull();
            assertThat(ctx.getBeanProvider(DemoReferenceDataInitializer.class).getIfAvailable()).isNull();

            JdbcTemplate jdbc = db.jdbc();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM equipments", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM rooms", Integer.class)).isZero();
        }
    }

    private static String baseUrl(ConfigurableApplicationContext context) {
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        return "http://127.0.0.1:" + port;
    }

    private String login(String baseUrl, String email, String password) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/auth/login"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return JsonPath.read(response.body(), "$.token");
    }

    private HttpResponse<String> get(String url, String bearerToken) throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create(url))
                        .header("Authorization", "Bearer " + bearerToken)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(String url, String bearerToken, String json) throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create(url))
                        .header("Authorization", "Bearer " + bearerToken)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patchJson(String url, String bearerToken, String json) throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create(url))
                        .header("Authorization", "Bearer " + bearerToken)
                        .header("Content-Type", "application/json")
                        .method("PATCH", HttpRequest.BodyPublishers.ofString(json))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
