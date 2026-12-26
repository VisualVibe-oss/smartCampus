package com.example.demo;

import com.example.demo.entity.Role;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.LoginAttemptRepository;
import com.example.demo.repository.RefreshTokenFamilyRepository;
import com.example.demo.repository.RefreshTokenRepository;
import com.example.demo.repository.UserRepository;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import java.security.KeyPair;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SC-48 : compatibilité des sondes Actuator (health, liveness, readiness) avec le mode JWT RS256 + CSRF.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-actuator-jwt-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "smartcampus.security.cors.allowed-origins=https://app.smartcampus.test"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ActuatorHealthProbesJwtTests {

    private static final String ALLOWED_ORIGIN = "https://app.smartcampus.test";
    private static final String PASSWORD = "JwtProbePassword123!";
    private static final String CSRF_COOKIE = "XSRF-TOKEN";
    private static final String CSRF_HEADER = "X-XSRF-TOKEN";

    private static String privateKeyPem;
    private static String publicKeyPem;

    @BeforeAll
    static void generateEphemeralKeys() throws Exception {
        KeyPair pair = JwtAccessTokenTests.generateRsaKeyPair(2048);
        privateKeyPem = JwtAccessTokenTests.toPem("PRIVATE KEY", pair.getPrivate().getEncoded());
        publicKeyPem = JwtAccessTokenTests.toPem("PUBLIC KEY", pair.getPublic().getEncoded());
    }

    @DynamicPropertySource
    static void registerJwtProperties(DynamicPropertyRegistry registry) {
        registry.add("smartcampus.security.jwt.enabled", () -> "true");
        registry.add("smartcampus.security.jwt.issuer", () -> "smartcampus-api");
        registry.add("smartcampus.security.jwt.audience", () -> "smartcampus-clients");
        registry.add("smartcampus.security.jwt.key-id", () -> "actuator-jwt-key");
        registry.add("smartcampus.security.jwt.private-key-pem", () -> privateKeyPem);
        registry.add("smartcampus.security.jwt.public-key-pem", () -> publicKeyPem);
    }

    @Autowired MockMvc mvc;
    @Autowired UserRepository userRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired RefreshTokenFamilyRepository familyRepository;
    @Autowired RefreshTokenRepository refreshTokenRepository;
    @Autowired LoginAttemptRepository loginAttemptRepository;
    @Autowired PasswordEncoder passwordEncoder;

    private SecurityTestSupport security;

    @BeforeEach
    void resetDatabase() {
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        refreshTokenRepository.deleteAll();
        familyRepository.deleteAll();
        authSessionRepository.deleteAll();
        loginAttemptRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    void healthProbesRemainPublicWithoutJwtOrCsrfAndHideSensitiveDetails() throws Exception {
        MvcResult root = mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components").doesNotExist())
                .andExpect(jsonPath("$.details").doesNotExist())
                .andReturn();
        assertThat(root.getResponse().getContentAsString().toLowerCase())
                .doesNotContain("components", "details", "jdbc", "h2", "postgres", "password", "secret");
        mvc.perform(head("/actuator/health")).andExpect(status().isOk());

        for (String path : List.of("/actuator/health/liveness", "/actuator/health/readiness")) {
            MvcResult result = mvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"))
                    .andExpect(jsonPath("$.components").doesNotExist())
                    .andExpect(jsonPath("$.details").doesNotExist())
                    .andReturn();
            assertThat(result.getResponse().getContentAsString()).isEqualTo("{\"status\":\"UP\"}");

            mvc.perform(head(path)).andExpect(status().isOk());
        }
    }

    @Test
    void disallowedActuatorRoutesRemainDeniedInJwtModeEvenForAdmin() throws Exception {
        security.seedUser("admin-jwt-probe@univ.test", PASSWORD, "Admin JWT", Role.ADMIN, true);

        MvcResult csrfRes = mvc.perform(get("/api/auth/csrf").header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN))
                .andExpect(status().isOk())
                .andReturn();
        String csrfToken = JsonPath.read(csrfRes.getResponse().getContentAsString(), "$.token");
        Cookie csrfCookie = csrfRes.getResponse().getCookie(CSRF_COOKIE);

        MvcResult loginRes = mvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(csrfCookie)
                        .header(CSRF_HEADER, csrfToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"admin-jwt-probe@univ.test\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String adminJwt = "Bearer " + JsonPath.<String>read(loginRes.getResponse().getContentAsString(), "$.token");

        for (String path : List.of("/actuator", "/actuator/env", "/actuator/beans", "/actuator/metrics",
                "/actuator/health/db")) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, adminJwt))
                    .andExpect(status().isForbidden());
        }

        mvc.perform(post("/actuator/health/liveness").header(HttpHeaders.AUTHORIZATION, adminJwt))
                .andExpect(status().isForbidden());
        mvc.perform(post("/actuator/health/readiness").header(HttpHeaders.AUTHORIZATION, adminJwt))
                .andExpect(status().isForbidden());
    }
}
