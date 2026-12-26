package com.example.demo;

import com.example.demo.entity.Reservation;
import com.example.demo.entity.ReservationStatus;
import com.example.demo.entity.Role;
import com.example.demo.entity.Room;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 21 (SC-41, SC-123, SC-125) : modification partielle, désactivation et réactivation
 * d'une salle via {@code PATCH /api/admin/rooms/{id}}.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-room-admin-patch-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RoomAdminPatchTests {

    private static final String PASSWORD = "PatchRoomPass123!";
    private static final String UNKNOWN_ID = "00000000-0000-0000-0000-000000000000";

    @Autowired MockMvc mvc;
    @Autowired UserRepository userRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired RoomRepository roomRepository;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired ReservationRepository reservationRepository;
    @Autowired PasswordEncoder passwordEncoder;

    private SecurityTestSupport security;
    private String adminAuth;
    private String staffAuth;
    private String studentAuth;

    private String eqProjecteur;
    private String eqHdmi;
    private String eqZoom;
    private String roomId;
    private Instant baseSlot;

    @BeforeEach
    void setUp() throws Exception {
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        authSessionRepository.deleteAll();
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();
        userRepository.deleteAll();

        adminAuth = security.seedAndAuthenticate("admin.patch@univ.test", PASSWORD, Role.ADMIN);
        staffAuth = security.seedAndAuthenticate("staff.patch@univ.test", PASSWORD, Role.STAFF);
        studentAuth = security.seedAndAuthenticate("student.patch@univ.test", PASSWORD, Role.STUDENT);

        eqProjecteur = security.createEquipmentAsAdmin(adminAuth, "Projecteur");
        eqHdmi = security.createEquipmentAsAdmin(adminAuth, "HDMI");
        eqZoom = security.createEquipmentAsAdmin(adminAuth, "Zoom");
        roomId = createAdminRoom("A101", "Labo Info", "Sciences", 30, eqProjecteur, eqHdmi);
        baseSlot = Instant.now().plus(20, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    }

    @Test
    void patchSingleFieldPreservesAllAbsentProperties() throws Exception {
        // Seule la capacité est envoyée : code, name, building, active et equipmentIds doivent être préservés
        patchAdmin(roomId, """
                {"capacity": 50}
                """)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(roomId))
                .andExpect(jsonPath("$.code").value("A101"))
                .andExpect(jsonPath("$.name").value("Labo Info"))
                .andExpect(jsonPath("$.building").value("Sciences"))
                .andExpect(jsonPath("$.capacity").value(50))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.equipmentIds", hasSize(2)))
                .andExpect(jsonPath("$.equipments[*].name", contains("HDMI", "Projecteur")));

        // Seul le nom est modifié (avec espaces normalisés)
        patchAdmin(roomId, """
                {"name": "  Laboratoire IA  "}
                """)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("A101"))
                .andExpect(jsonPath("$.name").value("Laboratoire IA"))
                .andExpect(jsonPath("$.building").value("Sciences"))
                .andExpect(jsonPath("$.capacity").value(50))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.equipmentIds", hasSize(2)));
    }

    @Test
    void patchMultipleFieldsAndClearEquipmentsWithEmptyList() throws Exception {
        // Modification simultanée de plusieurs champs + remplacement des équipements
        patchAdmin(roomId, """
                {
                  "code": "B202",
                  "name": "Salle Conférence",
                  "building": "Lettres",
                  "capacity": 80,
                  "equipmentIds": ["%s", "%s"]
                }
                """.formatted(eqZoom, eqHdmi))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("B202"))
                .andExpect(jsonPath("$.name").value("Salle Conférence"))
                .andExpect(jsonPath("$.building").value("Lettres"))
                .andExpect(jsonPath("$.capacity").value(80))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.equipmentIds", hasSize(2)))
                .andExpect(jsonPath("$.equipments[*].name", contains("HDMI", "Zoom")));

        // Suppression de toutes les associations d'équipements via une liste vide []
        patchAdmin(roomId, """
                {"equipmentIds": []}
                """)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("B202"))
                .andExpect(jsonPath("$.name").value("Salle Conférence"))
                .andExpect(jsonPath("$.capacity").value(80))
                .andExpect(jsonPath("$.equipmentIds", hasSize(0)))
                .andExpect(jsonPath("$.equipments", hasSize(0)));

        // Relecture de la fiche pour confirmer la persistance
        mvc.perform(get("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.equipmentIds", hasSize(0)))
                .andExpect(jsonPath("$.equipments", hasSize(0)));
    }

    @Test
    void duplicateCodeInBuildingReturns409WhileKeepingOwnIdentityOrMovingBuildingSucceeds() throws Exception {
        createAdminRoom("A102", "Autre salle", "Sciences", 20);
        createAdminRoom("A101", "Salle Lettres", "Lettres", 25);

        // Renommer A101 -> A102 dans le même bâtiment Sciences -> 409 sans modification partielle
        patchAdmin(roomId, """
                {"code": "A102", "capacity": 99}
                """)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));

        // Déplacer A101 vers le bâtiment Lettres où A101 existe déjà -> 409 sans modification partielle
        patchAdmin(roomId, """
                {"building": "Lettres", "name": "Ne doit pas persister"}
                """)
                .andExpect(status().isConflict());

        Room untouched = roomRepository.findWithEquipmentById(UUID.fromString(roomId)).orElseThrow();
        assertThat(untouched.getCode()).isEqualTo("A101");
        assertThat(untouched.getBuilding()).isEqualTo("Sciences");
        assertThat(untouched.getName()).isEqualTo("Labo Info");
        assertThat(untouched.getCapacity()).isEqualTo(30);

        // Renvoyer le propre couple (building, code) courant -> 200 (pas d'auto-conflit)
        patchAdmin(roomId, """
                {"code": "A101", "building": "Sciences", "capacity": 35}
                """)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.capacity").value(35));

        // Même code A101 dans un nouveau bâtiment Droit -> 200
        patchAdmin(roomId, """
                {"building": "Droit"}
                """)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("A101"))
                .andExpect(jsonPath("$.building").value("Droit"));
    }

    @Test
    void unknownRoomAndUnknownEquipmentReturn404WithoutPartialMutation() throws Exception {
        patchAdmin(UNKNOWN_ID, """
                {"capacity": 40}
                """)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));

        // Combinaison d'un changement de nom/capacité et d'un équipement inexistant -> 404 atomique
        patchAdmin(roomId, """
                {"name": "Modifié illégalement", "capacity": 77, "equipmentIds": ["%s", "%s"]}
                """.formatted(eqZoom, UNKNOWN_ID))
                .andExpect(status().isNotFound());

        Room untouched = roomRepository.findWithEquipmentById(UUID.fromString(roomId)).orElseThrow();
        assertThat(untouched.getName()).isEqualTo("Labo Info");
        assertThat(untouched.getCapacity()).isEqualTo(30);
        assertThat(untouched.getEquipment()).hasSize(2);
    }

    @Test
    void explicitNullsEmptyBodyInvalidFieldsAndUnknownPropertiesReturn400WithoutMutation() throws Exception {
        // Explicit null sur chaque champ (distinction absent vs null explicite)
        patchAdmin(roomId, "{\"code\": null}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.code").isString());
        patchAdmin(roomId, "{\"name\": null}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.name").isString());
        patchAdmin(roomId, "{\"building\": null}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.building").isString());
        patchAdmin(roomId, "{\"capacity\": null}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.capacity").isString());
        patchAdmin(roomId, "{\"active\": null}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.active").isString());
        patchAdmin(roomId, "{\"equipmentIds\": null}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.equipmentIds").isString());

        // Corps vide {}, capacité <= 0, champs blancs, longueurs dépassées, null dans equipmentIds
        patchAdmin(roomId, "{}")
                .andExpect(status().isBadRequest());
        patchAdmin(roomId, "{\"capacity\": 0}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.capacity").isString());
        patchAdmin(roomId, "{\"capacity\": -5}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.capacity").isString());
        patchAdmin(roomId, "{\"code\": \"   \"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.code").isString());
        patchAdmin(roomId, "{\"name\": \"\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.name").isString());
        patchAdmin(roomId, "{\"building\": \"   \"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.building").isString());
        patchAdmin(roomId, "{\"code\": \"" + "C".repeat(31) + "\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.code").isString());
        patchAdmin(roomId, "{\"name\": \"" + "N".repeat(121) + "\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.name").isString());
        patchAdmin(roomId, "{\"building\": \"" + "B".repeat(121) + "\"}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.building").isString());
        patchAdmin(roomId, "{\"equipmentIds\": [null]}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.details.equipmentIds").isString());

        // Propriétés inconnues (dont is_active, id, extra) rejetées en 400
        patchAdmin(roomId, "{\"is_active\": false}").andExpect(status().isBadRequest());
        patchAdmin(roomId, "{\"id\": \"" + roomId + "\", \"capacity\": 40}").andExpect(status().isBadRequest());
        patchAdmin(roomId, "{\"capacity\": 40, \"unexpected\": true}").andExpect(status().isBadRequest());

        // Identifiant URL mal formé
        mvc.perform(patch("/api/admin/rooms/not-a-uuid")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"capacity\": 40}"))
                .andExpect(status().isBadRequest());

        // Vérifie qu'aucune des requêtes invalides n'a modifié la salle
        Room untouched = roomRepository.findWithEquipmentById(UUID.fromString(roomId)).orElseThrow();
        assertThat(untouched.getCode()).isEqualTo("A101");
        assertThat(untouched.getName()).isEqualTo("Labo Info");
        assertThat(untouched.getBuilding()).isEqualTo("Sciences");
        assertThat(untouched.getCapacity()).isEqualTo(30);
        assertThat(untouched.isActive()).isTrue();
        assertThat(untouched.getEquipment()).hasSize(2);
    }

    @Test
    void deactivationWithoutReservationHidesFromCatalogueSetsUnavailableAndBlocksBooking() throws Exception {
        patchAdmin(roomId, "{\"active\": false}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false))
                .andExpect(jsonPath("$.code").value("A101"))
                .andExpect(jsonPath("$.capacity").value(30));

        // Disparaît du catalogue actif et des recherches filtrées
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/rooms")
                        .param("name", "Labo")
                        .param("building", "Sciences")
                        .param("minCapacity", "10")
                        .param("equipmentId", eqHdmi)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // Fiche détaillée conserve active=false
        mvc.perform(get("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));

        // Disponibilité -> UNAVAILABLE
        mvc.perform(get("/api/rooms/{id}/availability", roomId)
                        .param("startAt", baseSlot.toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("UNAVAILABLE"));

        // Toute nouvelle réservation refusée -> 400
        mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, baseSlot)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void deactivationWithConfirmedAndHistoricalReservationsPreservesEverythingAndReactivationRestoresBlocking()
            throws Exception {
        // Crée 1 réservation CONFIRMED + 1 CANCELLED + 1 REVOKED dans l'historique
        Instant confirmedSlot = baseSlot;
        Instant cancelledSlot = baseSlot.plus(168, ChronoUnit.HOURS);
        Instant revokedSlot = baseSlot.plus(336, ChronoUnit.HOURS);
        Instant freeSlot = baseSlot.plus(504, ChronoUnit.HOURS);

        String confirmedId = createReservation(studentAuth, roomId, confirmedSlot);
        String cancelledId = createReservation(studentAuth, roomId, cancelledSlot);
        mvc.perform(patch("/api/reservations/{id}/cancel", cancelledId)
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk());

        String revokedId = createReservation(staffAuth, roomId, revokedSlot);
        mvc.perform(patch("/api/admin/reservations/{id}/revoke", revokedId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Maintenance antérieure\"}"))
                .andExpect(status().isOk());

        // Désactivation de la salle (SC-41 / SC-125)
        patchAdmin(roomId, "{\"active\": false}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));

        // 1. La salle n'est pas supprimée, disparaît du catalogue/recherche, disponibilité = UNAVAILABLE
        assertThat(roomRepository.existsById(UUID.fromString(roomId))).isTrue();
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/rooms").param("building", "Sciences").header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/rooms/{id}", roomId).header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));
        mvc.perform(get("/api/rooms/{id}/availability", roomId)
                        .param("startAt", freeSlot.toString())
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("UNAVAILABLE"));

        // 2. Toute nouvelle réservation est refusée (même sur créneau libre)
        mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, staffAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, freeSlot)))
                .andExpect(status().isBadRequest());

        // 3. Les réservations existantes (CONFIRMED, CANCELLED, REVOKED) sont intégralement conservées
        assertThat(reservationRepository.count()).isEqualTo(3);
        Reservation confirmed = reservationRepository.findById(UUID.fromString(confirmedId)).orElseThrow();
        assertThat(confirmed.getStatus()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(confirmed.getCancelledAt()).isNull();
        assertThat(confirmed.getRevokedAt()).isNull();
        assertThat(confirmed.getRevokedBy()).isNull();
        assertThat(reservationRepository.findById(UUID.fromString(cancelledId)).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.CANCELLED);
        assertThat(reservationRepository.findById(UUID.fromString(revokedId)).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.REVOKED);

        // Le titulaire peut encore consulter sa réservation confirmée
        mvc.perform(get("/api/reservations/{id}", confirmedId).header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"));

        // 4. Réactivation de la salle
        patchAdmin(roomId, "{\"active\": true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(true));

        // Réapparaît immédiatement dans le catalogue et les recherches filtrées
        mvc.perform(get("/api/rooms")
                        .param("name", "Labo")
                        .header(HttpHeaders.AUTHORIZATION, studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(roomId));

        // Disponibilité recalculée normalement : OCCUPIED sur la période confirmée, AVAILABLE sur période libre
        mvc.perform(get("/api/rooms/{id}/availability", roomId)
                        .param("startAt", confirmedSlot.toString())
                        .header(HttpHeaders.AUTHORIZATION, staffAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("OCCUPIED"));

        mvc.perform(get("/api/rooms/{id}/availability", roomId)
                        .param("startAt", freeSlot.toString())
                        .header(HttpHeaders.AUTHORIZATION, staffAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        // La réservation confirmée existante continue de bloquer sa période (409), le créneau libre passe (201)
        mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, staffAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, confirmedSlot)))
                .andExpect(status().isConflict());

        mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, staffAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(roomId, freeSlot)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("CONFIRMED"));
    }

    @Test
    void anonymousPatchIsRejectedWith401WithoutMutation() throws Exception {
        mvc.perform(patch("/api/admin/rooms/{id}", roomId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\": false}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.path").value("/api/admin/rooms/" + roomId));

        assertThat(roomRepository.findById(UUID.fromString(roomId)).orElseThrow().isActive()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"STUDENT", "STAFF"})
    void nonAdminPatchIsRejectedWith403WithoutMutation(Role role) throws Exception {
        String callerAuth = role == Role.STUDENT ? studentAuth : staffAuth;

        mvc.perform(patch("/api/admin/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, callerAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"capacity\": 99, \"active\": false}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.path").value("/api/admin/rooms/" + roomId));

        Room untouched = roomRepository.findById(UUID.fromString(roomId)).orElseThrow();
        assertThat(untouched.getCapacity()).isEqualTo(30);
        assertThat(untouched.isActive()).isTrue();
    }

    @Test
    void legacyPutRouteRemainsCompatible() throws Exception {
        mvc.perform(put("/api/rooms/{id}", roomId)
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"A101","name":"Labo PUT","building":"Sciences","capacity":42,"active":true,"equipmentIds":[]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Labo PUT"))
                .andExpect(jsonPath("$.capacity").value(42))
                .andExpect(jsonPath("$.equipmentIds", hasSize(0)));
    }

    private org.springframework.test.web.servlet.ResultActions patchAdmin(String id, String json) throws Exception {
        return mvc.perform(patch("/api/admin/rooms/{id}", id)
                .header(HttpHeaders.AUTHORIZATION, adminAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json));
    }

    private String createAdminRoom(String code, String name, String building, int capacity, String... eqIds)
            throws Exception {
        String idsJson = java.util.Arrays.stream(eqIds)
                .map(id -> "\"" + id + "\"")
                .collect(java.util.stream.Collectors.joining(","));
        String body = mvc.perform(post("/api/admin/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"%s","name":"%s","building":"%s","capacity":%d,"equipmentIds":[%s]}
                                """.formatted(code, name, building, capacity, idsJson)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private String createReservation(String auth, String targetRoomId, Instant startAt) throws Exception {
        String body = mvc.perform(post("/api/reservations")
                        .header(HttpHeaders.AUTHORIZATION, auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roomId\":\"%s\",\"startAt\":\"%s\"}".formatted(targetRoomId, startAt)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }
}
