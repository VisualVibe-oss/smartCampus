package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MvcResult;

import static com.example.demo.postgres.DatabaseFixtures.RESERVATION_DURATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 20 (SC-25, SC-87, SC-88, SC-90) : fiche salle enrichie et disponibilité 168 h
 * de bout en bout sur PostgreSQL 17 réel (dates strictement relatives à Instant.now()).
 */
class RoomAvailabilityPostgresIT extends AbstractPostgresIT {

    private static final String PASSWORD = "AvailPgPassword123!";
    private static final UUID UNKNOWN_ID = UUID.fromString("00000000-0000-0000-0000-000000000000");

    private AuthenticatedAccount alice;
    private AuthenticatedAccount bob;
    private AuthenticatedAccount admin;

    private UUID activeRoom;
    private UUID inactiveRoom;
    private Instant baseSlot;

    @BeforeEach
    void createAvailabilityFixtures() throws Exception {
        alice = authenticateNewUser("alice.avail@univ.test", "Alice Confidentielle", "STUDENT", PASSWORD);
        bob = authenticateNewUser("bob.avail@univ.test", "Bob Lecteur", "STAFF", PASSWORD);
        admin = authenticateNewUser("admin.avail@univ.test", "Admin Campus", "ADMIN", PASSWORD);

        UUID zoom = fixtures.equipment("Zoom");
        UUID hdmiLower = fixtures.equipment("hdmi");
        UUID hdmiUpper = fixtures.equipment("HDMI");

        activeRoom = fixtures.room("Sciences", "A101", "Amphi Principal", 45, true);
        fixtures.equip(activeRoom, zoom);
        fixtures.equip(activeRoom, hdmiLower);
        fixtures.equip(activeRoom, hdmiUpper);

        inactiveRoom = fixtures.room("Lettres", "C303", "Salle Travaux", 20, false);
        fixtures.equip(inactiveRoom, zoom);

        // Date future strictement relative pour ne jamais devenir périmée
        baseSlot = Instant.now().plus(30, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    }

    @Test
    void roomDetailReturnsSortedEquipmentsAndPreservesEquipmentIdsOnPostgresql() throws Exception {
        mvc.perform(get("/api/rooms/{id}", activeRoom).header(HttpHeaders.AUTHORIZATION, bob.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(activeRoom.toString()))
                .andExpect(jsonPath("$.code").value("A101"))
                .andExpect(jsonPath("$.name").value("Amphi Principal"))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.equipmentIds", hasSize(3)))
                .andExpect(jsonPath("$.equipments", hasSize(3)))
                .andExpect(jsonPath("$.equipments[*].name", contains("HDMI", "hdmi", "Zoom")));
    }

    @Test
    void availabilityBoundariesStayConsistentWithPostgresqlReservationConstraints() throws Exception {
        // 1. Libre avant création
        mvc.perform(get("/api/rooms/{id}/availability", activeRoom)
                        .param("startAt", baseSlot.toString())
                        .header(HttpHeaders.AUTHORIZATION, bob.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"))
                .andExpect(jsonPath("$.endAt").value(baseSlot.plus(RESERVATION_DURATION).toString()));

        // 2. Création réelle d'une réservation CONFIRMED par Alice -> vérifie OCCUPIED sans fuite PII
        String reservationId = JsonPath.read(
                mvc.perform(ReservationApiContract.create(alice.authorization(), activeRoom, baseSlot))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString(),
                "$.id");

        Instant resEnd = baseSlot.plus(RESERVATION_DURATION);

        // Chevauchement exact + fuseau +02:00
        MvcResult occupiedRes = mvc.perform(get("/api/rooms/{id}/availability", activeRoom)
                        .param("startAt", baseSlot.atOffset(ZoneOffset.ofHours(2)).toString())
                        .header(HttpHeaders.AUTHORIZATION, bob.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.startAt").value(baseSlot.toString()))
                .andExpect(jsonPath("$.endAt").value(resEnd.toString()))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("OCCUPIED"))
                .andReturn();
        String occupiedBody = occupiedRes.getResponse().getContentAsString();
        assertThat(occupiedBody).doesNotContain(alice.id().toString());
        assertThat(occupiedBody).doesNotContain(alice.email());
        assertThat(occupiedBody).doesNotContain(alice.fullName());
        assertThat(occupiedBody).doesNotContain(reservationId);

        // Chevauchement d'une minute avant et après -> OCCUPIED
        mvc.perform(get("/api/rooms/{id}/availability", activeRoom)
                        .param("startAt", baseSlot.minus(RESERVATION_DURATION).plus(1, ChronoUnit.MINUTES).toString())
                        .header(HttpHeaders.AUTHORIZATION, bob.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OCCUPIED"));

        mvc.perform(get("/api/rooms/{id}/availability", activeRoom)
                        .param("startAt", resEnd.minus(1, ChronoUnit.MINUTES).toString())
                        .header(HttpHeaders.AUTHORIZATION, bob.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OCCUPIED"));

        // Adjacents exacts avant et après -> AVAILABLE et réservables réellement sur PostgreSQL
        mvc.perform(get("/api/rooms/{id}/availability", activeRoom)
                        .param("startAt", baseSlot.minus(RESERVATION_DURATION).toString())
                        .header(HttpHeaders.AUTHORIZATION, bob.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        mvc.perform(get("/api/rooms/{id}/availability", activeRoom)
                        .param("startAt", resEnd.toString())
                        .header(HttpHeaders.AUTHORIZATION, bob.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        // 3. Révocation par ADMIN -> redevient immédiatement AVAILABLE
        mvc.perform(ReservationApiContract.revoke(admin.authorization(), reservationId, "Libération test"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/rooms/{id}/availability", activeRoom)
                        .param("startAt", baseSlot.toString())
                        .header(HttpHeaders.AUTHORIZATION, bob.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));
    }

    @Test
    void inactiveUnknownInvalidPastAndAnonymousCasesFollowContractOnPostgresql() throws Exception {
        // Salle inactive -> 200 UNAVAILABLE
        mvc.perform(get("/api/rooms/{id}/availability", inactiveRoom)
                        .param("startAt", baseSlot.toString())
                        .header(HttpHeaders.AUTHORIZATION, bob.authorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("UNAVAILABLE"));

        // Salle inexistante -> 404
        mvc.perform(get("/api/rooms/{id}/availability", UNKNOWN_ID)
                        .param("startAt", baseSlot.toString())
                        .header(HttpHeaders.AUTHORIZATION, bob.authorization()))
                .andExpect(status().isNotFound());

        // Date dans le passé -> 400
        mvc.perform(get("/api/rooms/{id}/availability", activeRoom)
                        .param("startAt", Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toString())
                        .header(HttpHeaders.AUTHORIZATION, bob.authorization()))
                .andExpect(status().isBadRequest());

        // Date invalide -> 400
        mvc.perform(get("/api/rooms/{id}/availability", activeRoom)
                        .param("startAt", "invalide")
                        .header(HttpHeaders.AUTHORIZATION, bob.authorization()))
                .andExpect(status().isBadRequest());

        // Utilisateur anonyme -> 401
        mvc.perform(get("/api/rooms/{id}/availability", activeRoom)
                        .param("startAt", baseSlot.toString()))
                .andExpect(status().isUnauthorized());
    }
}
