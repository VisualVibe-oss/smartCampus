package com.example.demo.controller;

import com.example.demo.dto.RoomAvailabilityResponse;
import com.example.demo.dto.RoomCatalogueResponse;
import com.example.demo.dto.RoomRequest;
import com.example.demo.dto.RoomResponse;
import com.example.demo.dto.RoomSearchCriteria;
import com.example.demo.service.RoomAvailabilityService;
import com.example.demo.service.RoomService;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/rooms")
public class RoomController {
    private final RoomService service;
    private final RoomAvailabilityService availabilityService;

    public RoomController(RoomService service, RoomAvailabilityService availabilityService) {
        this.service = service;
        this.availabilityService = availabilityService;
    }

    @GetMapping
    public List<RoomCatalogueResponse> findCatalogue(
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String building,
            @RequestParam(required = false) Integer minCapacity,
            @RequestParam(required = false) UUID equipmentId) {
        RoomSearchCriteria criteria = RoomSearchCriteria.of(name, building, minCapacity, equipmentId);
        return service.findCatalogue(criteria);
    }

    @GetMapping("/{id}")
    public RoomResponse findById(@PathVariable UUID id) {
        return service.findById(id);
    }

    @GetMapping("/{id}/availability")
    public RoomAvailabilityResponse checkAvailability(
            @PathVariable UUID id,
            @RequestParam(name = "startAt") String startAt) {
        return availabilityService.checkAvailability(id, startAt);
    }

    @PostMapping
    public ResponseEntity<RoomResponse> create(@Valid @RequestBody RoomRequest request) {
        RoomResponse response = service.create(request);
        return ResponseEntity.created(URI.create("/api/rooms/" + response.id())).body(response);
    }

    @PutMapping("/{id}")
    public RoomResponse update(@PathVariable UUID id, @Valid @RequestBody RoomRequest request) {
        return service.update(id, request);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id) {
        service.delete(id);
        return ResponseEntity.noContent().build();
    }
}
