package com.example.demo.postgres;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import com.jayway.jsonpath.JsonPath;

import java.util.UUID;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Catalogue des salles lu sur PostgreSQL : salles actives uniquement, ordre déterministe. */
class RoomCataloguePostgresIT extends AbstractPostgresIT {

    private static final String PASSWORD = "mot-de-passe-de-test-2";

    @Test
    void catalogueReturnsOnlyActiveRoomsOrderedByBuildingThenCode() throws Exception {
        UUID projector = fixtures.equipment("Projecteur");
        UUID sciencesA = fixtures.room("Sciences", "A101", 30, true);
        fixtures.room("Lettres", "B202", 20, true);
        fixtures.room("Sciences", "C303", 10, false);
        fixtures.room("Sciences", "A100", 12, true);
        fixtures.equip(sciencesA, projector);

        catalogue()
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[0].building").value("Lettres"))
                .andExpect(jsonPath("$[0].code").value("B202"))
                .andExpect(jsonPath("$[1].code").value("A100"))
                .andExpect(jsonPath("$[2].code").value("A101"))
                .andExpect(jsonPath("$[2].capacity").value(30))
                .andExpect(jsonPath("$[2].equipment[0].name").value("Projecteur"))
                .andExpect(jsonPath("$[0].equipment", hasSize(0)))
                .andExpect(jsonPath("$[?(@.code == 'C303')]").isEmpty());
    }

    @Test
    void equipmentOrderIsDeterministicEvenWhenNamesDifferOnlyByCase() throws Exception {
        UUID room = fixtures.room("Sciences", "D404", 15, true);
        for (String name : new String[] {"Zoom", "hdmi", "HDMI", "Micro", "Audio"}) {
            fixtures.equip(room, fixtures.equipment(name));
        }

        for (int attempt = 0; attempt < 3; attempt++) {
            catalogue()
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].equipment", hasSize(5)))
                    .andExpect(jsonPath("$[0].equipment[0].name").value("Audio"))
                    .andExpect(jsonPath("$[0].equipment[1].name").value("HDMI"))
                    .andExpect(jsonPath("$[0].equipment[2].name").value("hdmi"))
                    .andExpect(jsonPath("$[0].equipment[3].name").value("Micro"))
                    .andExpect(jsonPath("$[0].equipment[4].name").value("Zoom"));
        }
    }

    @Test
    void catalogueRequiresAuthentication() throws Exception {
        fixtures.room("Sciences", "E505", 8, true);

        mvc.perform(get("/api/rooms")).andExpect(status().isUnauthorized());
    }

    private ResultActions catalogue() throws Exception {
        String email = "lecteur-" + UUID.randomUUID() + "@univ.test";
        fixtures.loginUser(email, "STUDENT", PASSWORD);
        String body = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, PASSWORD)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String token = JsonPath.read(body, "$.token");
        return mvc.perform(get("/api/rooms").header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }
}
