package com.example.demo;

import com.example.demo.config.DemoAccountInitializer;
import com.example.demo.config.DemoReferenceDataInitializer;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.UserRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests de régression de la matrice de configuration SC-26 (interrupteur global
 * {@code smartcampus.demo.seed} et option secondaire {@code smartcampus.demo.reference-data.seed}).
 */
class DemoSeedConfigurationPrecedenceTests {

    @Test
    void case1_withoutDemoProfileOrFlagsNeitherAccountsNorReferenceDataAreSeeded() {
        assertSeedOutcome(List.of("test"), List.of(), false, false);
    }

    @Test
    void case3_demoProfileWithDefaultsSeedsAccountsAndReferenceData() {
        assertSeedOutcome(List.of("test", "demo"), List.of(), true, true);
    }

    @Test
    void case4_demoProfileWithGlobalSeedFalseDisablesBothAccountsAndReferenceData() {
        assertSeedOutcome(
                List.of("test", "demo"),
                List.of("--smartcampus.demo.seed=false"),
                false,
                false);
    }

    @Test
    void case5_globalSeedTrueAndReferenceDataFalseSeedsOnlyAccounts() {
        assertSeedOutcome(
                List.of("test"),
                List.of("--smartcampus.demo.seed=true", "--smartcampus.demo.reference-data.seed=false"),
                true,
                false);
    }

    @Test
    void case7_globalSeedFalseWinsOverReferenceDataTrue() {
        assertSeedOutcome(
                List.of("test"),
                List.of("--smartcampus.demo.seed=false", "--smartcampus.demo.reference-data.seed=true"),
                false,
                false);
    }

    private void assertSeedOutcome(
            List<String> profiles,
            List<String> extraArgs,
            boolean expectAccountsSeeded,
            boolean expectReferenceDataSeeded) {
        String dbName = "smartcampus-prec-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        List<String> args = new ArrayList<>();
        args.add("--server.port=0");
        args.add("--spring.main.banner-mode=off");
        args.add("--spring.datasource.url=jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        args.add("--spring.datasource.username=sa");
        args.add("--spring.datasource.password=");
        args.addAll(extraArgs);

        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(DemoApplication.class)
                .web(WebApplicationType.SERVLET)
                .profiles(profiles.toArray(String[]::new))
                .run(args.toArray(String[]::new))) {

            DemoAccountInitializer accountBean =
                    ctx.getBeanProvider(DemoAccountInitializer.class).getIfAvailable();
            DemoReferenceDataInitializer referenceBean =
                    ctx.getBeanProvider(DemoReferenceDataInitializer.class).getIfAvailable();

            UserRepository userRepository = ctx.getBean(UserRepository.class);
            EquipmentRepository equipmentRepository = ctx.getBean(EquipmentRepository.class);
            RoomRepository roomRepository = ctx.getBean(RoomRepository.class);

            if (expectAccountsSeeded) {
                assertThat(accountBean).as("DemoAccountInitializer attendu actif").isNotNull();
                assertThat(userRepository.count()).isEqualTo(3);
            } else {
                assertThat(accountBean).as("DemoAccountInitializer attendu désactivé").isNull();
                assertThat(userRepository.count()).isZero();
            }

            if (expectReferenceDataSeeded) {
                assertThat(referenceBean).as("DemoReferenceDataInitializer attendu actif").isNotNull();
                assertThat(equipmentRepository.count())
                        .isEqualTo(DemoReferenceDataInitializer.DEFAULT_EQUIPMENTS.size());
                assertThat(roomRepository.count())
                        .isEqualTo(DemoReferenceDataInitializer.DEFAULT_ROOMS.size());
            } else {
                assertThat(referenceBean).as("DemoReferenceDataInitializer attendu désactivé").isNull();
                assertThat(equipmentRepository.count()).isZero();
                assertThat(roomRepository.count()).isZero();
            }
        }
    }
}
