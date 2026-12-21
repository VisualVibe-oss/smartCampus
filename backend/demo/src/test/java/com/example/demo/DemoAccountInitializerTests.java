package com.example.demo;

import com.example.demo.config.DemoAccountInitializer;
import com.example.demo.entity.Role;
import com.example.demo.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-demo-seed-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "smartcampus.demo.seed=true",
        "smartcampus.demo.student-email=student.demo@smartcampus.test",
        "smartcampus.demo.student-password=DemoStudent123!",
        "smartcampus.demo.staff-email=staff.demo@smartcampus.test",
        "smartcampus.demo.staff-password=DemoStaff123!",
        "smartcampus.demo.admin-email=admin.demo@smartcampus.test",
        "smartcampus.demo.admin-password=DemoAdmin123!"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DemoAccountInitializerTests {

    @Autowired MockMvc mvc;
    @Autowired UserRepository userRepository;
    @Autowired DemoAccountInitializer initializer;

    @Test
    void demoAccountsAreSeededAndCanAuthenticate() throws Exception {
        assertThat(userRepository.findByEmailIgnoreCase("student.demo@smartcampus.test")).isPresent()
                .get().satisfies(u -> {
                    assertThat(u.getRole()).isEqualTo(Role.STUDENT);
                    assertThat(u.isActive()).isTrue();
                });
        assertThat(userRepository.findByEmailIgnoreCase("staff.demo@smartcampus.test")).isPresent()
                .get().satisfies(u -> {
                    assertThat(u.getRole()).isEqualTo(Role.STAFF);
                    assertThat(u.isActive()).isTrue();
                });
        assertThat(userRepository.findByEmailIgnoreCase("admin.demo@smartcampus.test")).isPresent()
                .get().satisfies(u -> {
                    assertThat(u.getRole()).isEqualTo(Role.ADMIN);
                    assertThat(u.isActive()).isTrue();
                });

        login("student.demo@smartcampus.test", "DemoStudent123!", "STUDENT");
        login("staff.demo@smartcampus.test", "DemoStaff123!", "STAFF");
        login("admin.demo@smartcampus.test", "DemoAdmin123!", "ADMIN");
    }

    @Test
    void demoSeedingIsIdempotent() throws Exception {
        long before = userRepository.count();
        initializer.run(new DefaultApplicationArguments());
        initializer.run(new DefaultApplicationArguments());
        assertThat(userRepository.count()).isEqualTo(before);
    }

    private void login(String email, String password, String role) throws Exception {
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s"}
                                """.formatted(email, password)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.role").value(role))
                .andExpect(jsonPath("$.token").isString());
    }
}
