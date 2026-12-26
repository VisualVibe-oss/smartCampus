package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import static com.example.demo.postgres.DatabaseFixtures.RESERVATION_DURATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SC-38 — Tests d'intégration du parcours utilisateur complet de bout en bout sur PostgreSQL 17
 * avec sessions opaques réelles, comptes distincts (STUDENT et STAFF), chaîne Spring Security
 * complète et zéro mock Mockito.
 */
class FullUserJourneyPostgresIT extends AbstractPostgresIT {

    private static final String PASSWORD = "JourneyPassword123!";

    @Test
    void completeReservationJourneyWithTwoDistinctUsersOnPostgreSql() throws Exception {
        // Préparation des comptes et du catalogue réel en base PostgreSQL 17.
        UUID studentId = fixtures.loginUser("claire.etudiant@univ.test", "Claire Dupont", "STUDENT", PASSWORD);
        UUID staffId = fixtures.loginUser("marc.enseignant@univ.test", "Marc Lefevre", "STAFF", PASSWORD);

        UUID computersEq = fixtures.equipment("Ordinateurs");
        UUID projectorEq = fixtures.equipment("Projecteur");
        UUID hdmiEq = fixtures.equipment("HDMI");
        UUID acEq = fixtures.equipment("Climatisation");

        UUID targetRoom = fixtures.room("Informatique", "INFO-102", "Laboratoire Génie Logiciel", 30, true);
        fixtures.equip(targetRoom, computersEq);
        fixtures.equip(targetRoom, projectorEq);
        fixtures.equip(targetRoom, hdmiEq);
        fixtures.equip(targetRoom, acEq);

        // Salles distractrices pour prouver le filtrage multi-critères.
        UUID tooSmallLab = fixtures.room("Informatique", "INFO-101", "Laboratoire Réseaux", 20, true);
        fixtures.equip(tooSmallLab, computersEq);
        UUID inactiveLab = fixtures.room("Informatique", "INFO-201", "Laboratoire Maintenance", 40, false);
        fixtures.equip(inactiveLab, computersEq);
        UUID otherBuilding = fixtures.room("Sciences", "SCI-101", "Laboratoire Physique", 40, true);
        fixtures.equip(otherBuilding, projectorEq);

        // 1. Connexion réelle du premier utilisateur (STUDENT).
        String studentLoginBody = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"claire.etudiant@univ.test\",\"password\":\"%s\"}".formatted(PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.id").value(studentId.toString()))
                .andExpect(jsonPath("$.user.role").value("STUDENT"))
                .andExpect(jsonPath("$.token").isString())
                .andReturn().getResponse().getContentAsString();
        String studentAuth = "Bearer " + JsonPath.<String>read(studentLoginBody, "$.token");

        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("claire.etudiant@univ.test"));

        // 2. Connexion réelle du deuxième utilisateur (STAFF).
        String staffLoginBody = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"marc.enseignant@univ.test\",\"password\":\"%s\"}".formatted(PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.id").value(staffId.toString()))
                .andExpect(jsonPath("$.user.role").value("STAFF"))
                .andExpect(jsonPath("$.token").isString())
                .andReturn().getResponse().getContentAsString();
        String staffAuth = "Bearer " + JsonPath.<String>read(staffLoginBody, "$.token");

        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, staffAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("marc.enseignant@univ.test"));

        // 3. Recherche filtrée d'une salle (name + building + minCapacity + equipmentId).
        String searchBody = mvc.perform(get("/api/rooms")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth)
                        .param("name", "Laboratoire")
                        .param("building", "Informatique")
                        .param("minCapacity", "25")
                        .param("equipmentId", computersEq.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(targetRoom.toString()))
                .andExpect(jsonPath("$[0].code").value("INFO-102"))
                .andExpect(jsonPath("$[0].equipment.length()").value(4))
                .andExpect(jsonPath("$[0].equipment[0].name").value("Climatisation"))
                .andExpect(jsonPath("$[0].equipment[1].name").value("HDMI"))
                .andExpect(jsonPath("$[0].equipment[2].name").value("Ordinateurs"))
                .andExpect(jsonPath("$[0].equipment[3].name").value("Projecteur"))
                .andReturn().getResponse().getContentAsString();
        UUID selectedRoomId = UUID.fromString(JsonPath.read(searchBody, "$[0].id"));

        // 4. Consultation de la fiche détaillée de la salle sélectionnée.
        mvc.perform(get("/api/rooms/{id}", selectedRoomId)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(selectedRoomId.toString()))
                .andExpect(jsonPath("$.code").value("INFO-102"))
                .andExpect(jsonPath("$.name").value("Laboratoire Génie Logiciel"))
                .andExpect(jsonPath("$.building").value("Informatique"))
                .andExpect(jsonPath("$.capacity").value(30))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.equipmentIds.length()").value(4))
                .andExpect(jsonPath("$.equipments.length()").value(4));

        // 5. Vérification de disponibilité sur un créneau relatif futur de 168 h.
        Instant startAt = Instant.now().plus(15, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Instant expectedEndAt = startAt.plus(RESERVATION_DURATION);

        mvc.perform(get("/api/rooms/{id}/availability", selectedRoomId)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth)
                        .param("startAt", startAt.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roomId").value(selectedRoomId.toString()))
                .andExpect(jsonPath("$.startAt").value(startAt.toString()))
                .andExpect(jsonPath("$.endAt").value(expectedEndAt.toString()))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        // 6 & 7. Création de la réservation par STUDENT et vérification de la durée exacte de 168 h.
        String firstBookingBody = mvc.perform(ReservationApiContract.create(studentAuth, selectedRoomId, startAt))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(studentId.toString()))
                .andExpect(jsonPath("$.roomId").value(selectedRoomId.toString()))
                .andExpect(jsonPath("$.startAt").value(startAt.toString()))
                .andExpect(jsonPath("$.endAt").value(expectedEndAt.toString()))
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.displayStatus").value("CONFIRMED"))
                .andReturn().getResponse().getContentAsString();
        String firstReservationId = JsonPath.read(firstBookingBody, "$.id");
        assertThat(Duration.between(
                Instant.parse(JsonPath.read(firstBookingBody, "$.startAt")),
                Instant.parse(JsonPath.read(firstBookingBody, "$.endAt"))))
                .isEqualTo(Duration.ofHours(168));

        // 8. Consultation de Mes réservations par le titulaire (STUDENT).
        mvc.perform(ReservationApiContract.listMine(studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(firstReservationId))
                .andExpect(jsonPath("$[0].status").value("CONFIRMED"))
                .andExpect(jsonPath("$[0].displayStatus").value("CONFIRMED"));

        // 9. Isolation stricte entre les comptes STUDENT et STAFF.
        mvc.perform(ReservationApiContract.listMine(staffAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(ReservationApiContract.listAll(staffAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(ReservationApiContract.getById(staffAuth, firstReservationId))
                .andExpect(status().isForbidden());
        mvc.perform(ReservationApiContract.cancel(staffAuth, firstReservationId))
                .andExpect(status().isForbidden());

        // 10, 11 & 12. Disponibilité OCCUPIED + tentative du deuxième compte (STAFF) -> 409 sans fuite PII.
        String occupiedBody = mvc.perform(get("/api/rooms/{id}/availability", selectedRoomId)
                        .header(HttpHeaders.AUTHORIZATION, staffAuth)
                        .param("startAt", startAt.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("OCCUPIED"))
                .andReturn().getResponse().getContentAsString();
        assertNoStudentPiiLeak(occupiedBody, studentId);

        String conflictBody = mvc.perform(ReservationApiContract.create(staffAuth, selectedRoomId, startAt))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andReturn().getResponse().getContentAsString();
        assertNoStudentPiiLeak(conflictBody, studentId);

        // 13 & 14. Annulation par le titulaire (STUDENT) et vérification du statut CANCELLED.
        mvc.perform(ReservationApiContract.cancel(studentAuth, firstReservationId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(firstReservationId))
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.displayStatus").value("CANCELLED"))
                .andExpect(jsonPath("$.cancelledAt").isNotEmpty())
                .andExpect(jsonPath("$.revokedAt").isEmpty())
                .andExpect(jsonPath("$.revokedBy").isEmpty());

        // 15. Vérification de la libération immédiate du créneau.
        mvc.perform(get("/api/rooms/{id}/availability", selectedRoomId)
                        .header(HttpHeaders.AUTHORIZATION, staffAuth)
                        .param("startAt", startAt.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        // 16. Nouvelle réservation réussie par le deuxième compte (STAFF).
        String secondBookingBody = mvc.perform(ReservationApiContract.create(staffAuth, selectedRoomId, startAt))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(staffId.toString()))
                .andExpect(jsonPath("$.roomId").value(selectedRoomId.toString()))
                .andExpect(jsonPath("$.endAt").value(expectedEndAt.toString()))
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.displayStatus").value("CONFIRMED"))
                .andReturn().getResponse().getContentAsString();
        String secondReservationId = JsonPath.read(secondBookingBody, "$.id");
        assertThat(secondReservationId).isNotEqualTo(firstReservationId);

        // 17. Conservation de l'historique et isolation continue entre les deux comptes.
        mvc.perform(ReservationApiContract.listMine(studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(firstReservationId))
                .andExpect(jsonPath("$[0].status").value("CANCELLED"))
                .andExpect(jsonPath("$[0].cancelledAt").isNotEmpty());

        mvc.perform(ReservationApiContract.listMine(staffAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(secondReservationId))
                .andExpect(jsonPath("$[0].status").value("CONFIRMED"));

        // 18. Vérification finale de l'état réel en base PostgreSQL 17.
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, user_id, status, cancelled_at, revoked_by, revoked_at,
                       EXTRACT(EPOCH FROM (end_at - start_at))::bigint AS duration_seconds
                FROM reservations
                WHERE room_id = ?
                ORDER BY created_at ASC, id ASC
                """, selectedRoomId);
        assertThat(rows).hasSize(2);

        Map<String, Object> cancelledRow = rows.stream()
                .filter(r -> r.get("id").equals(UUID.fromString(firstReservationId)))
                .findFirst().orElseThrow();
        assertThat(cancelledRow.get("user_id")).isEqualTo(studentId);
        assertThat(cancelledRow.get("status")).isEqualTo("CANCELLED");
        assertThat(cancelledRow.get("cancelled_at")).isNotNull();
        assertThat(cancelledRow.get("revoked_by")).isNull();
        assertThat(cancelledRow.get("revoked_at")).isNull();
        assertThat(cancelledRow.get("duration_seconds")).isEqualTo(604_800L);

        Map<String, Object> confirmedRow = rows.stream()
                .filter(r -> r.get("id").equals(UUID.fromString(secondReservationId)))
                .findFirst().orElseThrow();
        assertThat(confirmedRow.get("user_id")).isEqualTo(staffId);
        assertThat(confirmedRow.get("status")).isEqualTo("CONFIRMED");
        assertThat(confirmedRow.get("cancelled_at")).isNull();
        assertThat(confirmedRow.get("revoked_by")).isNull();
        assertThat(confirmedRow.get("revoked_at")).isNull();
        assertThat(confirmedRow.get("duration_seconds")).isEqualTo(604_800L);

        assertThat(fixtures.countConfirmed(selectedRoomId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM auth_sessions WHERE session_type = 'OPAQUE' AND revoked_at IS NULL",
                Integer.class)).isEqualTo(2);
    }

    private static void assertNoStudentPiiLeak(String responseBody, UUID studentId) {
        assertThat(responseBody)
                .doesNotContainIgnoringCase("claire.etudiant@univ.test")
                .doesNotContainIgnoringCase("Claire Dupont")
                .doesNotContain(studentId.toString());
    }
}
