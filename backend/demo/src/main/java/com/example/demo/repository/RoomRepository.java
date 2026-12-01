package com.example.demo.repository;

import com.example.demo.entity.Room;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RoomRepository extends JpaRepository<Room, UUID> {

    @EntityGraph(attributePaths = "equipment")
    List<Room> findAllByActiveTrueOrderByBuildingAscCodeAsc();

    boolean existsByEquipment_Id(UUID equipmentId);

    boolean existsByBuildingAndCode(String building, String code);

    boolean existsByBuildingAndCodeAndIdNot(String building, String code, UUID id);
}
