package com.example.demo.postgres;

import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SC-193 — Validation PostgreSQL 17 de l'administration sécurisée des utilisateurs (/api/users) :
 * RBAC strict ADMIN (y compris refus d'auto-administration), unicité e-mail insensible à la casse
 * (uq_users_email_ci), validation DTO, révocation immédiate des sessions opaques à la désactivation
 * et intégrité référentielle des suppressions (user_id et revoked_by).
 */
class UserAdminPostgresIT extends AbstractPostgresIT {

    private static final String PASSWORD = "PostgresUserAdmin123!";

    @Test
    void usersAdminRbacEnforces401ForAnonymous403ForStudentAndStaffAndPreservesAuthMe() throws Exception {
        AuthenticatedAccount admin = authenticateNewUser("admin.pg@univ.test", "Admin PG", "ADMIN", PASSWORD);
        AuthenticatedAccount staff = authenticateNewUser("staff.pg@univ.test", "Staff PG", "STAFF", PASSWORD);
        AuthenticatedAccount student = authenticateNewUser("student.pg@univ.test", "Student PG", "STUDENT", PASSWORD);

        // Anonyme -> 401
        mvc.perform(get("/api/users")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/users")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"anon@univ.test\",\"password\":\"Password123!\",\"fullName\":\"Anon\",\"role\":\"ADMIN\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(put("/api/users/{id}", student.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"student.pg@univ.test\",\"fullName\":\"Hack\",\"role\":\"ADMIN\",\"active\":true}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/users/{id}", student.id())).andExpect(status().isUnauthorized());

        // STUDENT et STAFF -> 403 y compris sur leur propre profil via /api/users/{self}
        for (AuthenticatedAccount nonAdmin : new AuthenticatedAccount[]{student, staff}) {
            mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, nonAdmin.authorization()))
                    .andExpect(status().isForbidden());
            mvc.perform(get("/api/users/{id}", nonAdmin.id()).header(HttpHeaders.AUTHORIZATION, nonAdmin.authorization()))
                    .andExpect(status().isForbidden());
            mvc.perform(head("/api/users/{id}", nonAdmin.id()).header(HttpHeaders.AUTHORIZATION, nonAdmin.authorization()))
                    .andExpect(status().isForbidden());
            mvc.perform(put("/api/users/{id}", nonAdmin.id())
                            .header(HttpHeaders.AUTHORIZATION, nonAdmin.authorization())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"%s\",\"fullName\":\"Escalated\",\"role\":\"ADMIN\",\"active\":true}"
                                    .formatted(nonAdmin.email())))
                    .andExpect(status().isForbidden());
            mvc.perform(delete("/api/users/{id}", nonAdmin.id())
                            .header(HttpHeaders.AUTHORIZATION, nonAdmin.authorization()))
                    .andExpect(status().isForbidden());

            // /api/auth/me reste accessible sans exposer passwordHash
            String meBody = mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, nonAdmin.authorization()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(nonAdmin.id().toString()))
                    .andExpect(jsonPath("$.role").value(nonAdmin.role()))
                    .andExpect(jsonPath("$.passwordHash").doesNotExist())
                    .andReturn().getResponse().getContentAsString();
            assertThat(meBody).doesNotContain("passwordHash");
        }

        // Vérifie l'intégrité des rôles en base PostgreSQL
        assertThat(jdbc.queryForObject("SELECT role FROM users WHERE id = ?", String.class, student.id()))
                .isEqualTo("STUDENT");
        assertThat(jdbc.queryForObject("SELECT role FROM users WHERE id = ?", String.class, staff.id()))
                .isEqualTo("STAFF");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isEqualTo(3);

        // ADMIN accède sans fuite de passwordHash
        String listBody = mvc.perform(get("/api/users").header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(listBody).doesNotContain("passwordHash").doesNotContain("$2a$");
    }

    @Test
    void caseInsensitiveEmailUniquenessValidationAndCrudWorkOnPostgres17() throws Exception {
        AuthenticatedAccount admin = authenticateNewUser("admin.crud@univ.test", "Admin CRUD", "ADMIN", PASSWORD);

        MvcResult created = mvc.perform(post("/api/users")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"  Yasmine.Idrissi@Univ.Test  ","password":"ValidPassword123!",
                                 "fullName":"  Yasmine Idrissi  ","role":"STAFF"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.email").value("Yasmine.Idrissi@Univ.Test"))
                .andExpect(jsonPath("$.fullName").value("Yasmine Idrissi"))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.passwordHash").doesNotExist())
                .andReturn();
        String userId = JsonPath.read(created.getResponse().getContentAsString(), "$.id");

        // Doublon sans distinction de casse -> 409 sans insertion
        mvc.perform(post("/api/users")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"yasmine.idrissi@univ.test","password":"OtherPassword123!",
                                 "fullName":"Doublon","role":"STUDENT"}
                                """))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isEqualTo(2);

        // Validation stricte -> 400
        mvc.perform(post("/api/users")
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"invalid-email","password":"short","fullName":"  ","role":"STUDENT"}
                                """))
                .andExpect(status().isBadRequest());

        // Conflit d'e-mail en mise à jour vers l'e-mail d'admin (casse différente) -> 409 sans modification
        mvc.perform(put("/api/users/{id}", userId)
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"ADMIN.CRUD@UNIV.TEST","fullName":"Conflit","role":"ADMIN","active":true}
                                """))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT email FROM users WHERE id = ?", String.class, UUID.fromString(userId)))
                .isEqualTo("Yasmine.Idrissi@Univ.Test");
    }

    @Test
    void deactivationRevokesAllOpaqueSessionsBlocksNewLoginsAndPreservesOtherUsersOnPostgres17() throws Exception {
        AuthenticatedAccount admin = authenticateNewUser("admin.deact@univ.test", "Admin Deact", "ADMIN", PASSWORD);
        AuthenticatedAccount target = authenticateNewUser("target.deact@univ.test", "Target Deact", "STAFF", PASSWORD);
        AuthenticatedAccount bystander = authenticateNewUser("bystander.deact@univ.test", "Bystander", "STUDENT", PASSWORD);

        String targetSecondSession = loginBearer(target.email(), PASSWORD);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM auth_sessions WHERE user_id = ? AND revoked_at IS NULL",
                Integer.class, target.id())).isEqualTo(2);

        // Désactivation -> révocation immédiate des 2 sessions de target
        mvc.perform(put("/api/users/{id}", target.id())
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"target.deact@univ.test","fullName":"Target Deact","role":"STAFF","active":false}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM auth_sessions WHERE user_id = ? AND revoked_at IS NULL",
                Integer.class, target.id())).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM auth_sessions WHERE user_id = ? AND revoked_at IS NULL",
                Integer.class, bystander.id())).isEqualTo(1);

        // Anciennes sessions rejetées en 401 ; nouvelle connexion refusée en 403
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, target.authorization()))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, targetSecondSession))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(target.email(), PASSWORD)))
                .andExpect(status().isForbidden());

        // Réactivation ne ressuscite pas les sessions révoquées
        mvc.perform(put("/api/users/{id}", target.id())
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"target.deact@univ.test","fullName":"Target Deact","role":"STAFF","active":true}
                                """))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, target.authorization()))
                .andExpect(status().isUnauthorized());

        // Sessions des autres utilisateurs intactes
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, bystander.authorization()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isOk());
    }

    @Test
    void deleteRejectsUsersReferencedAsOwnerOrRevokerWith409AndDeletesUnreferencedUsersCleanly() throws Exception {
        AuthenticatedAccount admin = authenticateNewUser("admin.del@univ.test", "Admin Del", "ADMIN", PASSWORD);
        AuthenticatedAccount revoker = authenticateNewUser("revoker.del@univ.test", "Revoker Admin", "ADMIN", PASSWORD);
        AuthenticatedAccount owner = authenticateNewUser("owner.del@univ.test", "Owner Student", "STUDENT", PASSWORD);
        AuthenticatedAccount deletable = authenticateNewUser("free.del@univ.test", "Free Staff", "STAFF", PASSWORD);

        UUID roomId = fixtures.room("Sciences", "D101", 25, true);
        Instant start = Instant.now().plus(10, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        fixtures.revoked(roomId, owner.id(), start, revoker.id());

        // Référencé par user_id -> 409, compte et session préservés
        mvc.perform(delete("/api/users/{id}", owner.id())
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE id = ?", Integer.class, owner.id()))
                .isEqualTo(1);
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, owner.authorization()))
                .andExpect(status().isOk());

        // Référencé par revoked_by -> 409, compte et session préservés
        mvc.perform(delete("/api/users/{id}", revoker.id())
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE id = ?", Integer.class, revoker.id()))
                .isEqualTo(1);
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, revoker.authorization()))
                .andExpect(status().isOk());

        // Non référencé -> 204, sessions purgées et jeton immédiatement invalide
        mvc.perform(delete("/api/users/{id}", deletable.id())
                        .header(HttpHeaders.AUTHORIZATION, admin.authorization()))
                .andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE id = ?", Integer.class, deletable.id()))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_sessions WHERE user_id = ?",
                Integer.class, deletable.id())).isZero();
        mvc.perform(get("/api/auth/me").header(HttpHeaders.AUTHORIZATION, deletable.authorization()))
                .andExpect(status().isUnauthorized());
    }
}
