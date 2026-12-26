package com.example.demo.postgres;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * SC-48 : validation réelle des sondes Actuator sur PostgreSQL 17 (profil postgres, Flyway V1-V10) :
 * - PostgreSQL disponible -> health/liveness/readiness = 200 {"status":"UP"} (GET & HEAD) sans détails sensibles ;
 * - PostgreSQL indisponible -> readiness = 503 {"status":"DOWN"}, liveness reste 200 {"status":"UP"} ;
 * - Rétablissement PostgreSQL -> readiness retrouve 200 {"status":"UP"} ;
 * - Endpoints Actuator non autorisés refusés (401 anonyme).
 */
class ActuatorHealthProbesPostgresIT {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void readinessTracksPostgresqlAvailabilityWhileLivenessRemainsIndependent() throws Exception {
        PostgreSQLContainer pg = PostgresContainerSupport.container();
        try (IsolatedDatabase database = IsolatedDatabase.create("actuator_probes");
             ToggleableTcpProxy proxy = new ToggleableTcpProxy(pg.getHost(), pg.getMappedPort(5432))) {

            String proxiedUrl = "jdbc:postgresql://127.0.0.1:" + proxy.port() + "/" + database.name();

            try (ConfigurableApplicationContext context = ApplicationOnDatabase.startWithUrl(
                    proxiedUrl,
                    database.username(),
                    database.password(),
                    List.of("postgres"),
                    "--spring.datasource.hikari.maximum-pool-size=2",
                    "--spring.datasource.hikari.connection-timeout=1500",
                    "--spring.datasource.hikari.validation-timeout=750")) {

                int serverPort = Integer.parseInt(
                        context.getEnvironment().getRequiredProperty("local.server.port"));

                // 1. PostgreSQL disponible : les trois endpoints retournent 200 UP sans fuite.
                HttpResponse<String> rootUp = sendGet(serverPort, "/actuator/health");
                assertThat(rootUp.statusCode()).isEqualTo(200);
                assertThat(rootUp.body()).contains("\"status\":\"UP\"");
                assertNoSensitiveLeak(rootUp.body());
                assertThat(sendHead(serverPort, "/actuator/health").statusCode()).isEqualTo(200);

                for (String path : List.of("/actuator/health/liveness", "/actuator/health/readiness")) {
                    HttpResponse<String> getResponse = sendGet(serverPort, path);
                    assertThat(getResponse.statusCode()).as("GET %s avec PostgreSQL UP", path).isEqualTo(200);
                    assertThat(getResponse.body()).isEqualTo("{\"status\":\"UP\"}");
                    assertNoSensitiveLeak(getResponse.body());

                    HttpResponse<Void> headResponse = sendHead(serverPort, path);
                    assertThat(headResponse.statusCode()).as("HEAD %s avec PostgreSQL UP", path).isEqualTo(200);
                }

                // Endpoints Actuator non autorisés refusés anonymement.
                for (String path : List.of("/actuator", "/actuator/env", "/actuator/beans",
                        "/actuator/metrics", "/actuator/health/db")) {
                    HttpResponse<String> denied = sendGet(serverPort, path);
                    assertThat(denied.statusCode()).as("GET %s refusé", path).isEqualTo(401);
                }

                // 2. Coupure réseau vers PostgreSQL : readiness passe 503 DOWN, liveness reste 200 UP.
                proxy.cutOutage();

                await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(200)).untilAsserted(() -> {
                    HttpResponse<String> readinessDown = sendGet(serverPort, "/actuator/health/readiness");
                    assertThat(readinessDown.statusCode()).isEqualTo(503);
                    assertThat(readinessDown.body()).isEqualTo("{\"status\":\"DOWN\"}");
                    assertNoSensitiveLeak(readinessDown.body());
                });

                HttpResponse<String> overallDown = sendGet(serverPort, "/actuator/health");
                assertThat(overallDown.statusCode()).isEqualTo(503);
                assertThat(overallDown.body()).contains("\"status\":\"DOWN\"");
                assertNoSensitiveLeak(overallDown.body());

                HttpResponse<String> livenessStillUp = sendGet(serverPort, "/actuator/health/liveness");
                assertThat(livenessStillUp.statusCode()).isEqualTo(200);
                assertThat(livenessStillUp.body()).isEqualTo("{\"status\":\"UP\"}");

                // 3. Rétablissement de PostgreSQL : readiness et health redeviennent 200 UP.
                proxy.restore();

                await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(250)).untilAsserted(() -> {
                    HttpResponse<String> readinessRecovered = sendGet(serverPort, "/actuator/health/readiness");
                    assertThat(readinessRecovered.statusCode()).isEqualTo(200);
                    assertThat(readinessRecovered.body()).isEqualTo("{\"status\":\"UP\"}");

                    HttpResponse<String> healthRecovered = sendGet(serverPort, "/actuator/health");
                    assertThat(healthRecovered.statusCode()).isEqualTo(200);
                    assertThat(healthRecovered.body()).contains("\"status\":\"UP\"");
                    assertNoSensitiveLeak(healthRecovered.body());
                });
            }
        }
    }

    private static HttpResponse<String> sendGet(int port, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<Void> sendHead(int port, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.discarding());
    }

    private static void assertNoSensitiveLeak(String body) {
        String lower = body.toLowerCase();
        assertThat(lower).doesNotContain(
                "components", "details", "jdbc", "postgres", "password", "secret", "hikari", "socket", "exception");
    }

    /**
     * Proxy TCP local jetable pour simuler proprement une coupure et une reprise de PostgreSQL
     * sans perturber le conteneur Testcontainers partagé ni aucun conteneur utilisateur.
     */
    private static final class ToggleableTcpProxy implements AutoCloseable {

        private final String targetHost;
        private final int targetPort;
        private final ServerSocket serverSocket;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final Set<Socket> activeSockets = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean acceptingTraffic = new AtomicBoolean(true);

        ToggleableTcpProxy(String targetHost, int targetPort) throws IOException {
            this.targetHost = targetHost;
            this.targetPort = targetPort;
            this.serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            executor.submit(this::acceptLoop);
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        void cutOutage() {
            acceptingTraffic.set(false);
            closeAllActiveSockets();
        }

        void restore() {
            acceptingTraffic.set(true);
        }

        private void acceptLoop() {
            while (!closed.get()) {
                try {
                    Socket client = serverSocket.accept();
                    if (!acceptingTraffic.get()) {
                        closeQuietly(client);
                        continue;
                    }
                    Socket upstream = new Socket(targetHost, targetPort);
                    activeSockets.add(client);
                    activeSockets.add(upstream);
                    executor.submit(() -> pipe(client, upstream));
                    executor.submit(() -> pipe(upstream, client));
                } catch (IOException ignored) {
                    if (closed.get()) {
                        return;
                    }
                }
            }
        }

        private void pipe(Socket source, Socket destination) {
            try (InputStream in = source.getInputStream(); OutputStream out = destination.getOutputStream()) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (!acceptingTraffic.get()) {
                        break;
                    }
                    out.write(buffer, 0, read);
                    out.flush();
                }
            } catch (IOException ignored) {
                // Fermeture attendue lors d'une coupure simulée ou de la fermeture du pool.
            } finally {
                activeSockets.remove(source);
                activeSockets.remove(destination);
                closeQuietly(source);
                closeQuietly(destination);
            }
        }

        private void closeAllActiveSockets() {
            for (Socket socket : activeSockets) {
                closeQuietly(socket);
            }
            activeSockets.clear();
        }

        private static void closeQuietly(Socket socket) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }

        @Override
        public void close() {
            closed.set(true);
            acceptingTraffic.set(false);
            closeAllActiveSockets();
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            executor.shutdownNow();
        }
    }
}
