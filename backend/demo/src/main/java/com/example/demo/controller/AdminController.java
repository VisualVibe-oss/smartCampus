package com.example.demo.controller;

import com.example.demo.dto.AdminReservationResponse;
import com.example.demo.dto.AdminReservationSearchCriteria;
import com.example.demo.dto.AdminRoomSearchCriteria;
import com.example.demo.dto.ReservationDisplayStatus;
import com.example.demo.dto.ReservationResponse;
import com.example.demo.dto.ReservationRevokeRequest;
import com.example.demo.dto.RoomPatchRequest;
import com.example.demo.dto.RoomRequest;
import com.example.demo.dto.RoomResponse;
import com.example.demo.dto.UserResponse;
import com.example.demo.entity.ReservationStatus;
import com.example.demo.entity.User;
import com.example.demo.service.ReservationService;
import com.example.demo.service.RoomService;
import com.example.demo.service.UserService;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final UserService userService;
    private final ReservationService reservationService;
    private final RoomService roomService;

    public AdminController(UserService userService, ReservationService reservationService,
            RoomService roomService) {
        this.userService = userService;
        this.reservationService = reservationService;
        this.roomService = roomService;
    }

    @GetMapping("/users")
    public List<UserResponse> listUsers() {
        return userService.findAll();
    }

    @GetMapping("/rooms")
    public List<RoomResponse> listRooms(
            @RequestParam(required = false) Boolean active,
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String building) {
        AdminRoomSearchCriteria criteria = AdminRoomSearchCriteria.of(active, name, building);
        return roomService.findAllForAdmin(criteria);
    }

    @PostMapping("/rooms")
    public ResponseEntity<RoomResponse> createRoom(@Valid @RequestBody RoomRequest request) {
        RoomResponse response = roomService.create(request);
        return ResponseEntity.created(URI.create("/api/rooms/" + response.id())).body(response);
    }

    @PatchMapping("/rooms/{id}")
    public RoomResponse patchRoom(@PathVariable UUID id, @Valid @RequestBody RoomPatchRequest request) {
        return roomService.patch(id, request);
    }

    @GetMapping("/reservations")
    public List<AdminReservationResponse> listReservations(
            @RequestParam(required = false) UUID roomId,
            @RequestParam(required = false) UUID userId,
            @RequestParam(required = false) ReservationStatus status,
            @RequestParam(required = false) ReservationDisplayStatus displayStatus,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @AuthenticationPrincipal User currentUser) {
        AdminReservationSearchCriteria criteria = AdminReservationSearchCriteria.of(
                roomId, userId, status, displayStatus, from, to);
        return reservationService.findAllForAdmin(criteria, currentUser);
    }

    @PatchMapping("/reservations/{id}/revoke")
    public ReservationResponse revokeReservation(
            @PathVariable UUID id,
            @Valid @RequestBody(required = false) ReservationRevokeRequest request,
            @AuthenticationPrincipal User currentUser) {
        return reservationService.revoke(id, request, currentUser);
    }
}
