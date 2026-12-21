package com.example.demo.config;

import com.example.demo.entity.Role;
import com.example.demo.entity.User;
import com.example.demo.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Initialise des comptes de démonstration (STUDENT, STAFF, ADMIN).
 * Activé uniquement avec smartcampus.demo.seed=true.
 * Les mots de passe sont fournis par configuration/environnement ; les valeurs
 * par défaut sont des identifiants de démo locaux, pas des secrets réels.
 */
@Component
@ConditionalOnProperty(name = "smartcampus.demo.seed", havingValue = "true")
public class DemoAccountInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoAccountInitializer.class);

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final String studentEmail;
    private final String studentPassword;
    private final String staffEmail;
    private final String staffPassword;
    private final String adminEmail;
    private final String adminPassword;

    public DemoAccountInitializer(UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            @Value("${smartcampus.demo.student-email:student.demo@smartcampus.test}") String studentEmail,
            @Value("${smartcampus.demo.student-password:DemoStudent123!}") String studentPassword,
            @Value("${smartcampus.demo.staff-email:staff.demo@smartcampus.test}") String staffEmail,
            @Value("${smartcampus.demo.staff-password:DemoStaff123!}") String staffPassword,
            @Value("${smartcampus.demo.admin-email:admin.demo@smartcampus.test}") String adminEmail,
            @Value("${smartcampus.demo.admin-password:DemoAdmin123!}") String adminPassword) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.studentEmail = studentEmail;
        this.studentPassword = studentPassword;
        this.staffEmail = staffEmail;
        this.staffPassword = staffPassword;
        this.adminEmail = adminEmail;
        this.adminPassword = adminPassword;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        createIfMissing(studentEmail, studentPassword, "Étudiant Démo", Role.STUDENT);
        createIfMissing(staffEmail, staffPassword, "Personnel Démo", Role.STAFF);
        createIfMissing(adminEmail, adminPassword, "Administrateur Démo", Role.ADMIN);
    }

    private void createIfMissing(String email, String rawPassword, String fullName, Role role) {
        if (userRepository.existsByEmailIgnoreCase(email)) {
            log.info("Compte de démonstration déjà présent: {} ({})", email, role);
            return;
        }
        User user = new User();
        user.setEmail(email);
        user.setFullName(fullName);
        user.setRole(role);
        user.setActive(true);
        user.setPasswordHash(passwordEncoder.encode(rawPassword));
        userRepository.saveAndFlush(user);
        log.info("Compte de démonstration créé: {} ({})", email, role);
    }
}
