package com.example.demo.controller;

import com.example.demo.dto.ReservationResponse;
import com.example.demo.dto.ReservationRevokeRequest;
import com.example.demo.dto.UserResponse;
import com.example.demo.entity.User;
import com.example.demo.service.ReservationService;
import com.example.demo.service.UserService;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final UserService userService;
    private final ReservationService reservationService;

    public AdminController(UserService userService, ReservationService reservationService) {
        this.userService = userService;
        this.reservationService = reservationService;
    }

    @GetMapping("/users")
    public List<UserResponse> listUsers() {
        return userService.findAll();
    }

    @PatchMapping("/reservations/{id}/revoke")
    public ReservationResponse revokeReservation(
            @PathVariable UUID id,
            @Valid @RequestBody(required = false) ReservationRevokeRequest request,
            @AuthenticationPrincipal User currentUser) {
        return reservationService.revoke(id, request, currentUser);
    }
}
