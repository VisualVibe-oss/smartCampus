package com.example.demo.postgres;

import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Seul endroit des tests PostgreSQL qui connaît le contrat HTTP et JSON des réservations.
 *
 * <p>Adaptation prévue lors de l'intégration avec la mission 06 (branche {@code feat/SC-192-rbac-crud},
 * commit {@code c258dae}, PR #15) :
 * <ul>
 *   <li>{@link #create} : supprimer {@code userId} du JSON ({@code ReservationCreateRequest} n'accepte
 *       plus que {@code roomId} et {@code startAt}) et transmettre le jeton Bearer du titulaire ;</li>
 *   <li>{@link #cancel} : remplacer {@code PUT /api/reservations/{id}} par
 *       {@code PATCH /api/reservations/{id}/cancel} sans corps, avec le jeton Bearer du titulaire ;</li>
 *   <li>{@link #revoke} : remplacer {@code PUT /api/reservations/{id}} par
 *       {@code PATCH /api/admin/reservations/{id}/revoke} avec {@code {"reason":"..."}} et le jeton
 *       Bearer d'un compte {@code ADMIN}.</li>
 * </ul>
 * Les scénarios de {@link ReservationApiPostgresIT} n'auront qu'à passer les jetons Bearer à ces
 * trois méthodes, sans modifier leurs assertions métier.
 */
public final class ReservationApiContract {

    public static final String COLLECTION_PATH = "/api/reservations";

    private ReservationApiContract() {
    }

    public static String createBody(UUID roomId, UUID userId, Instant startAt) {
        return """
                {"roomId":"%s","userId":"%s","startAt":"%s"}
                """.formatted(roomId, userId, startAt);
    }

    public static String cancelBody(UUID roomId, UUID userId, Instant startAt) {
        return """
                {"roomId":"%s","userId":"%s","startAt":"%s","status":"CANCELLED"}
                """.formatted(roomId, userId, startAt);
    }

    public static String revokeBody(UUID roomId, UUID userId, Instant startAt, UUID adminId, String reason) {
        return """
                {"roomId":"%s","userId":"%s","startAt":"%s","status":"REVOKED","revokedBy":"%s","revocationReason":"%s"}
                """.formatted(roomId, userId, startAt, adminId, reason);
    }

    public static MockHttpServletRequestBuilder create(String authorization, UUID roomId, UUID userId,
                                                       Instant startAt) {
        return create(authorization, createBody(roomId, userId, startAt));
    }

    public static MockHttpServletRequestBuilder create(String authorization, String body) {
        return withAuthorization(post(COLLECTION_PATH), authorization).contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    public static MockHttpServletRequestBuilder cancel(String authorization, String reservationId, UUID roomId,
                                                       UUID userId, Instant startAt) {
        return update(authorization, reservationId, cancelBody(roomId, userId, startAt));
    }

    public static MockHttpServletRequestBuilder revoke(String authorization, String reservationId, UUID roomId,
                                                       UUID userId, Instant startAt, UUID adminId, String reason) {
        return update(authorization, reservationId, revokeBody(roomId, userId, startAt, adminId, reason));
    }

    public static MockHttpServletRequestBuilder update(String authorization, String reservationId, String body) {
        return withAuthorization(put(COLLECTION_PATH + "/" + reservationId), authorization)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    /** {@code authorization} null : appel anonyme (comportement actuel de main avant intégration PR #15). */
    private static MockHttpServletRequestBuilder withAuthorization(MockHttpServletRequestBuilder builder,
                                                                   String authorization) {
        return authorization == null ? builder : builder.header("Authorization", authorization);
    }
}
