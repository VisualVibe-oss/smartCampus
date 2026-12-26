package com.example.demo;

import com.example.demo.config.DemoAccountInitializer;
import com.example.demo.config.DemoReferenceDataInitializer;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.RoomRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Vérifie que les données de démonstration ne sont jamais chargées automatiquement
 * lorsque le profil {@code demo} et les propriétés opt-in sont désactivés (SC-26).
 */
@SpringBootTest
@ActiveProfiles("test")
class DemoReferenceDataDisabledTests {

    @Autowired ObjectProvider<DemoReferenceDataInitializer> referenceDataInitializer;
    @Autowired ObjectProvider<DemoAccountInitializer> accountInitializer;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired RoomRepository roomRepository;

    @Test
    void demoInitializersAreAbsentWhenNotExplicitlyEnabled() {
        assertThat(referenceDataInitializer.getIfAvailable()).isNull();
        assertThat(accountInitializer.getIfAvailable()).isNull();
        assertThat(equipmentRepository.findByName("Projecteur")).isEmpty();
        assertThat(roomRepository.existsByBuildingAndCode("Sciences", "SCI-301")).isFalse();
    }
}
