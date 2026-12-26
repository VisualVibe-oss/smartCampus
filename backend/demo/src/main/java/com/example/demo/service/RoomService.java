package com.example.demo.service;

import com.example.demo.dto.AdminRoomSearchCriteria;
import com.example.demo.dto.EquipmentSummary;
import com.example.demo.dto.RoomCatalogueResponse;
import com.example.demo.dto.RoomPatchRequest;
import com.example.demo.dto.RoomRequest;
import com.example.demo.dto.RoomResponse;
import com.example.demo.dto.RoomSearchCriteria;
import com.example.demo.entity.Equipment;
import com.example.demo.entity.Room;
import com.example.demo.exception.ConflictException;
import com.example.demo.exception.InvalidRequestException;
import com.example.demo.exception.ResourceNotFoundException;
import com.example.demo.repository.EquipmentRepository;
import com.example.demo.repository.ReservationRepository;
import com.example.demo.repository.RoomRepository;
import com.example.demo.repository.RoomSpecifications;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class RoomService {
    private static final Sort CATALOGUE_SORT = Sort.by(
            Sort.Order.asc("building"),
            Sort.Order.asc("code"));
    private static final Sort ADMIN_ROOMS_SORT = Sort.by(
            Sort.Order.asc("building"),
            Sort.Order.asc("code"),
            Sort.Order.asc("id"));
    private static final Comparator<Equipment> EQUIPMENT_ORDER = Comparator
            .comparing(Equipment::getName, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(Equipment::getName)
            .thenComparing(Equipment::getId);

    private final RoomRepository roomRepository;
    private final EquipmentRepository equipmentRepository;
    private final ReservationRepository reservationRepository;

    public RoomService(RoomRepository roomRepository, EquipmentRepository equipmentRepository,
                       ReservationRepository reservationRepository) {
        this.roomRepository = roomRepository;
        this.equipmentRepository = equipmentRepository;
        this.reservationRepository = reservationRepository;
    }

    public List<RoomCatalogueResponse> findCatalogue() {
        return findCatalogue(RoomSearchCriteria.empty());
    }

    public List<RoomCatalogueResponse> findCatalogue(RoomSearchCriteria criteria) {
        return roomRepository.findAll(RoomSpecifications.activeCatalogueMatching(criteria), CATALOGUE_SORT).stream()
                .map(this::toCatalogueResponse)
                .toList();
    }

    public List<RoomResponse> findAllForAdmin(AdminRoomSearchCriteria criteria) {
        return roomRepository.findAll(RoomSpecifications.adminRoomsMatching(criteria), ADMIN_ROOMS_SORT).stream()
                .map(this::toResponse)
                .toList();
    }

    public RoomResponse findById(UUID id) {
        Room room = roomRepository.findWithEquipmentById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Salle introuvable : " + id));
        return toResponse(room);
    }

    @Transactional
    public RoomResponse create(RoomRequest request) {
        Room room = new Room();
        applyRequest(room, request, null);
        return toResponse(roomRepository.saveAndFlush(room));
    }

    @Transactional
    public RoomResponse update(UUID id, RoomRequest request) {
        Room room = findRoomForUpdate(id);
        applyRequest(room, request, id);
        return toResponse(roomRepository.saveAndFlush(room));
    }

    @Transactional
    public RoomResponse patch(UUID id, RoomPatchRequest request) {
        if (request == null || !request.hasAnyField()) {
            throw new InvalidRequestException("Au moins un champ à modifier doit être fourni.");
        }
        // Verrou pessimiste sur la ligne rooms : sérialise la modification/désactivation avec
        // ReservationService.create et prévient les pertes de mises à jour concurrentes.
        Room room = findRoomForUpdate(id);

        String targetCode = request.isCodePresent() ? request.getCode().trim() : room.getCode();
        String targetBuilding = request.isBuildingPresent() ? request.getBuilding().trim() : room.getBuilding();
        boolean identityChanged = !targetCode.equals(room.getCode()) || !targetBuilding.equals(room.getBuilding());
        if (identityChanged && roomRepository.existsByBuildingAndCodeAndIdNot(targetBuilding, targetCode, id)) {
            throw new ConflictException("Une salle utilise déjà ce code dans ce bâtiment.");
        }

        Set<Equipment> resolvedEquipment = request.isEquipmentIdsPresent()
                ? resolveEquipment(request.getEquipmentIds())
                : null;

        if (request.isCodePresent()) {
            room.setCode(targetCode);
        }
        if (request.isNamePresent()) {
            room.setName(request.getName().trim());
        }
        if (request.isBuildingPresent()) {
            room.setBuilding(targetBuilding);
        }
        if (request.isCapacityPresent()) {
            room.setCapacity(request.getCapacity());
        }
        if (request.isActivePresent()) {
            room.setActive(request.getActive());
        }
        if (resolvedEquipment != null) {
            room.getEquipment().clear();
            room.getEquipment().addAll(resolvedEquipment);
        }

        return toResponse(roomRepository.saveAndFlush(room));
    }

    @Transactional
    public void delete(UUID id) {
        Room room = findRoomForUpdate(id);
        if (reservationRepository.existsByRoom_Id(id)) {
            throw new ConflictException("Cette salle est encore référencée par une réservation.");
        }
        roomRepository.delete(room);
        roomRepository.flush();
    }

    private Room findRoomForUpdate(UUID id) {
        return roomRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Salle introuvable : " + id));
    }

    private void applyRequest(Room room, RoomRequest request, UUID currentId) {
        String code = request.code().trim();
        String building = request.building().trim();
        boolean codeTaken = currentId == null
                ? roomRepository.existsByBuildingAndCode(building, code)
                : roomRepository.existsByBuildingAndCodeAndIdNot(building, code, currentId);
        if (codeTaken) {
            throw new ConflictException("Une salle utilise déjà ce code dans ce bâtiment.");
        }
        Set<Equipment> equipment = resolveEquipment(request.equipmentIds());
        room.setCode(code);
        room.setName(request.name().trim());
        room.setBuilding(building);
        room.setCapacity(request.capacity());
        if (request.active() != null) {
            room.setActive(request.active());
        }
        room.getEquipment().clear();
        room.getEquipment().addAll(equipment);
    }

    private Set<Equipment> resolveEquipment(Collection<UUID> equipmentIds) {
        Set<Equipment> equipment = new HashSet<>();
        for (UUID equipmentId : equipmentIds) {
            equipment.add(equipmentRepository.findById(equipmentId)
                    .orElseThrow(() -> new ResourceNotFoundException("Équipement introuvable : " + equipmentId)));
        }
        return equipment;
    }

    private RoomCatalogueResponse toCatalogueResponse(Room room) {
        List<EquipmentSummary> equipment = sortedEquipmentSummaries(room.getEquipment());
        return new RoomCatalogueResponse(room.getId(), room.getCode(), room.getName(), room.getBuilding(),
                room.getCapacity(), equipment);
    }

    static List<EquipmentSummary> sortedEquipmentSummaries(Collection<Equipment> equipment) {
        return equipment.stream()
                .sorted(EQUIPMENT_ORDER)
                .map(item -> new EquipmentSummary(item.getId(), item.getName()))
                .toList();
    }

    private RoomResponse toResponse(Room room) {
        Set<UUID> equipmentIds = new TreeSet<>();
        for (Equipment equipment : room.getEquipment()) {
            equipmentIds.add(equipment.getId());
        }
        List<EquipmentSummary> equipments = sortedEquipmentSummaries(room.getEquipment());
        return new RoomResponse(room.getId(), room.getCode(), room.getName(), room.getBuilding(),
                room.getCapacity(), room.isActive(), equipmentIds, equipments);
    }
}
