package com.example.demo;

import com.example.demo.config.AuthCookieProperties;
import com.example.demo.config.CorsProperties;
import com.example.demo.entity.Role;
import com.example.demo.repository.AuthSessionRepository;
import com.example.demo.repository.LoginAttemptRepository;
import com.example.demo.repository.RefreshTokenFamilyRepository;
import com.example.demo.repository.RefreshTokenRepository;
import com.example.demo.repository.UserRepository;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import java.security.KeyPair;
import java.time.Duration;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Mission 15 Section F (SC-190, SC-191) — Sécurité navigateur :
 * cookies HttpOnly / Secure / SameSite / Path / Max-Age, CORS preflight, validation Origin/Referer et CSRF.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-browser-security-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "smartcampus.security.cookie.secure=true",
        "smartcampus.security.cookie.same-site=Strict",
        "smartcampus.security.cookie.path=/api/auth",
        "smartcampus.security.cors.allowed-origins=https://app.smartcampus.test,http://localhost:3000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BrowserSecurityTests {

    private static final String ALLOWED_ORIGIN = "https://app.smartcampus.test";
    private static final String FORBIDDEN_ORIGIN = "https://evil.attacker.test";
    private static final String PASSWORD = "BrowserSecret123!";
    private static final String REFRESH_COOKIE = "sc_refresh_token";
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
        registry.add("smartcampus.security.jwt.key-id", () -> "browser-sec-key");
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
    void cookieAndCorsPropertiesRejectInsecureWildcardOrUnsecuredSameSiteNone() {
        assertThatThrownBy(() -> new CorsProperties(
                List.of("*"), List.of("GET"), List.of("Authorization"), List.of(), Duration.ofHours(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Wildcard");

        assertThatThrownBy(() -> new CorsProperties(
                List.of("https://*.smartcampus.test"), List.of("GET"), List.of("Authorization"), List.of(),
                Duration.ofHours(1)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new AuthCookieProperties(
                REFRESH_COOKIE, false, "None", "/api/auth", "", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("secure");
    }

    @Test
    void refreshCookieCarriesHttpOnlySecureSameSiteStrictScopedPathAndClearsIdenticallyOnLogout() throws Exception {
        security.seedUser("cookie@univ.test", PASSWORD, "Cookie User", Role.STUDENT, true);

        MvcResult csrfRes = mvc.perform(get("/api/auth/csrf").header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN))
                .andExpect(status().isOk())
                .andReturn();
        String csrfToken = JsonPath.read(csrfRes.getResponse().getContentAsString(), "$.token");
        Cookie csrfCookie = csrfRes.getResponse().getCookie(CSRF_COOKIE);
        assertThat(csrfCookie).isNotNull();

        MvcResult loginRes = mvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(csrfCookie)
                        .header(CSRF_HEADER, csrfToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"cookie@univ.test\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn();

        String loginSetCookie = loginRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream()
                .filter(header -> header.startsWith(REFRESH_COOKIE + "="))
                .findFirst()
                .orElseThrow();
        assertThat(loginSetCookie)
                .contains(REFRESH_COOKIE + "=rt_")
                .contains("HttpOnly")
                .contains("Secure")
                .contains("SameSite=Strict")
                .contains("Path=/api/auth")
                .contains("Max-Age=604800")
                .doesNotContain("Domain=");

        String jwt = JsonPath.read(loginRes.getResponse().getContentAsString(), "$.token");
        MvcResult logoutRes = mvc.perform(post("/api/auth/logout")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(csrfCookie)
                        .header(CSRF_HEADER, csrfToken)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt))
                .andExpect(status().isNoContent())
                .andReturn();

        String clearSetCookie = logoutRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream()
                .filter(header -> header.startsWith(REFRESH_COOKIE + "="))
                .findFirst()
                .orElseThrow();
        assertThat(clearSetCookie)
                .contains(REFRESH_COOKIE + "=;")
                .contains("HttpOnly")
                .contains("Secure")
                .contains("SameSite=Strict")
                .contains("Path=/api/auth")
                .contains("Max-Age=0")
                .doesNotContain("Domain=");
    }

    @Test
    void corsPreflightAllowsWhitelistedOriginAndBlocksDisallowedOrigin() throws Exception {
        mvc.perform(options("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "Content-Type,X-XSRF-TOKEN"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, ALLOWED_ORIGIN))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true"));

        mvc.perform(options("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, FORBIDDEN_ORIGIN)
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
    }

    @Test
    void csrfProtectionAndOriginValidationBlockMissingInvalidOrCrossSiteAuthRequests() throws Exception {
        security.seedUser("csrf@univ.test", PASSWORD, "Csrf User", Role.STUDENT, true);

        // 1. CSRF manquant sur /api/auth/login -> 403
        mvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"csrf@univ.test\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isForbidden());

        // 2. CSRF invalide (cookie != header) sur /api/auth/login -> 403
        MvcResult csrfRes = mvc.perform(get("/api/auth/csrf")).andExpect(status().isOk()).andReturn();
        String validCsrf = JsonPath.read(csrfRes.getResponse().getContentAsString(), "$.token");
        Cookie csrfCookie = csrfRes.getResponse().getCookie(CSRF_COOKIE);

        mvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(csrfCookie)
                        .header(CSRF_HEADER, "invalid-csrf-token-value")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"csrf@univ.test\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isForbidden());

        // 3. Origine interdite (même avec CSRF valide !) sur login -> 403
        mvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, FORBIDDEN_ORIGIN)
                        .cookie(csrfCookie)
                        .header(CSRF_HEADER, validCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"csrf@univ.test\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isForbidden());

        // 4. Referer interdit (sans Origin) sur login -> 403
        mvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.REFERER, FORBIDDEN_ORIGIN + "/phishing")
                        .cookie(csrfCookie)
                        .header(CSRF_HEADER, validCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"csrf@univ.test\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isForbidden());

        // 5. Origine autorisée + CSRF valide -> login réussit (200)
        MvcResult loginRes = mvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(csrfCookie)
                        .header(CSRF_HEADER, validCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"csrf@univ.test\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String setCookie = loginRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream()
                .filter(header -> header.startsWith(REFRESH_COOKIE + "="))
                .findFirst()
                .orElseThrow();
        String rawRefresh = setCookie.substring(setCookie.indexOf('=') + 1, setCookie.indexOf(';'));

        // 6. /api/auth/refresh sans CSRF -> 403 ; origine interdite -> 403 ; valide -> 200
        mvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(new Cookie(REFRESH_COOKIE, rawRefresh)))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, FORBIDDEN_ORIGIN)
                        .cookie(csrfCookie, new Cookie(REFRESH_COOKIE, rawRefresh))
                        .header(CSRF_HEADER, validCsrf))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(csrfCookie, new Cookie(REFRESH_COOKIE, rawRefresh))
                        .header(CSRF_HEADER, validCsrf))
                .andExpect(status().isOk());

        // 7. Une requête Bearer authentifiée (GET /api/auth/me) ne doit PAS écraser/régénérer XSRF-TOKEN
        String jwt = JsonPath.read(loginRes.getResponse().getContentAsString(), "$.token");
        MvcResult meRes = mvc.perform(get("/api/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt)
                        .cookie(csrfCookie))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(meRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .noneMatch(header -> header.startsWith(CSRF_COOKIE + "="));
    }
}
