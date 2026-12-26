package com.example.demo;

import com.example.demo.entity.Role;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.UserRepository;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SC-48 : vérifications de santé Actuator (health, liveness, readiness) en mode sessions opaques,
 * absence de fuite de détails sensibles, maintien du refus par défaut sur /actuator/**
 * et cohérence de la configuration avec les sondes Kubernetes.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-actuator-probes-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ActuatorHealthProbesTests {

    private static final List<String> ALLOWED_HEALTH_PATHS = List.of(
            "/actuator/health",
            "/actuator/health/liveness",
            "/actuator/health/readiness");

    private static final List<String> DISALLOWED_ACTUATOR_PATHS = List.of(
            "/actuator",
            "/actuator/info",
            "/actuator/env",
            "/actuator/beans",
            "/actuator/metrics",
            "/actuator/configprops",
            "/actuator/health/db",
            "/actuator/health/diskSpace",
            "/actuator/health/unknown");

    @Autowired MockMvc mvc;
    @Autowired ApplicationContext applicationContext;
    @Autowired Environment environment;
    @Autowired UserRepository userRepository;
    @Autowired AuthSessionRepository authSessionRepository;
    @Autowired PasswordEncoder passwordEncoder;

    private SecurityTestSupport security;

    @BeforeEach
    void resetDatabase() {
        security = new SecurityTestSupport(mvc, userRepository, passwordEncoder);
        authSessionRepository.deleteAll();
        userRepository.deleteAll();
    }

    @Test
    void healthLivenessAndReadinessAreAnonymouslyAccessibleAndExposeOnlyStatus() throws Exception {
        MvcResult rootHealth = mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components").doesNotExist())
                .andExpect(jsonPath("$.details").doesNotExist())
                .andReturn();
        assertNoSensitiveDetails(rootHealth.getResponse().getContentAsString());
        mvc.perform(head("/actuator/health")).andExpect(status().isOk());

        for (String path : List.of("/actuator/health/liveness", "/actuator/health/readiness")) {
            MvcResult result = mvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"))
                    .andExpect(jsonPath("$.components").doesNotExist())
                    .andExpect(jsonPath("$.details").doesNotExist())
                    .andExpect(jsonPath("$.groups").doesNotExist())
                    .andReturn();

            String body = result.getResponse().getContentAsString();
            assertThat(body).as("corps JSON minimal sur %s", path)
                    .isEqualTo("{\"status\":\"UP\"}");
            assertNoSensitiveDetails(body);

            mvc.perform(head(path))
                    .andExpect(status().isOk());
        }
    }

    private static void assertNoSensitiveDetails(String body) {
        assertThat(body.toLowerCase())
                .doesNotContain("components", "details", "jdbc", "h2", "postgres",
                        "password", "secret", "diskspace", "datasource");
    }

    @Test
    void disallowedActuatorEndpointsAndMethodsRemainDeniedEvenForAdmin() throws Exception {
        String studentAuth = security.seedAndAuthenticate("student-probe@univ.test", "Secret123!", Role.STUDENT);
        String adminAuth = security.seedAndAuthenticate("admin-probe@univ.test", "Secret123!", Role.ADMIN);

        for (String path : DISALLOWED_ACTUATOR_PATHS) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, studentAuth))
                    .andExpect(status().isForbidden());
            mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, adminAuth))
                    .andExpect(status().isForbidden());
        }

        for (String path : ALLOWED_HEALTH_PATHS) {
            mvc.perform(post(path)).andExpect(status().isUnauthorized());
            mvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, adminAuth))
                    .andExpect(status().isForbidden());
            mvc.perform(delete(path).header(HttpHeaders.AUTHORIZATION, adminAuth))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void readinessRefusingTrafficDegradesReadinessWithoutImpactingLiveness() throws Exception {
        try {
            AvailabilityChangeEvent.publish(applicationContext, ReadinessState.REFUSING_TRAFFIC);

            MvcResult readiness = mvc.perform(get("/actuator/health/readiness"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.status").value("OUT_OF_SERVICE"))
                    .andExpect(jsonPath("$.components").doesNotExist())
                    .andExpect(jsonPath("$.details").doesNotExist())
                    .andReturn();
            assertThat(readiness.getResponse().getContentAsString())
                    .isEqualTo("{\"status\":\"OUT_OF_SERVICE\"}");

            mvc.perform(get("/actuator/health/liveness"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"));
        } finally {
            AvailabilityChangeEvent.publish(applicationContext, ReadinessState.ACCEPTING_TRAFFIC);
        }

        mvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void actuatorProbeConfigurationMatchesKubernetesContract() {
        assertThat(environment.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health");
        assertThat(environment.getProperty("management.endpoint.health.show-details")).isEqualTo("never");
        assertThat(environment.getProperty("management.endpoint.health.show-components")).isEqualTo("never");
        assertThat(environment.getProperty("management.endpoint.health.probes.enabled")).isEqualTo("true");
        assertThat(environment.getProperty("management.endpoint.health.group.liveness.include"))
                .isEqualTo("livenessState");
        assertThat(environment.getProperty("management.endpoint.health.group.readiness.include"))
                .isEqualTo("readinessState,db");
    }
}
