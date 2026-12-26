package com.example.demo.config;

import com.example.demo.entity.Equipment;
import com.example.demo.entity.Room;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.RoomRepository;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Initialise de manière transactionnelle et idempotente les données de référence
 * de démonstration SmartCampus (équipements, salles actives/désactivées et associations).
 *
 * <p>Règles d'activation :
 * <ul>
 *   <li>{@code smartcampus.demo.seed=true} est l'interrupteur global obligatoire :
 *       s'il est absent ou vaut {@code false}, ni les comptes ni les données de référence
 *       ne sont chargés (même si le profil {@code demo} est actif ou si
 *       {@code smartcampus.demo.reference-data.seed=true}).</li>
 *   <li>{@code smartcampus.demo.reference-data.seed} (vaut {@code true} par défaut quand
 *       l'interrupteur global est actif) est une option secondaire permettant de désactiver
 *       uniquement les salles et équipements tout en conservant les comptes de démonstration.</li>
 * </ul>
 *
 * <p>Ne s'exécute jamais automatiquement en production, ne supprime aucune donnée existante,
 * ne modifie jamais silencieusement une salle ou un équipement déjà présent (correspondance par
 * clés naturelles {@code equipments.name} et {@code (rooms.building, rooms.code)}) et ne crée
 * aucune réservation artificielle.
 */
@Component
@Order(200)
@Conditional(DemoReferenceDataInitializer.ReferenceDataSeedCondition.class)
public class DemoReferenceDataInitializer implements ApplicationRunner {

    static final class ReferenceDataSeedCondition extends AllNestedConditions {

        ReferenceDataSeedCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(name = "smartcampus.demo.seed", havingValue = "true")
        static class GlobalDemoSeedEnabled {
        }

        @ConditionalOnProperty(
                name = "smartcampus.demo.reference-data.seed",
                havingValue = "true",
                matchIfMissing = true)
        static class ReferenceDataNotDisabled {
        }
    }

    private static final Logger log = LoggerFactory.getLogger(DemoReferenceDataInitializer.class);

    public record DemoRoomSpec(
            String building,
            String code,
            String name,
            int capacity,
            boolean active,
            List<String> equipmentNames) {
    }

    public static final List<String> DEFAULT_EQUIPMENTS = List.of(
            "Projecteur",
            "Tableau blanc",
            "HDMI",
            "Microphone",
            "Climatisation",
            "Visioconférence",
            "Ordinateurs",
            "Écran interactif",
            "Système audio");

    public static final List<DemoRoomSpec> DEFAULT_ROOMS = List.of(
            // Bâtiment Administration (salles de réunion dont 1 désactivée)
            new DemoRoomSpec("Administration", "ADM-101", "Salle de réunion Direction", 12, true,
                    List.of("Climatisation", "Écran interactif", "HDMI", "Visioconférence")),
            new DemoRoomSpec("Administration", "ADM-102", "Salle de réunion Conseil", 20, true,
                    List.of("Climatisation", "Microphone", "Projecteur", "Système audio", "Visioconférence")),
            new DemoRoomSpec("Administration", "ADM-201", "Salle de réunion Archives", 10, false,
                    List.of("Tableau blanc")),

            // Bâtiment Informatique (laboratoires informatiques dont 1 désactivé)
            new DemoRoomSpec("Informatique", "INFO-101", "Laboratoire Systèmes et Réseaux", 24, true,
                    List.of("Climatisation", "HDMI", "Ordinateurs", "Projecteur", "Tableau blanc")),
            new DemoRoomSpec("Informatique", "INFO-102", "Laboratoire Génie Logiciel", 30, true,
                    List.of("Climatisation", "Écran interactif", "HDMI", "Ordinateurs", "Tableau blanc")),
            new DemoRoomSpec("Informatique", "INFO-201", "Laboratoire Sécurité (Maintenance)", 18, false,
                    List.of("HDMI", "Ordinateurs", "Tableau blanc")),

            // Bâtiment Lettres (salles de cours et amphithéâtre)
            new DemoRoomSpec("Lettres", "LET-101", "Salle de cours Voltaire", 35, true,
                    List.of("Projecteur", "Tableau blanc")),
            new DemoRoomSpec("Lettres", "LET-102", "Salle de cours Séminaire", 28, true,
                    List.of("HDMI", "Projecteur", "Tableau blanc", "Visioconférence")),
            new DemoRoomSpec("Lettres", "LET-201", "Amphithéâtre Humanités", 120, true,
                    List.of("Climatisation", "HDMI", "Microphone", "Projecteur", "Système audio")),

            // Bâtiment Sciences (salles de cours et grand amphithéâtre)
            new DemoRoomSpec("Sciences", "SCI-101", "Salle de cours Lavoisier", 40, true,
                    List.of("HDMI", "Projecteur", "Tableau blanc")),
            new DemoRoomSpec("Sciences", "SCI-102", "Salle de cours Curie", 32, true,
                    List.of("Climatisation", "Écran interactif", "Tableau blanc")),
            new DemoRoomSpec("Sciences", "SCI-301", "Amphithéâtre Poincaré", 180, true,
                    List.of("Climatisation", "HDMI", "Microphone", "Projecteur", "Système audio", "Visioconférence"))
    );

    private final EquipmentRepository equipmentRepository;
    private final RoomRepository roomRepository;

    public DemoReferenceDataInitializer(
            EquipmentRepository equipmentRepository,
            RoomRepository roomRepository) {
        this.equipmentRepository = equipmentRepository;
        this.roomRepository = roomRepository;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        Map<String, Equipment> equipmentByName = seedEquipments();
        seedRooms(equipmentByName);
    }

    private Map<String, Equipment> seedEquipments() {
        Map<String, Equipment> equipmentByName = new LinkedHashMap<>();
        int created = 0;
        for (String name : DEFAULT_EQUIPMENTS) {
            Equipment equipment = equipmentRepository.findByName(name).orElse(null);
            if (equipment == null) {
                Equipment createdEquipment = new Equipment();
                createdEquipment.setName(name);
                equipment = equipmentRepository.saveAndFlush(createdEquipment);
                created++;
                log.info("Équipement de démonstration créé: {}", name);
            } else {
                log.debug("Équipement de démonstration déjà présent: {}", name);
            }
            equipmentByName.put(name, equipment);
        }
        log.info("Initialisation des équipements de démonstration terminée ({} créés, {} déjà présents).",
                created, DEFAULT_EQUIPMENTS.size() - created);
        return equipmentByName;
    }

    private void seedRooms(Map<String, Equipment> equipmentByName) {
        int created = 0;
        for (DemoRoomSpec spec : DEFAULT_ROOMS) {
            if (roomRepository.existsByBuildingAndCode(spec.building(), spec.code())) {
                log.debug("Salle de démonstration déjà présente (conservée telle quelle): {} / {}",
                        spec.building(), spec.code());
                continue;
            }
            Room room = new Room();
            room.setBuilding(spec.building());
            room.setCode(spec.code());
            room.setName(spec.name());
            room.setCapacity(spec.capacity());
            room.setActive(spec.active());

            Set<Equipment> attached = new LinkedHashSet<>();
            for (String equipmentName : spec.equipmentNames()) {
                Equipment equipment = equipmentByName.get(equipmentName);
                if (equipment == null) {
                    throw new IllegalStateException("Équipement de référence introuvable : " + equipmentName);
                }
                attached.add(equipment);
            }
            room.setEquipment(attached);
            roomRepository.saveAndFlush(room);
            created++;
            log.info("Salle de démonstration créée: {} / {} ({}, capacité {}, active={})",
                    spec.building(), spec.code(), spec.name(), spec.capacity(), spec.active());
        }
        log.info("Initialisation des salles de démonstration terminée ({} créées, {} déjà présentes).",
                created, DEFAULT_ROOMS.size() - created);
    }
}
