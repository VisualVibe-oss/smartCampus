package com.example.demo;

import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-catalogue-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RoomCatalogueTests {

    @Autowired MockMvc mvc;
    @Autowired RoomRepository roomRepository;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired ReservationRepository reservationRepository;
    @Autowired UserRepository userRepository;
    @Autowired AuthSessionRepository authSessionRepository;

    private String cachedAuthorization;

    @BeforeEach
    void resetDatabase() {
        cachedAuthorization = null;
        authSessionRepository.deleteAll();
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    void catalogueListsOnlyActiveRoomsWithCodeNameBuildingCapacityAndEquipment() throws Exception {
        String equipmentId = createEquipment("Projecteur");
        createRoom("A101", "Amphi A", "Sciences", 30, true, equipmentId);
        createRoom("B202", "Salle B", "Lettres", 20, true, null);
        createRoom("C303", "Salle fermée", "Sciences", 10, false, null);

        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, readerAuthorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].building").value("Lettres"))
                .andExpect(jsonPath("$[0].code").value("B202"))
                .andExpect(jsonPath("$[1].building").value("Sciences"))
                .andExpect(jsonPath("$[1].code").value("A101"))
                .andExpect(jsonPath("$[?(@.code == 'A101')].name").value("Amphi A"))
                .andExpect(jsonPath("$[?(@.code == 'A101')].building").value("Sciences"))
                .andExpect(jsonPath("$[?(@.code == 'A101')].capacity").value(30))
                .andExpect(jsonPath("$[?(@.code == 'A101')].equipment[0].name").value("Projecteur"))
                .andExpect(jsonPath("$[?(@.code == 'A101')].equipment[0].id").value(equipmentId))
                .andExpect(jsonPath("$[?(@.code == 'B202')].equipment").isArray())
                .andExpect(jsonPath("$[?(@.code == 'B202')].equipment[0]").doesNotExist())
                .andExpect(jsonPath("$[?(@.code == 'C303')]").isEmpty());
    }

    @Test
    void emptyCatalogueReturnsExplicitEmptyArray() throws Exception {
        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, readerAuthorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void catalogueOrdersEquipmentDeterministicallyWhenNamesDifferOnlyByCase() throws Exception {
        String zoom = createEquipment("Zoom");
        String lowerHdmi = createEquipment("hdmi");
        String upperHdmi = createEquipment("HDMI");
        String micro = createEquipment("Micro");
        String audio = createEquipment("Audio");
        mvc.perform(post("/api/rooms")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"D404","name":"Salle D","building":"Sciences","capacity":15,
                                 "active":true,"equipmentIds":["%s","%s","%s","%s","%s"]}
                                """.formatted(zoom, lowerHdmi, upperHdmi, micro, audio)))
                .andExpect(status().isCreated());

        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, readerAuthorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].equipment", hasSize(5)))
                .andExpect(jsonPath("$[0].equipment[0].name").value("Audio"))
                .andExpect(jsonPath("$[0].equipment[1].name").value("HDMI"))
                .andExpect(jsonPath("$[0].equipment[1].id").value(upperHdmi))
                .andExpect(jsonPath("$[0].equipment[2].name").value("hdmi"))
                .andExpect(jsonPath("$[0].equipment[2].id").value(lowerHdmi))
                .andExpect(jsonPath("$[0].equipment[3].name").value("Micro"))
                .andExpect(jsonPath("$[0].equipment[4].name").value("Zoom"));
    }

    @Test
    void activeRoomWithoutEquipmentReturnsExactlyAnEmptyEquipmentArray() throws Exception {
        createRoom("E505", "Salle sans materiel", "Sciences", 8, true, null);

        mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, readerAuthorization()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].code").value("E505"))
                .andExpect(jsonPath("$[0].equipment").isArray())
                .andExpect(jsonPath("$[0].equipment", hasSize(0)))
                .andExpect(jsonPath("$[0].equipment").isEmpty());
    }

    /** Cree (une fois par test) un compte STUDENT via l'API puis s'authentifie via le vrai login. */
    private String readerAuthorization() throws Exception {
        if (cachedAuthorization == null) {
            mvc.perform(post("/api/users")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"lecteur@univ.test","password":"secret123",
                                     "fullName":"Lecteur catalogue","role":"STUDENT","active":true}
                                    """))
                    .andExpect(status().isCreated());
            String body = mvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"lecteur@univ.test\",\"password\":\"secret123\"}"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            cachedAuthorization = "Bearer " + com.jayway.jsonpath.JsonPath.<String>read(body, "$.token");
        }
        return cachedAuthorization;
    }

    private String createEquipment(String name) throws Exception {
        String body = mvc.perform(post("/api/equipment")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return com.jayway.jsonpath.JsonPath.read(body, "$.id");
    }

    private void createRoom(String code, String name, String building, int capacity,
            boolean active, String equipmentId) throws Exception {
        String equipmentJson = equipmentId == null ? "" : ",\"" + equipmentId + "\"";
        mvc.perform(post("/api/rooms")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"%s","name":"%s","building":"%s","capacity":%d,
                                 "active":%s,"equipmentIds":[%s]}
                                """.formatted(code, name, building, capacity, active,
                                equipmentId == null ? "" : equipmentJson.substring(1))))
                .andExpect(status().isCreated());
    }
}
