import { describe, expect, it, vi } from "vitest";
import { buildRoomFullPayload } from "@/lib/admin-api";
import { ApiBoundaryError } from "@/lib/api-boundary";
import { SmartCampusAuthClient } from "@/lib/auth-client";
import type {
  AdminReservationResponse,
  EquipmentSummary,
  ReservationResponse,
  RoomResponse,
  UserResponse,
} from "@/types/contracts";
import { SPRING_BOOT_ENDPOINTS } from "@/types/contracts";

const ADMIN: UserResponse = {
  id: "11111111-1111-4111-8111-111111111111",
  email: "admin.demo@smartcampus.test",
  fullName: "Administrateur Démo",
  role: "ADMIN",
  active: true,
  createdAt: "2027-01-01T08:00:00Z",
};

const ROOM: RoomResponse = {
  id: "a07d627e-b812-4d24-868a-974d8ee6dbbf",
  code: "SCI-101",
  name: "Amphithéâtre A",
  building: "Sciences",
  capacity: 120,
  active: true,
  equipmentIds: ["22222222-2222-4222-8222-222222222222"],
  equipments: [{ id: "22222222-2222-4222-8222-222222222222", name: "Projecteur" }],
};

const EQUIPMENT: EquipmentSummary = ROOM.equipments[0]!;

const RESERVATION: ReservationResponse = {
  id: "33333333-3333-4333-8333-333333333333",
  roomId: ROOM.id,
  roomCode: ROOM.code,
  roomName: ROOM.name,
  roomBuilding: ROOM.building,
  userId: ADMIN.id,
  startAt: "2027-01-10T08:00:00Z",
  endAt: "2027-01-10T10:00:00Z",
  status: "CONFIRMED",
  displayStatus: "CONFIRMED",
  createdAt: "2027-01-01T08:00:00Z",
  cancelledAt: null,
  revokedAt: null,
  revokedBy: null,
  revocationReason: null,
};

const ADMIN_RESERVATION: AdminReservationResponse = {
  ...RESERVATION,
  userFullName: ADMIN.fullName,
  userEmail: ADMIN.email,
};

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

describe("contrats des endpoints restants", () => {
  it("référence les 32 endpoints Spring Boot, dont les 6 routes historiques/unitaires", () => {
    expect(Object.keys(SPRING_BOOT_ENDPOINTS)).toHaveLength(32);
    expect(SPRING_BOOT_ENDPOINTS.legacyCreateRoom).toBe("POST /api/rooms");
    expect(SPRING_BOOT_ENDPOINTS.legacyUpdateRoom).toBe("PUT /api/rooms/{id}");
    expect(SPRING_BOOT_ENDPOINTS.deleteRoom).toBe("DELETE /api/rooms/{id}");
    expect(SPRING_BOOT_ENDPOINTS.equipmentDetail).toBe("GET /api/equipment/{id}");
    expect(SPRING_BOOT_ENDPOINTS.allReservations).toBe("GET /api/reservations");
    expect(SPRING_BOOT_ENDPOINTS.reservationDetail).toBe("GET /api/reservations/{id}");
  });

  it("construit un corps complet strict RoomRequest pour les routes historiques", () => {
    const payload = buildRoomFullPayload({
      code: "  SCI-101  ",
      name: "  Amphithéâtre A  ",
      building: "  Sciences  ",
      capacity: 120,
      equipmentIds: [EQUIPMENT.id, EQUIPMENT.id],
    });
    expect(payload).toEqual({
      code: "SCI-101",
      name: "Amphithéâtre A",
      building: "Sciences",
      capacity: 120,
      active: true,
      equipmentIds: [EQUIPMENT.id],
    });
    expect(payload).not.toHaveProperty("is_active");

    const emptyEquipment = buildRoomFullPayload({
      code: "TST-1",
      name: "Salle test",
      building: "Test",
      capacity: 1,
      active: false,
      equipmentIds: [],
    });
    expect(emptyEquipment.equipmentIds).toEqual([]);
    expect(emptyEquipment.active).toBe(false);

    expect(() =>
      buildRoomFullPayload({
        code: "",
        name: "Salle test",
        building: "Test",
        capacity: 1,
        equipmentIds: [],
      })
    ).toThrow(ApiBoundaryError);
  });
});

describe("SmartCampusAuthClient : suppression de salle, routes historiques et GET unitaires", () => {
  it("appelle les 6 endpoints avec les verbes, chemins et payloads stricts attendus", async () => {
    const calls: { method?: string; url: string; body?: unknown; signal?: AbortSignal | null }[] = [];
    const fetchImpl = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : undefined });

      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-remaining",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: ADMIN,
        });
      }
      if (url === "/api/reservations" && method === "GET") {
        return jsonResponse([RESERVATION]);
      }
      if (url === `/api/reservations/${RESERVATION.id}` && method === "GET") {
        return jsonResponse({ ...RESERVATION, status: "CANCELLED", displayStatus: "CANCELLED" });
      }
      if (url === `/api/equipment/${EQUIPMENT.id}` && method === "GET") {
        return jsonResponse({ ...EQUIPMENT, name: "Projecteur 4K" });
      }
      if (url === "/api/rooms" && method === "POST") {
        return jsonResponse(ROOM, 201);
      }
      if (url === `/api/rooms/${ROOM.id}` && method === "PUT") {
        return jsonResponse({ ...ROOM, name: "Amphithéâtre A rénové" });
      }
      if (url === `/api/rooms/${ROOM.id}` && method === "DELETE") {
        return new Response(null, { status: 204 });
      }
      return jsonResponse({ status: 404, message: "Introuvable" }, 404);
    });

    const client = new SmartCampusAuthClient({ protocol: "opaque", fetchImpl });
    await client.login({ email: ADMIN.email, password: "SyntheticPassword1!" });

    const createBody = {
      code: ROOM.code,
      name: ROOM.name,
      building: ROOM.building,
      capacity: ROOM.capacity,
      active: true,
      equipmentIds: ROOM.equipmentIds,
    };

    expect(await client.fetchAllReservations()).toEqual([RESERVATION]);
    expect(await client.fetchReservationById(RESERVATION.id)).toEqual({
      ...RESERVATION,
      status: "CANCELLED",
      displayStatus: "CANCELLED",
    });
    expect(await client.fetchEquipmentById(EQUIPMENT.id)).toEqual({
      ...EQUIPMENT,
      name: "Projecteur 4K",
    });
    expect(await client.createRoom(createBody)).toEqual(ROOM);
    expect(await client.updateRoom(ROOM.id, { ...createBody, name: "Amphithéâtre A rénové" })).toEqual({
      ...ROOM,
      name: "Amphithéâtre A rénové",
    });
    await client.deleteRoom(ROOM.id);

    expect(calls.map((c) => `${c.method} ${c.url}`)).toEqual([
      "POST /api/auth/login",
      "GET /api/reservations",
      `GET /api/reservations/${RESERVATION.id}`,
      `GET /api/equipment/${EQUIPMENT.id}`,
      "POST /api/rooms",
      `PUT /api/rooms/${ROOM.id}`,
      `DELETE /api/rooms/${ROOM.id}`,
    ]);
    // Les corps POST/PUT historiques sont complets et n'emploient jamais is_active
    expect(calls[4]?.body).toEqual(createBody);
    expect(calls[5]?.body).toEqual({ ...createBody, name: "Amphithéâtre A rénové" });
    expect(calls[4]?.body).not.toHaveProperty("is_active");
    expect(calls[5]?.body).not.toHaveProperty("is_active");
  });

  it("mappe les erreurs 401/403/404/409 et propage AbortSignal", async () => {
    let mode: "ok" | "conflict" | "missing" | "forbidden" = "ok";
    const fetchImpl = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-errors",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: ADMIN,
        });
      }
      if (init?.signal?.aborted) {
        throw new DOMException("Aborted", "AbortError");
      }
      if (mode === "conflict" && method === "DELETE") {
        return jsonResponse(
          { status: 409, message: "Cette salle est encore référencée par une réservation." },
          409
        );
      }
      if (mode === "missing") {
        return jsonResponse({ status: 404, message: "Ressource introuvable." }, 404);
      }
      if (mode === "forbidden") {
        return jsonResponse(
          { status: 403, message: "Accès refusé : seul un administrateur peut supprimer une salle." },
          403
        );
      }
      if (url === "/api/admin/rooms") {
        return jsonResponse([ROOM]);
      }
      return jsonResponse(ADMIN_RESERVATION, 200);
    });

    const client = new SmartCampusAuthClient({ protocol: "opaque", fetchImpl });
    await client.login({ email: ADMIN.email, password: "SyntheticPassword1!" });

    mode = "conflict";
    await expect(client.deleteRoom(ROOM.id)).rejects.toMatchObject({
      status: 409,
      code: "CONFLICT",
      message: "Cette salle est encore référencée par une réservation.",
    });

    mode = "missing";
    await expect(client.fetchEquipmentById(EQUIPMENT.id)).rejects.toMatchObject({
      status: 404,
      code: "NOT_FOUND",
    });
    await expect(client.fetchReservationById(RESERVATION.id)).rejects.toMatchObject({
      status: 404,
      code: "NOT_FOUND",
    });
    await expect(
      client.updateRoom(ROOM.id, {
        code: ROOM.code,
        name: ROOM.name,
        building: ROOM.building,
        capacity: ROOM.capacity,
        equipmentIds: [],
      })
    ).rejects.toMatchObject({ status: 404, code: "NOT_FOUND" });

    mode = "forbidden";
    await expect(client.deleteRoom(ROOM.id)).rejects.toMatchObject({
      status: 403,
      code: "FORBIDDEN",
    });
    await expect(client.fetchAllReservations()).rejects.toBeInstanceOf(ApiBoundaryError);

    mode = "ok";
    const controller = new AbortController();
    controller.abort();
    await expect(client.fetchReservationById(RESERVATION.id, controller.signal)).rejects.toMatchObject({
      name: "AbortError",
    });
    await expect(client.deleteRoom(ROOM.id, controller.signal)).rejects.toMatchObject({
      name: "AbortError",
    });
  });
});
