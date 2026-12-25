package com.example.demo.dto;

import java.util.List;
import java.util.UUID;

public record RoomCatalogueResponse(UUID id, String code, String name, String building,
        int capacity, List<EquipmentSummary> equipment) {
}
