package com.example.demo;

import com.example.demo.config.DemoReferenceDataInitializer;
import com.example.demo.entity.Equipment;
import com.example.demo.entity.Room;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Vérification H2 du mécanisme d'initialisation des données de référence (SC-26).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smartcampus-demo-refdata-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "smartcampus.demo.seed=true",
        "smartcampus.demo.reference-data.seed=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DemoReferenceDataInitializerTests {

    @Autowired MockMvc mvc;
    @Autowired DemoReferenceDataInitializer initializer;
    @Autowired EquipmentRepository equipmentRepository;
    @Autowired RoomRepository roomRepository;
    @Autowired ReservationRepository reservationRepository;

    @BeforeEach
    void resetReferenceTablesToCleanSeedState() {
        reservationRepository.deleteAll();
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();
        initializer.run(new DefaultApplicationArguments());
    }

    @Test
    void initializesRealisticDatasetOnEmptyDatabaseWithoutArtificialReservations() {
        List<Equipment> equipments = equipmentRepository.findAll();
        List<Room> rooms = roomRepository.findAll();

        assertThat(equipments)
                .extracting(Equipment::getName)
                .containsExactlyInAnyOrderElementsOf(DemoReferenceDataInitializer.DEFAULT_EQUIPMENTS);

        assertThat(rooms).hasSize(DemoReferenceDataInitializer.DEFAULT_ROOMS.size());
        assertThat(rooms.stream().map(Room::getBuilding).collect(Collectors.toSet()))
                .hasSizeGreaterThanOrEqualTo(3)
                .containsExactlyInAnyOrder("Administration", "Informatique", "Lettres", "Sciences");
        assertThat(rooms.stream().filter(Room::isActive).count()).isEqualTo(10);
        assertThat(rooms.stream().filter(r -> !r.isActive()).count()).isEqualTo(2);
        assertThat(reservationRepository.count()).isZero();

        for (DemoReferenceDataInitializer.DemoRoomSpec spec : DemoReferenceDataInitializer.DEFAULT_ROOMS) {
            Room persisted = roomRepository.findAll().stream()
                    .filter(r -> r.getBuilding().equals(spec.building()) && r.getCode().equals(spec.code()))
                    .findFirst()
                    .orElseThrow();
            Room withEquipments = roomRepository.findWithEquipmentById(persisted.getId()).orElseThrow();
            assertThat(withEquipments.getName()).isEqualTo(spec.name());
            assertThat(withEquipments.getCapacity()).isEqualTo(spec.capacity());
            assertThat(withEquipments.isActive()).isEqualTo(spec.active());
            assertThat(withEquipments.getEquipment())
                    .extracting(Equipment::getName)
                    .containsExactlyInAnyOrderElementsOf(spec.equipmentNames());
        }
    }

    @Test
    void secondStartupRunIsStrictlyIdempotentWithZeroDuplicates() {
        long equipmentsBefore = equipmentRepository.count();
        long roomsBefore = roomRepository.count();

        initializer.run(new DefaultApplicationArguments());
        initializer.run(new DefaultApplicationArguments());

        assertThat(equipmentRepository.count()).isEqualTo(equipmentsBefore);
        assertThat(roomRepository.count()).isEqualTo(roomsBefore);
    }

    @Test
    void existingDatabaseDataAndManualModificationsArePreservedAcrossRestarts() {
        // 1) Données créées manuellement par un administrateur.
        Equipment manualEquipment = new Equipment();
        manualEquipment.setName("Imprimante 3D");
        manualEquipment = equipmentRepository.saveAndFlush(manualEquipment);

        Room manualRoom = new Room();
        manualRoom.setBuilding("Atelier");
        manualRoom.setCode("FAB-01");
        manualRoom.setName("FabLab Étudiant");
        manualRoom.setCapacity(16);
        manualRoom.setActive(true);
        manualRoom.setEquipment(Set.of(manualEquipment));
        manualRoom = roomRepository.saveAndFlush(manualRoom);

        // 2) Modification manuelle d'une salle initialisée par le seed.
        Room seededRoom = roomRepository.findAll().stream()
                .filter(r -> r.getBuilding().equals("Sciences") && r.getCode().equals("SCI-101"))
                .findFirst()
                .orElseThrow();
        seededRoom = roomRepository.findWithEquipmentById(seededRoom.getId()).orElseThrow();
        seededRoom.setName("Salle Lavoisier Rénovée");
        seededRoom.setCapacity(55);
        seededRoom.setActive(false);
        seededRoom.setEquipment(Set.of(manualEquipment));
        roomRepository.saveAndFlush(seededRoom);

        // 3) Nouveau démarrage du seed : ne doit rien supprimer ni écraser.
        initializer.run(new DefaultApplicationArguments());

        assertThat(equipmentRepository.count()).isEqualTo(DemoReferenceDataInitializer.DEFAULT_EQUIPMENTS.size() + 1L);
        assertThat(roomRepository.count()).isEqualTo(DemoReferenceDataInitializer.DEFAULT_ROOMS.size() + 1L);

        Room reloadedManual = roomRepository.findWithEquipmentById(manualRoom.getId()).orElseThrow();
        assertThat(reloadedManual.getName()).isEqualTo("FabLab Étudiant");
        assertThat(reloadedManual.getEquipment()).extracting(Equipment::getName).containsExactly("Imprimante 3D");

        Room reloadedSeeded = roomRepository.findWithEquipmentById(seededRoom.getId()).orElseThrow();
        assertThat(reloadedSeeded.getName()).isEqualTo("Salle Lavoisier Rénovée");
        assertThat(reloadedSeeded.getCapacity()).isEqualTo(55);
        assertThat(reloadedSeeded.isActive()).isFalse();
        assertThat(reloadedSeeded.getEquipment()).extracting(Equipment::getName).containsExactly("Imprimante 3D");
    }

    @Test
    void preExistingRoomWithMatchingNaturalKeyIsNotOverwrittenOnFirstSeed() {
        roomRepository.deleteAll();
        equipmentRepository.deleteAll();

        Equipment existingProjector = new Equipment();
        existingProjector.setName("Projecteur");
        existingProjector = equipmentRepository.saveAndFlush(existingProjector);
        UUID projectorId = existingProjector.getId();

        Room preExisting = new Room();
        preExisting.setBuilding("Informatique");
        preExisting.setCode("INFO-101");
        preExisting.setName("Laboratoire Existant Custom");
        preExisting.setCapacity(42);
        preExisting.setActive(false);
        preExisting.setEquipment(Set.of(existingProjector));
        preExisting = roomRepository.saveAndFlush(preExisting);

        initializer.run(new DefaultApplicationArguments());

        // L'équipement existant est réutilisé avec le même UUID, sans doublon.
        assertThat(equipmentRepository.findByName("Projecteur")).isPresent()
                .get().extracting(Equipment::getId).isEqualTo(projectorId);
        assertThat(equipmentRepository.count()).isEqualTo(DemoReferenceDataInitializer.DEFAULT_EQUIPMENTS.size());

        // La salle préexistante n'est pas écrasée ; les 11 autres salles démo sont ajoutées.
        assertThat(roomRepository.count()).isEqualTo(DemoReferenceDataInitializer.DEFAULT_ROOMS.size());
        Room reloaded = roomRepository.findWithEquipmentById(preExisting.getId()).orElseThrow();
        assertThat(reloaded.getName()).isEqualTo("Laboratoire Existant Custom");
        assertThat(reloaded.getCapacity()).isEqualTo(42);
        assertThat(reloaded.isActive()).isFalse();
        assertThat(reloaded.getEquipment()).extracting(Equipment::getName).containsExactly("Projecteur");
    }

    @Test
    void naturalKeyIdempotencePreservesAllManualEditsAndDocumentsBehaviorWhenNaturalKeysChange() {
        // 1) Désactivation manuelle et modification de capacité (mêmes clés naturelles) : zéro doublon.
        Room let101 = roomRepository.findAll().stream()
                .filter(r -> r.getBuilding().equals("Lettres") && r.getCode().equals("LET-101"))
                .findFirst().orElseThrow();
        let101.setActive(false);
        roomRepository.saveAndFlush(let101);

        Room let102 = roomRepository.findAll().stream()
                .filter(r -> r.getBuilding().equals("Lettres") && r.getCode().equals("LET-102"))
                .findFirst().orElseThrow();
        let102.setCapacity(64);
        roomRepository.saveAndFlush(let102);

        // 2) Renommage d'un équipement de démonstration (clé naturelle modifiée).
        Equipment projector = equipmentRepository.findByName("Projecteur").orElseThrow();
        UUID renamedEquipmentId = projector.getId();
        projector.setName("Projecteur 4K");
        equipmentRepository.saveAndFlush(projector);

        // 3) Modification du code d'une salle et changement de bâtiment d'une autre salle.
        Room sci101 = roomRepository.findAll().stream()
                .filter(r -> r.getBuilding().equals("Sciences") && r.getCode().equals("SCI-101"))
                .findFirst().orElseThrow();
        UUID recodedRoomId = sci101.getId();
        sci101.setCode("SCI-101B");
        roomRepository.saveAndFlush(sci101);

        Room sci102 = roomRepository.findAll().stream()
                .filter(r -> r.getBuilding().equals("Sciences") && r.getCode().equals("SCI-102"))
                .findFirst().orElseThrow();
        UUID movedRoomId = sci102.getId();
        sci102.setBuilding("Physique");
        roomRepository.saveAndFlush(sci102);

        // Second démarrage : aucune modification existante n'est écrasée ; les 3 clés naturelles
        // d'origine devenues absentes sont recréées en parallèle sans toucher aux entrées renommées/déplacées.
        initializer.run(new DefaultApplicationArguments());

        // Les salles à clé naturelle inchangée conservent exactement leurs modifications, sans doublon.
        assertThat(roomRepository.findById(let101.getId()).orElseThrow().isActive()).isFalse();
        assertThat(roomRepository.findById(let102.getId()).orElseThrow().getCapacity()).isEqualTo(64);

        // L'équipement renommé reste intact avec son UUID ; la clé d'origine "Projecteur" est recréée.
        assertThat(equipmentRepository.findById(renamedEquipmentId).orElseThrow().getName()).isEqualTo("Projecteur 4K");
        assertThat(equipmentRepository.findByName("Projecteur")).isPresent();
        assertThat(equipmentRepository.count()).isEqualTo(DemoReferenceDataInitializer.DEFAULT_EQUIPMENTS.size() + 1L);

        // Les salles recodée / déplacée restent intactes ; les clés d'origine sont recréées.
        Room reloadedRecoded = roomRepository.findById(recodedRoomId).orElseThrow();
        assertThat(reloadedRecoded.getBuilding()).isEqualTo("Sciences");
        assertThat(reloadedRecoded.getCode()).isEqualTo("SCI-101B");

        Room reloadedMoved = roomRepository.findById(movedRoomId).orElseThrow();
        assertThat(reloadedMoved.getBuilding()).isEqualTo("Physique");
        assertThat(reloadedMoved.getCode()).isEqualTo("SCI-102");

        assertThat(roomRepository.existsByBuildingAndCode("Sciences", "SCI-101")).isTrue();
        assertThat(roomRepository.existsByBuildingAndCode("Sciences", "SCI-102")).isTrue();
        assertThat(roomRepository.count()).isEqualTo(DemoReferenceDataInitializer.DEFAULT_ROOMS.size() + 2L);
    }

    @Test
    void seededRoomsAndEquipmentsAreFullyCompatibleWithCatalogueSearchAvailabilityAndAdminEndpoints() throws Exception {
        String studentAuth = loginBearer("student.demo@smartcampus.test", "DemoStudent123!");
        String adminAuth = loginBearer("admin.demo@smartcampus.test", "DemoAdmin123!");

        // Catalogue utilisateur : 10 salles actives uniquement, triées building ASC, code ASC.
        String catalogueBody = mvc.perform(get("/api/rooms").header("Authorization", studentAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(10))
                .andExpect(jsonPath("$[0].building").value("Administration"))
                .andExpect(jsonPath("$[0].code").value("ADM-101"))
                .andExpect(jsonPath("$[9].building").value("Sciences"))
                .andExpect(jsonPath("$[9].code").value("SCI-301"))
                .andReturn().getResponse().getContentAsString();
        assertThat(catalogueBody).doesNotContain("ADM-201").doesNotContain("INFO-201");

        // Filtrage combiné : bâtiment Informatique + équipement Ordinateurs + minCapacity=25 -> INFO-102 uniquement.
        UUID computersId = equipmentRepository.findByName("Ordinateurs").orElseThrow().getId();
        mvc.perform(get("/api/rooms")
                        .header("Authorization", studentAuth)
                        .param("building", "Informatique")
                        .param("minCapacity", "25")
                        .param("equipmentId", computersId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].code").value("INFO-102"))
                .andExpect(jsonPath("$[0].equipment.length()").value(5));

        // Filtrage par nom : Amphithéâtre -> 2 amphithéâtres actifs.
        mvc.perform(get("/api/rooms")
                        .header("Authorization", studentAuth)
                        .param("name", "Amphithéâtre"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        // Consultation admin : 12 salles totales, 2 inactives.
        mvc.perform(get("/api/admin/rooms").header("Authorization", adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(12));

        String inactiveAdminBody = mvc.perform(get("/api/admin/rooms")
                        .header("Authorization", adminAuth)
                        .param("active", "false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].code").value("ADM-201"))
                .andExpect(jsonPath("$[1].code").value("INFO-201"))
                .andReturn().getResponse().getContentAsString();

        String activeRoomId = JsonPath.read(catalogueBody, "$[0].id");
        String inactiveRoomId = JsonPath.read(inactiveAdminBody, "$[0].id");
        Instant futureSlot = Instant.now().plus(10, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);

        mvc.perform(get("/api/rooms/{id}/availability", activeRoomId)
                        .header("Authorization", studentAuth)
                        .param("startAt", futureSlot.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.status").value("AVAILABLE"));

        mvc.perform(get("/api/rooms/{id}/availability", inactiveRoomId)
                        .header("Authorization", studentAuth)
                        .param("startAt", futureSlot.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.status").value("UNAVAILABLE"));
    }

    private String loginBearer(String email, String password) throws Exception {
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"%s\",\"password\":\"%s\"}".formatted(email, password)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return "Bearer " + JsonPath.<String>read(body, "$.token");
    }
}
