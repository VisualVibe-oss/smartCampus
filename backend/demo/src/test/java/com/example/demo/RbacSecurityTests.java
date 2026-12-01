package com.example.demo;

import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.UserRepository;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-rbac-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RbacSecurityTests {

    @Autowired MockMvc mvc;
    @Autowired UserRepository userRepository;
    @Autowired AuthSessionRepository authSessionRepository;

    @BeforeEach
    void resetDatabase() {
        authSessionRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    void studentAndStaffHaveSameAccessToOrdinaryPages() throws Exception {
        createUser("etudiant@univ.test", "secret123", "STUDENT", true);
        createUser("staff@univ.test", "secret123", "STAFF", true);

        String studentToken = loginAndGetToken("etudiant@univ.test", "secret123");
        String staffToken = loginAndGetToken("staff@univ.test", "secret123");

        mvc.perform(get("/api/equipment").header(HttpHeaders.AUTHORIZATION, "Bearer " + studentToken))
                .andExpect(status().isOk());
        mvc.perform(get("/api/equipment").header(HttpHeaders.AUTHORIZATION, "Bearer " + staffToken))
                .andExpect(status().isOk());
    }

    @Test
    void adminCanAccessAdminEndpoints() throws Exception {
        createUser("admin@univ.test", "secret123", "ADMIN", true);
        String adminToken = loginAndGetToken("admin@univ.test", "secret123");

        mvc.perform(get("/api/admin/users").header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());
    }

    @Test
    void studentDirectAdminRequestReturnsForbidden() throws Exception {
        createUser("etudiant@univ.test", "secret123", "STUDENT", true);
        String studentToken = loginAndGetToken("etudiant@univ.test", "secret123");

        mvc.perform(get("/api/admin/users").header(HttpHeaders.AUTHORIZATION, "Bearer " + studentToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.path").value("/api/admin/users"))
                .andExpect(jsonPath("$.message").isString());
    }

    @Test
    void staffDirectAdminRequestReturnsForbidden() throws Exception {
        createUser("staff@univ.test", "secret123", "STAFF", true);
        String staffToken = loginAndGetToken("staff@univ.test", "secret123");

        mvc.perform(get("/api/admin/users").header(HttpHeaders.AUTHORIZATION, "Bearer " + staffToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
    }

    @Test
    void unauthenticatedAdminRequestReturnsUnauthorized() throws Exception {
        mvc.perform(get("/api/admin/users"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.path").value("/api/admin/users"));
    }

    private void createUser(String email, String password, String role, boolean enabled) throws Exception {
        mvc.perform(post("/api/users")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s","fullName":"Test User",
                                 "role":"%s","active":%s}
                                """.formatted(email, password, role, enabled)))
                .andExpect(status().isCreated());
    }

    private String loginAndGetToken(String email, String password) throws Exception {
        MvcResult result = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s"}
                                """.formatted(email, password)))
                .andExpect(status().isOk())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.token");
    }
}
