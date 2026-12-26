package com.example.demo;

import com.example.demo.entity.Role;
import com.example.demo.entity.User;
import com.example.demo.repository.UserRepository;
import com.jayway.jsonpath.JsonPath;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Utilitaire de test partagé : crée les comptes de fixture via UserRepository + PasswordEncoder,
 * puis obtient de véritables jetons Bearer via POST /api/auth/login.
 */
final class SecurityTestSupport {

    private final MockMvc mvc;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    SecurityTestSupport(MockMvc mvc, UserRepository userRepository, PasswordEncoder passwordEncoder) {
        this.mvc = mvc;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
    }

    User seedUser(String email, String rawPassword, String fullName, Role role, boolean active) {
        User user = new User();
        user.setEmail(email.trim());
        user.setPasswordHash(passwordEncoder.encode(rawPassword));
        user.setFullName(fullName);
        user.setRole(role);
        user.setActive(active);
        return userRepository.saveAndFlush(user);
    }

    User seedUser(String email, String rawPassword, Role role) {
        return seedUser(email, rawPassword, "Compte de test " + role.name(), role, true);
    }

    String loginAndGetToken(String email, String rawPassword) throws Exception {
        MvcResult result = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s"}
                                """.formatted(email, rawPassword)))
                .andExpect(status().isOk())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.token");
    }

    String bearerHeader(String email, String rawPassword) throws Exception {
        return "Bearer " + loginAndGetToken(email, rawPassword);
    }

    String seedAndAuthenticate(String email, String rawPassword, Role role) throws Exception {
        seedUser(email, rawPassword, role);
        return bearerHeader(email, rawPassword);
    }

    String createEquipmentAsAdmin(String adminAuthorization, String name) throws Exception {
        MvcResult result = mvc.perform(post("/api/equipment")
                        .header(HttpHeaders.AUTHORIZATION, adminAuthorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    String createRoomAsAdmin(String adminAuthorization, String code, String name, String building,
            int capacity, boolean active, String... equipmentIds) throws Exception {
        String idsJson = Arrays.stream(equipmentIds)
                .filter(id -> id != null && !id.isBlank())
                .map(id -> "\"" + id + "\"")
                .collect(Collectors.joining(","));
        MvcResult result = mvc.perform(post("/api/rooms")
                        .header(HttpHeaders.AUTHORIZATION, adminAuthorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"code":"%s","name":"%s","building":"%s","capacity":%d,
                                 "active":%s,"equipmentIds":[%s]}
                                """.formatted(code, name, building, capacity, active, idsJson)))
                .andExpect(status().isCreated())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }
}
