package com.example.demo.controller;

import com.example.demo.dto.ReservationCreateRequest;
import com.example.demo.dto.ReservationRequest;
import com.example.demo.dto.ReservationResponse;
import com.example.demo.entity.User;
import com.example.demo.service.ReservationService;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/reservations")
public class ReservationController {
    private final ReservationService service;

    public ReservationController(ReservationService service) {
        this.service = service;
    }

    @GetMapping
    public List<ReservationResponse> findAll(@AuthenticationPrincipal User currentUser) {
        return service.findAll(currentUser);
    }

    @GetMapping("/me")
    public List<ReservationResponse> findMine(@AuthenticationPrincipal User currentUser) {
        return service.findMine(currentUser);
    }

    @GetMapping("/{id}")
    public ReservationResponse findById(@PathVariable UUID id, @AuthenticationPrincipal User currentUser) {
        return service.findById(id, currentUser);
    }

    @PostMapping
    public ResponseEntity<ReservationResponse> create(@Valid @RequestBody ReservationCreateRequest request,
            @AuthenticationPrincipal User currentUser) {
        ReservationResponse response = service.create(request, currentUser);
        return ResponseEntity.created(URI.create("/api/reservations/" + response.id())).body(response);
    }

    @PutMapping("/{id}")
    public ReservationResponse update(@PathVariable UUID id, @Valid @RequestBody ReservationRequest request) {
        return service.update(id, request);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id) {
        service.delete(id);
        return ResponseEntity.noContent().build();
    }
}
