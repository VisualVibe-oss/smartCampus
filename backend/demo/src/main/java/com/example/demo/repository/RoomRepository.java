package com.example.demo.repository;

import com.example.demo.entity.Room;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RoomRepository extends JpaRepository<Room, UUID>, JpaSpecificationExecutor<Room> {

    @EntityGraph(attributePaths = "equipment")
    List<Room> findAllByActiveTrueOrderByBuildingAscCodeAsc();

    @Override
    @EntityGraph(attributePaths = "equipment")
    List<Room> findAll(Specification<Room> spec, Sort sort);

    @EntityGraph(attributePaths = "equipment")
    Optional<Room> findWithEquipmentById(UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Room r where r.id = :id")
    Optional<Room> findByIdForUpdate(@Param("id") UUID id);

    boolean existsByEquipment_Id(UUID equipmentId);

    boolean existsByBuildingAndCode(String building, String code);

    boolean existsByBuildingAndCodeAndIdNot(String building, String code, UUID id);
}
