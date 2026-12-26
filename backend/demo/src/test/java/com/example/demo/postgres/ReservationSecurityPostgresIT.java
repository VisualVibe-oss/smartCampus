package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Validation complète de la sécurité RBAC, de l'isolation de propriété et du cycle de vie des
 * réservations sur PostgreSQL 17 réel avec sessions opaques persistées dans {@code auth_sessions}.
 */
class ReservationSecurityPostgresIT extends AbstractPostgresIT {

    private static final String PASSWORD = "SecretPassword123!";

    private AuthenticatedAccount alice;
    private AuthenticatedAccount bob;
    private AuthenticatedAccount staff;
    private AuthenticatedAccount admin;
    private UUID room;
    private UUID secondRoom;
    private Instant start;

    @BeforeEach
    void setUp() throws Exception {
        alice = authenticateNewUser("alice.sec@univ.test", "Alice Sec", "STUDENT", PASSWORD);
        bob = authenticateNewUser("bob.sec@univ.test", "Bob Sec", "STUDENT", PASSWORD);
        staff = authenticateNewUser("staff.sec@univ.test", "Staff Sec", "STAFF", PASSWORD);
        admin = authenticateNewUser("admin.sec@univ.test", "Admin Sec", "ADMIN", PASSWORD);
        room = fixtures.room("Sciences", "S101", 30, true);
        secondRoom = fixtures.room("Lettres", "L202", 20, true);
        start = Instant.now().plus(20, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    }

    @Test
    void anonymousRequestsToAllReservationEndpointsAreRejectedWith401() throws Exception {
        String id = createReservation(alice.authorization(), room, start);

        mvc.perform(ReservationApiContract.create(null, secondRoom, start)).andExpect(status().isUnauthorized());
        mvc.perform(ReservationApiContract.listAll(null)).andExpect(status().isUnauthorized());
        mvc.perform(ReservationApiContract.listMine(null)).andExpect(status().isUnauthorized());
        mvc.perform(ReservationApiContract.getById(null, id)).andExpect(status().isUnauthorized());
        mvc.perform(ReservationApiContract.cancel(null, id)).andExpect(status().isUnauthorized());
        mvc.perform(ReservationApiContract.revoke(null, id, "Test")).andExpect(status().isUnauthorized());
        mvc.perform(ReservationApiContract.legacyPut(null, id, "{}")).andExpect(status().isUnauthorized());
        mvc.perform(ReservationApiContract.legacyDelete(null, id)).andExpect(status().isUnauthorized());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?", String.class,
                UUID.fromString(id))).isEqualTo("CONFIRMED");
    }

    @Test
    void accessingAnotherUsersReservationIsRejectedWith403() throws Exception {
        String aliceReservationId = createReservation(alice.authorization(), room, start);

        mvc.perform(ReservationApiContract.getById(bob.authorization(), aliceReservationId))
                .andExpect(status().isForbidden());
        mvc.perform(ReservationApiContract.getById(staff.authorization(), aliceReservationId))
                .andExpect(status().isForbidden());
        mvc.perform(ReservationApiContract.listAll(bob.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(ReservationApiContract.listAll(staff.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void sendingUserIdInCreateRequestIsRejectedWith400WithoutCreatingAnyRow() throws Exception {
        String forgedPayload = """
                {"roomId":"%s","userId":"%s","startAt":"%s"}
                """.formatted(room, bob.id(), start);

        mvc.perform(ReservationApiContract.createRaw(alice.authorization(), forgedPayload))
                .andExpect(status().isBadRequest());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations", Integer.class)).isZero();
    }

    @Test
    void sendingRevokedByInRevokeRequestIsRejectedWith400WithoutChangingStatus() throws Exception {
        String id = createReservation(alice.authorization(), room, start);
        String forgedRevoke = """
                {"reason":"Urgence","revokedBy":"%s"}
                """.formatted(bob.id());

        mvc.perform(ReservationApiContract.revokeRaw(admin.authorization(), id, forgedRevoke))
                .andExpect(status().isBadRequest());

        assertThat(jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?", String.class,
                UUID.fromString(id))).isEqualTo("CONFIRMED");
    }

    @Test
    void nonAdminUsersCannotRevokeReservations() throws Exception {
        String id = createReservation(alice.authorization(), room, start);

        mvc.perform(ReservationApiContract.revoke(alice.authorization(), id, "Tentative étudiant"))
                .andExpect(status().isForbidden());
        mvc.perform(ReservationApiContract.revoke(bob.authorization(), id, "Tentative autre étudiant"))
                .andExpect(status().isForbidden());
        mvc.perform(ReservationApiContract.revoke(staff.authorization(), id, "Tentative staff"))
                .andExpect(status().isForbidden());

        assertThat(jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?", String.class,
                UUID.fromString(id))).isEqualTo("CONFIRMED");
    }

    @Test
    void onlyTheHolderCanCancelTheirOwnReservation() throws Exception {
        String id = createReservation(alice.authorization(), room, start);

        mvc.perform(ReservationApiContract.cancel(bob.authorization(), id))
                .andExpect(status().isForbidden());
        mvc.perform(ReservationApiContract.cancel(staff.authorization(), id))
                .andExpect(status().isForbidden());
        mvc.perform(ReservationApiContract.cancel(admin.authorization(), id))
                .andExpect(status().isForbidden());

        assertThat(jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?", String.class,
                UUID.fromString(id))).isEqualTo("CONFIRMED");

        mvc.perform(ReservationApiContract.cancel(alice.authorization(), id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    @Test
    void adminCanListAllViewAnyAndRevokeReservations() throws Exception {
        String aliceId = createReservation(alice.authorization(), room, start);
        String bobId = createReservation(bob.authorization(), secondRoom, start);

        mvc.perform(ReservationApiContract.listAll(admin.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)));
        mvc.perform(ReservationApiContract.getById(admin.authorization(), aliceId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(alice.id().toString()));
        mvc.perform(ReservationApiContract.getById(admin.authorization(), bobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(bob.id().toString()));

        mvc.perform(ReservationApiContract.revoke(admin.authorization(), aliceId, "Salle réquisitionnée"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"))
                .andExpect(jsonPath("$.revokedBy").value(admin.id().toString()))
                .andExpect(jsonPath("$.revocationReason").value("Salle réquisitionnée"));
    }

    @Test
    void getMyReservationsIsStrictlyIsolatedForAllRolesIncludingAdmin() throws Exception {
        String aliceId = createReservation(alice.authorization(), room, start);
        String bobId = createReservation(bob.authorization(), secondRoom, start);
        String adminId = createReservation(admin.authorization(), room, start.plus(DatabaseFixtures.RESERVATION_DURATION));

        mvc.perform(ReservationApiContract.listMine(alice.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(aliceId));

        mvc.perform(ReservationApiContract.listMine(bob.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(bobId));

        mvc.perform(ReservationApiContract.listMine(admin.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(adminId));

        mvc.perform(ReservationApiContract.listMine(staff.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void historyIsPreservedAfterCancelAndRevokeAndLegacyPutDeleteAreForbidden() throws Exception {
        String cancelledId = createReservation(alice.authorization(), room, start);
        String revokedId = createReservation(alice.authorization(), secondRoom, start);

        mvc.perform(ReservationApiContract.cancel(alice.authorization(), cancelledId))
                .andExpect(status().isOk());
        mvc.perform(ReservationApiContract.revoke(admin.authorization(), revokedId, "Travaux"))
                .andExpect(status().isOk());

        // Les anciennes routes génériques PUT et DELETE restent interdites même pour ADMIN.
        mvc.perform(ReservationApiContract.legacyPut(admin.authorization(), cancelledId, "{}"))
                .andExpect(status().isForbidden());
        mvc.perform(ReservationApiContract.legacyDelete(admin.authorization(), cancelledId))
                .andExpect(status().isForbidden());

        // Les deux lignes restent conservées en base et visibles dans l'historique du titulaire.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations WHERE user_id = ?", Integer.class,
                alice.id())).isEqualTo(2);
        mvc.perform(ReservationApiContract.listMine(alice.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[?(@.id == '" + cancelledId + "')].status").value("CANCELLED"))
                .andExpect(jsonPath("$[?(@.id == '" + revokedId + "')].status").value("REVOKED"))
                .andExpect(jsonPath("$[?(@.id == '" + revokedId + "')].revocationReason").value("Travaux"));
    }

    @Test
    void expiredAndLoggedOutSessionsAreRejectedWith401OnPostgreSql() throws Exception {
        // 1. Session expirée en base (respecte ck_auth_sessions_expiry_after_creation)
        jdbc.update("""
                UPDATE auth_sessions
                SET created_at = NOW() - INTERVAL '10 hours',
                    expires_at = NOW() - INTERVAL '1 minute'
                WHERE user_id = ?
                """, alice.id());

        mvc.perform(ReservationApiContract.listMine(alice.authorization()))
                .andExpect(status().isUnauthorized());
        mvc.perform(ReservationApiContract.create(alice.authorization(), room, start))
                .andExpect(status().isUnauthorized());

        // 2. Session révoquée par déconnexion réelle
        mvc.perform(post("/api/auth/logout").header(HttpHeaders.AUTHORIZATION, bob.authorization()))
                .andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_sessions WHERE user_id = ?", Integer.class,
                bob.id())).isZero();
        mvc.perform(ReservationApiContract.listMine(bob.authorization()))
                .andExpect(status().isUnauthorized());
        mvc.perform(ReservationApiContract.create(bob.authorization(), room, start))
                .andExpect(status().isUnauthorized());
    }

    private String createReservation(String authorization, UUID roomId, Instant startAt) throws Exception {
        String body = mvc.perform(ReservationApiContract.create(authorization, roomId, startAt))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }
}
