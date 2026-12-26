package com.example.demo;

import com.example.demo.entity.Role;
import com.example.demo.entity.User;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import com.jayway.jsonpath.JsonPath;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 20 (SC-25, SC-87, SC-88, SC-90) : fiche détaillée d'une salle avec ses équipements
 * et consultation en lecture seule de sa disponibilité sur 168 h avec horloge contrôlée.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-room-availability-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@Import(RoomAvailabilityTests.TestClockConfig.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RoomAvailabilityTests {

    private static final String PASSWORD = "AvailabilityPass123!";
    private static final String UNKNOWN_ID = "00000000-0000-0000-0000-000000000000";
    private static final Duration DURATION_168H = Duration.ofHours(168);

    // Horloge contrôlée : indépendante de la date système pour rester valide durablement
    private static final Instant BASE_NOW = Instant.parse("2030-03-01T08:00:00Z");

    @TestConfiguration
    static class TestClockConfig {
        @Bean
        @Primary
        MutableClock availabilityTestClock() {
            return new MutableClock(BASE_NOW);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired MutableClock mutableClock;
    @Autowired RoomRepository roomRepository;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired ReservationRepository reservationRepository;
    @Autowired UserRepository userRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired PasswordEncoder passwordEncoder;

    private SecurityTestSupport security;
    private User holderUser;
    private String adminAuth;
    private String staffAuth;
    private String studentAuth;
    private String holderAuth;

    private String activeRoomId;
    private String secondActiveRoomId;
    private String inactiveRoomId;
    private String projectorId;
    private String lowerHdmiId;
    private String upperHdmiId;

    @BeforeEach
    void setUp() throws Exception {
        mutableClock.setInstant(BASE_NOW);
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        authSessionRepository.deleteAll();
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();
        userRepository.deleteAll();

        adminAuth = security.seedAndAuthenticate("admin-avail@univ.test", PASSWORD, Role.ADMIN);
        staffAuth = security.seedAndAuthenticate("staff-avail@univ.test", PASSWORD, Role.STAFF);
        studentAuth = security.seedAndAuthenticate("student-avail@univ.test", PASSWORD, Role.STUDENT);
        holderUser = security.seedUser("titulaire.secret@univ.test", PASSWORD, "Nadia Secrete", Role.STUDENT, true);
        holderAuth = security.bearerHeader(holderUser.getEmail(), PASSWORD);

        projectorId = security.createEquipmentAsAdmin(adminAuth, "Projecteur");
        lowerHdmiId = security.createEquipmentAsAdmin(adminAuth, "hdmi");
        upperHdmiId = security.createEquipmentAsAdmin(adminAuth, "HDMI");

        activeRoomId = security.createRoomAsAdmin(
                adminAuth, "A101", "Amphi Sciences", "Sciences", 40, true, projectorId, lowerHdmiId, upperHdmiId);
        secondActiveRoomId = security.createRoomAsAdmin(
                adminAuth, "B202", "Salle Vide", "Lettres", 20, true);
        inactiveRoomId = security.createRoomAsAdmin(
                adminAuth, "C303", "Salle Maintenance", "Sciences", 15, false, projectorId);
    }

    @Test
    void roomDetailExposesFullMetadataEquipmentIdsAndSortedEquipments() throws Exception {
        mvc.perform(get("/api/rooms/{id}", activeRoomId).header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(activeRoomId))
                .andExpect(jsonPath("$.code").value("A101"))
                .andExpect(jsonPath("$.name").value("Amphi Sciences"))
                .andExpect(jsonPath("$.building").value("Sciences"))
                .andExpect(jsonPath("$.capacity").value(40))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.equipmentIds", hasSize(3)))
                .andExpect(jsonPath("$.equipments", hasSize(3)))
                .andExpect(jsonPath("$.equipments[*].name", contains("HDMI", "hdmi", "Projecteur")))
                .andExpect(jsonPath("$.equipments[0].id").value(upperHdmiId))
                .andExpect(jsonPath("$.equipments[1].id").value(lowerHdmiId))
                .andExpect(jsonPath("$.equipments[2].id").value(projectorId))
                .andExpect(jsonPath("$.equipment").doesNotExist());

        // Salle sans équipement -> tableaux vides explicites
        mvc.perform(get("/api/rooms/{id}", secondActiveRoomId).header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.equipmentIds", hasSize(0)))
                .andExpect(jsonPath("$.equipments").isArray())
                .andExpect(jsonPath("$.equipments", hasSize(0)));

        // Salle inactive reste consultable avec active=false et ses équipements
        mvc.perform(get("/api/rooms/{id}", inactiveRoomId).header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false))
                .andExpect(jsonPath("$.equipments", hasSize(1)))
                .andExpect(jsonPath("$.equipments[0].name").value("Projecteur"));
    }

    @Test
    void freeRoomReturnsAvailableWithExact168HourWindowAndCreatesNoReservation() throws Exception {
        Instant startAt = BASE_NOW.plus(10, ChronoUnit.DAYS);
        Instant expectedEnd = startAt.plus(DURATION_168H);
        long countBefore = reservationRepository.count();

        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", startAt.toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roomId").value(activeRoomId))
                .andExpect(jsonPath("$.startAt").value(startAt.toString()))
                .andExpect(jsonPath("$.endAt").value(expectedEnd.toString()))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        // Vérification stricte de lecture seule
        assertThat(reservationRepository.count()).isEqualTo(countBefore);

        // Exactement égal à "now" (non dans le passé) est accepté
        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", BASE_NOW.toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"))
                .andExpect(jsonPath("$.endAt").value(BASE_NOW.plus(DURATION_168H).toString()));
    }

    @Test
    void halfOpenIntervalBoundariesHandleExactAdjacencyAndOneMinuteOverlaps() throws Exception {
        // Réservation CONFIRMED : [T, T + 168h) avec T = BASE_NOW + 14 jours
        Instant resStart = BASE_NOW.plus(14, ChronoUnit.DAYS);
        Instant resEnd = resStart.plus(DURATION_168H);
        String reservationId = createConfirmedReservation(activeRoomId, resStart, holderAuth);

        // 1. Chevauchement total exact [T, T+168h) -> OCCUPIED sans fuite de données personnelles
        MvcResult occupiedResult = mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", resStart.toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roomId").value(activeRoomId))
                .andExpect(jsonPath("$.startAt").value(resStart.toString()))
                .andExpect(jsonPath("$.endAt").value(resEnd.toString()))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("OCCUPIED"))
                .andExpect(jsonPath("$.userId").doesNotExist())
                .andExpect(jsonPath("$.reservationId").doesNotExist())
                .andReturn();
        assertNoPersonalDataLeak(occupiedResult.getResponse().getContentAsString(), reservationId);

        // 2. Chevauchement partiel au milieu [T + 84h, T + 252h) -> OCCUPIED
        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", resStart.plus(84, ChronoUnit.HOURS).toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("OCCUPIED"));

        // 3. Chevauchement d'une minute sur le début : [T - 168h + 1min, T + 1min) -> OCCUPIED
        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", resStart.minus(DURATION_168H).plus(1, ChronoUnit.MINUTES).toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("OCCUPIED"));

        // 4. Chevauchement d'une minute sur la fin : [T + 168h - 1min, T + 336h - 1min) -> OCCUPIED
        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", resEnd.minus(1, ChronoUnit.MINUTES).toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("OCCUPIED"));

        // 5. Intervalle exactement adjacent AVANT : [T - 168h, T) -> AVAILABLE
        Instant adjacentBefore = resStart.minus(DURATION_168H);
        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", adjacentBefore.toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.startAt").value(adjacentBefore.toString()))
                .andExpect(jsonPath("$.endAt").value(resStart.toString()))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        // 6. Intervalle exactement adjacent APRÈS : [T + 168h, T + 336h) -> AVAILABLE
        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", resEnd.toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.startAt").value(resEnd.toString()))
                .andExpect(jsonPath("$.endAt").value(resEnd.plus(DURATION_168H).toString()))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        // 7. Une autre salle reste libre sur le même créneau
        mvc.perform(get("/api/rooms/{id}/availability", secondActiveRoomId)
                        .param("startAt", resStart.toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));
    }

    @Test
    void cancelledAndRevokedReservationsDoNotBlockAvailability() throws Exception {
        Instant slot1 = BASE_NOW.plus(10, ChronoUnit.DAYS);
        String cancelledId = createConfirmedReservation(activeRoomId, slot1, holderAuth);

        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", slot1.toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OCCUPIED"));

        mvc.perform(patch("/api/reservations/{id}/cancel", cancelledId)
                        .header(HttpHeaders.AUTHORIZATION, holderAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", slot1.toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        // Réservation révoquée par ADMIN -> libère immédiatement la disponibilité
        Instant slot2 = BASE_NOW.plus(20, ChronoUnit.DAYS);
        String revokedId = createConfirmedReservation(activeRoomId, slot2, holderAuth);

        mvc.perform(patch("/api/admin/reservations/{id}/revoke", revokedId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Réorganisation\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVOKED"));

        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", slot2.toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));
    }

    @Test
    void inactiveRoomReturnsUnavailableAndUnknownRoomReturns404() throws Exception {
        Instant startAt = BASE_NOW.plus(5, ChronoUnit.DAYS);

        mvc.perform(get("/api/rooms/{id}/availability", inactiveRoomId)
                        .param("startAt", startAt.toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roomId").value(inactiveRoomId))
                .andExpect(jsonPath("$.startAt").value(startAt.toString()))
                .andExpect(jsonPath("$.endAt").value(startAt.plus(DURATION_168H).toString()))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("UNAVAILABLE"));

        mvc.perform(get("/api/rooms/{id}/availability", UNKNOWN_ID)
                        .param("startAt", startAt.toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));
    }

    @Test
    void timezoneOffsetsAreNormalizedToUtcAndCheckedConsistently() throws Exception {
        Instant resStartUtc = BASE_NOW.plus(14, ChronoUnit.DAYS);
        Instant resEndUtc = resStartUtc.plus(DURATION_168H);
        createConfirmedReservation(activeRoomId, resStartUtc, holderAuth);

        // Même instant que resStartUtc exprimé en +02:00 et -05:00 -> OCCUPIED, startAt/endAt en UTC
        String plusTwo = resStartUtc.atOffset(ZoneOffset.ofHours(2)).toString();
        String minusFive = resStartUtc.atOffset(ZoneOffset.ofHours(-5)).toString();

        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", plusTwo)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.startAt").value(resStartUtc.toString()))
                .andExpect(jsonPath("$.endAt").value(resEndUtc.toString()))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("OCCUPIED"));

        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", minusFive)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.startAt").value(resStartUtc.toString()))
                .andExpect(jsonPath("$.endAt").value(resEndUtc.toString()))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("OCCUPIED"));

        // Adjacent exact après resEndUtc exprimé en +03:00 -> AVAILABLE
        String adjacentPlusThree = resEndUtc.atOffset(ZoneOffset.ofHours(3)).toString();
        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", adjacentPlusThree)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.startAt").value(resEndUtc.toString()))
                .andExpect(jsonPath("$.endAt").value(resEndUtc.plus(DURATION_168H).toString()))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "not-a-date", "2030-03-10", "2030-03-10T08:00:00", "2030-99-99T00:00:00Z"})
    void invalidOrPastStartAtAndMalformedRoomIdReturn400(String invalidDate) throws Exception {
        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", invalidDate)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void missingStartAtPastDateAndInvalidUuidReturn400() throws Exception {
        // Paramètre startAt manquant
        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        // 1 seconde dans le passé par rapport à l'horloge contrôlée
        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", BASE_NOW.minusSeconds(1).toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        // UUID de salle mal formé
        mvc.perform(get("/api/rooms/not-a-uuid/availability")
                        .param("startAt", BASE_NOW.plus(1, ChronoUnit.DAYS).toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    void authorizedRolesCanQueryAvailabilityWhileAnonymousAndDisallowedMethodsAreRejected(Role role) throws Exception {
        String auth = switch (role) {
            case ADMIN -> adminAuth;
            case STAFF -> staffAuth;
            case STUDENT -> studentAuth;
        };
        Instant startAt = BASE_NOW.plus(3, ChronoUnit.DAYS);

        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", startAt.toString())
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        mvc.perform(head("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", startAt.toString())
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk());

        // Mutations interdites (politique denyAll)
        mvc.perform(post("/api/rooms/{id}/availability", activeRoomId)
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/rooms/{id}/availability", activeRoomId)
                        .header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isForbidden());
    }

    @Test
    void anonymousUserIsRejectedWith401BeforeValidationOrLookup() throws Exception {
        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", BASE_NOW.plus(3, ChronoUnit.DAYS).toString()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));

        mvc.perform(get("/api/rooms/{id}/availability", UNKNOWN_ID)
                        .param("startAt", "invalid-date"))
                .andExpect(status().isUnauthorized());

        mvc.perform(head("/api/rooms/{id}/availability", activeRoomId)
                        .param("startAt", BASE_NOW.plus(3, ChronoUnit.DAYS).toString()))
                .andExpect(status().isUnauthorized());
    }

    private String createConfirmedReservation(String roomId, Instant startAt, String authorization) throws Exception {
        MvcResult result = mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, authorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, startAt)))
                .andExpect(status().isCreated())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    private void assertNoPersonalDataLeak(String jsonBody, String reservationId) {
        assertThat(jsonBody).doesNotContain(holderUser.getId().toString());
        assertThat(jsonBody).doesNotContain(holderUser.getEmail());
        assertThat(jsonBody).doesNotContain(holderUser.getFullName());
        assertThat(jsonBody).doesNotContain(reservationId);
    }
}
