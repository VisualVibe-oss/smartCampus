package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import static com.example.demo.postgres.DatabaseFixtures.RESERVATION_DURATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SC-38 (variante JWT RS256) — Parcours utilisateur complet sur PostgreSQL 17 avec authentification
 * JWT RS256, rotation du Refresh Token en cookie HttpOnly, recherche filtrée, réservation 168 h,
 * conflit 409 sans fuite PII, annulation et reprise du créneau par un deuxième compte.
 */
class FullUserJourneyJwtPostgresIT extends AbstractJwtPostgresIT {

    private static final String PASSWORD = "JwtJourneyPassword123!";

    @Test
    void completeReservationJourneyWorksEndToEndWithJwtRs256AndRefreshRotation() throws Exception {
        UUID studentId = fixtures.loginUser("lina.student@univ.test", "Lina Moreau", "STUDENT", PASSWORD);
        UUID staffId = fixtures.loginUser("paul.staff@univ.test", "Paul Girard", "STAFF", PASSWORD);

        UUID projectorEq = fixtures.equipment("Projecteur");
        UUID roomId = fixtures.room("Sciences", "SCI-101", "Salle de cours Lavoisier", 40, true);
        fixtures.equip(roomId, projectorEq);

        // Authentification réelle JWT RS256 (CSRF + cookie Refresh Token HttpOnly).
        JwtSessionTokens studentSession = jwtLogin("lina.student@univ.test", PASSWORD);
        JwtSessionTokens staffSession = jwtLogin("paul.staff@univ.test", PASSWORD);
        String studentAuth = "Bearer " + studentSession.accessToken();
        String staffAuth = "Bearer " + staffSession.accessToken();

        // Recherche filtrée + fiche détaillée + disponibilité.
        mvc.perform(get("/api/rooms")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth)
                        .param("building", "Sciences")
                        .param("minCapacity", "35")
                        .param("equipmentId", projectorEq.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(roomId.toString()));

        mvc.perform(get("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true));

        Instant startAt = Instant.now().plus(20, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Instant expectedEndAt = startAt.plus(RESERVATION_DURATION);

        mvc.perform(get("/api/rooms/{id}/availability", roomId)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth)
                        .param("startAt", startAt.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        // Création par STUDENT.
        String firstBody = mvc.perform(ReservationApiContract.create(studentAuth, roomId, startAt))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(studentId.toString()))
                .andExpect(jsonPath("$.endAt").value(expectedEndAt.toString()))
                .andReturn().getResponse().getContentAsString();
        String firstId = JsonPath.read(firstBody, "$.id");

        // Isolation + conflit 409 sans fuite PII pour STAFF.
        mvc.perform(ReservationApiContract.listMine(staffAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        String conflictBody = mvc.perform(ReservationApiContract.create(staffAuth, roomId, startAt))
                .andExpect(status().isConflict())
                .andReturn().getResponse().getContentAsString();
        assertThat(conflictBody)
                .doesNotContainIgnoringCase("lina.student@univ.test")
                .doesNotContainIgnoringCase("Lina Moreau")
                .doesNotContain(studentId.toString());

        // Annulation par STUDENT.
        mvc.perform(ReservationApiContract.cancel(studentAuth, firstId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        // Rotation réelle du Refresh Token de STAFF en cours de parcours, puis reprise du créneau.
        JwtSessionTokens refreshedStaff = jwtRefresh(staffSession.refreshToken());
        String refreshedStaffAuth = "Bearer " + refreshedStaff.accessToken();

        mvc.perform(ReservationApiContract.create(refreshedStaffAuth, roomId, startAt))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(staffId.toString()))
                .andExpect(jsonPath("$.status").value("CONFIRMED"));

        // Vérification PostgreSQL : historique conservé + sessions JWT persistées.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations WHERE room_id = ?", Integer.class, roomId))
                .isEqualTo(2);
        assertThat(fixtures.countConfirmed(roomId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM auth_sessions WHERE session_type = 'JWT' AND revoked_at IS NULL",
                Integer.class)).isEqualTo(2);
    }
}
