package com.example.demo.postgres;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Contrat HTTP et JSON des réservations aligné sur la sécurité RBAC et le cycle de vie (SC-192 / PR #15).
 *
 * <ul>
 *   <li>{@code POST /api/reservations} : corps {@code {"roomId","startAt"}} uniquement, titulaire déduit du jeton Bearer.</li>
 *   <li>{@code GET /api/reservations}, {@code GET /api/reservations/me}, {@code GET /api/reservations/{id}} : authentification requise.</li>
 *   <li>{@code PATCH /api/reservations/{id}/cancel} : réservé au titulaire, sans corps.</li>
 *   <li>{@code PATCH /api/admin/reservations/{id}/revoke} : réservé à {@code ADMIN}, corps facultatif {@code {"reason":"..."}}.</li>
 * </ul>
 */
public final class ReservationApiContract {

    public static final String COLLECTION_PATH = "/api/reservations";
    public static final String MY_RESERVATIONS_PATH = "/api/reservations/me";
    public static final String ADMIN_REVOKE_PATH_TEMPLATE = "/api/admin/reservations/%s/revoke";

    private ReservationApiContract() {
    }

    public static String createBody(UUID roomId, Instant startAt) {
        return """
                {"roomId":"%s","startAt":"%s"}
                """.formatted(roomId, startAt);
    }

    public static String revokeBody(String reason) {
        return """
                {"reason":"%s"}
                """.formatted(reason);
    }

    public static MockHttpServletRequestBuilder create(String authorization, UUID roomId, Instant startAt) {
        return createRaw(authorization, createBody(roomId, startAt));
    }

    public static MockHttpServletRequestBuilder createRaw(String authorization, String body) {
        return withAuthorization(post(COLLECTION_PATH), authorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    public static MockHttpServletRequestBuilder listAll(String authorization) {
        return withAuthorization(get(COLLECTION_PATH), authorization);
    }

    public static MockHttpServletRequestBuilder listMine(String authorization) {
        return withAuthorization(get(MY_RESERVATIONS_PATH), authorization);
    }

    public static MockHttpServletRequestBuilder getById(String authorization, String reservationId) {
        return withAuthorization(get(COLLECTION_PATH + "/" + reservationId), authorization);
    }

    public static MockHttpServletRequestBuilder cancel(String authorization, String reservationId) {
        return withAuthorization(patch(COLLECTION_PATH + "/" + reservationId + "/cancel"), authorization);
    }

    public static MockHttpServletRequestBuilder revoke(String authorization, String reservationId, String reason) {
        MockHttpServletRequestBuilder builder = withAuthorization(
                patch(ADMIN_REVOKE_PATH_TEMPLATE.formatted(reservationId)), authorization);
        if (reason != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(revokeBody(reason));
        }
        return builder;
    }

    public static MockHttpServletRequestBuilder revokeRaw(String authorization, String reservationId, String body) {
        return withAuthorization(patch(ADMIN_REVOKE_PATH_TEMPLATE.formatted(reservationId)), authorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    /** Ancienne route PUT générique supprimée par PR #15 (doit rester refusée par Spring Security). */
    public static MockHttpServletRequestBuilder legacyPut(String authorization, String reservationId, String body) {
        return withAuthorization(put(COLLECTION_PATH + "/" + reservationId), authorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    /** Ancienne route DELETE supprimée par PR #15 pour préserver l'historique. */
    public static MockHttpServletRequestBuilder legacyDelete(String authorization, String reservationId) {
        return withAuthorization(delete(COLLECTION_PATH + "/" + reservationId), authorization);
    }

    private static MockHttpServletRequestBuilder withAuthorization(MockHttpServletRequestBuilder builder,
                                                                   String authorization) {
        return authorization == null ? builder : builder.header(HttpHeaders.AUTHORIZATION, authorization);
    }
}
