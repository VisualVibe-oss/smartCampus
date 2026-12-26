package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Base des tests d'intégration PostgreSQL 17 en mode JWT RS256 activé ({@code smartcampus.security.jwt.enabled=true})
 * avec Flyway V1–V9, Hibernate {@code ddl-auto=validate} et paire RSA 2048 bits éphémère en mémoire.
 */
@SpringBootTest(properties = {
        "smartcampus.security.cleanup.enabled=false",
        "smartcampus.security.cors.allowed-origins=https://app.smartcampus.test,http://localhost:3000"
})
@AutoConfigureMockMvc
@ActiveProfiles("postgres")
@Import(PostgresTestContainerConfiguration.class)
public abstract class AbstractJwtPostgresIT {

    protected static final String ALLOWED_ORIGIN = "https://app.smartcampus.test";
    protected static final String REFRESH_COOKIE = "sc_refresh_token";
    protected static final String CSRF_COOKIE = "XSRF-TOKEN";
    protected static final String CSRF_HEADER = "X-XSRF-TOKEN";

    private static final KeyPair EPHEMERAL_RSA = generateEphemeralRsa();
    private static final String PRIVATE_PEM = toPem("PRIVATE KEY", EPHEMERAL_RSA.getPrivate().getEncoded());
    private static final String PUBLIC_PEM = toPem("PUBLIC KEY", EPHEMERAL_RSA.getPublic().getEncoded());

    @DynamicPropertySource
    static void registerJwtProperties(DynamicPropertyRegistry registry) {
        registry.add("smartcampus.security.jwt.enabled", () -> "true");
        registry.add("smartcampus.security.jwt.issuer", () -> "smartcampus-api-pg");
        registry.add("smartcampus.security.jwt.audience", () -> "smartcampus-clients-pg");
        registry.add("smartcampus.security.jwt.key-id", () -> "pg-ephemeral-rsa");
        registry.add("smartcampus.security.jwt.access-token-ttl", () -> "PT15M");
        registry.add("smartcampus.security.jwt.private-key-pem", () -> PRIVATE_PEM);
        registry.add("smartcampus.security.jwt.public-key-pem", () -> PUBLIC_PEM);
    }

    @Autowired protected MockMvc mvc;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected PasswordEncoder passwordEncoder;

    protected DatabaseFixtures fixtures;

    @BeforeEach
    void resetDatabase() {
        fixtures = new DatabaseFixtures(jdbc, passwordEncoder);
        fixtures.truncateAll();
    }

    protected CsrfTokens fetchCsrf() throws Exception {
        MvcResult result = mvc.perform(get("/api/auth/csrf").header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN))
                .andExpect(status().isOk())
                .andReturn();
        String token = JsonPath.read(result.getResponse().getContentAsString(), "$.token");
        Cookie cookie = result.getResponse().getCookie(CSRF_COOKIE);
        assertThat(cookie).isNotNull();
        return new CsrfTokens(token, cookie);
    }

    protected JwtSessionTokens jwtLogin(String email, String password) throws Exception {
        CsrfTokens csrf = fetchCsrf();
        MvcResult result = mvc.perform(post("/api/auth/login")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(csrf.cookie())
                        .header(CSRF_HEADER, csrf.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password)))
                .andExpect(status().isOk())
                .andReturn();
        return extractSessionTokens(result);
    }

    protected JwtSessionTokens jwtRefresh(String rawRefreshToken) throws Exception {
        CsrfTokens csrf = fetchCsrf();
        MvcResult result = mvc.perform(post("/api/auth/refresh")
                        .header(HttpHeaders.ORIGIN, ALLOWED_ORIGIN)
                        .cookie(csrf.cookie(), new Cookie(REFRESH_COOKIE, rawRefreshToken))
                        .header(CSRF_HEADER, csrf.token()))
                .andExpect(status().isOk())
                .andReturn();
        return extractSessionTokens(result);
    }

    protected static String findRefreshSetCookie(MvcResult result) {
        return result.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream()
                .filter(header -> header.startsWith(REFRESH_COOKIE + "="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing Set-Cookie header for " + REFRESH_COOKIE));
    }

    protected static JwtSessionTokens extractSessionTokens(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        String accessToken = JsonPath.read(body, "$.token");
        String setCookie = findRefreshSetCookie(result);
        String rawRefresh = setCookie.substring(
                setCookie.indexOf(REFRESH_COOKIE + "=") + REFRESH_COOKIE.length() + 1);
        int semi = rawRefresh.indexOf(';');
        if (semi >= 0) {
            rawRefresh = rawRefresh.substring(0, semi);
        }
        return new JwtSessionTokens(accessToken, rawRefresh, setCookie, body);
    }

    private static KeyPair generateEphemeralRsa() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to generate ephemeral RSA keypair for tests", exception);
        }
    }

    private static String toPem(String type, byte[] encoded) {
        String base64 = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8)).encodeToString(encoded);
        return "-----BEGIN " + type + "-----\n" + base64 + "\n-----END " + type + "-----\n";
    }

    protected record CsrfTokens(String token, Cookie cookie) {
    }

    protected record JwtSessionTokens(String accessToken, String refreshToken, String setCookieHeader, String rawBody) {
    }
}
