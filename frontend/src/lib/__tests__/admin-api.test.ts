import { describe, expect, it, vi } from "vitest";
import {
  buildAdminReservationsQueryParams,
  buildAdminRoomsQueryParams,
  buildEquipmentPayload,
  buildRevokePayload,
  buildRoomCreatePayload,
  buildRoomPatchPayload,
  MAX_REVOKE_REASON_LENGTH,
  mergeRevokedReservationIntoAdminList,
} from "@/lib/admin-api";
import { ApiBoundaryError } from "@/lib/api-boundary";
import { SmartCampusAuthClient } from "@/lib/auth-client";
import type { AdminReservationResponse, ReservationResponse, RoomResponse } from "@/types/contracts";

const EQ_1 = "11111111-1111-4111-8111-111111111111";
const EQ_2 = "22222222-2222-4222-8222-222222222222";
const ROOM_1 = "33333333-3333-4333-8333-333333333333";
const USER_1 = "44444444-4444-4444-8444-444444444444";
const RES_1 = "55555555-5555-4555-8555-555555555555";

const BASE_ROOM: RoomResponse = {
  id: ROOM_1,
  code: "SCI-101",
  name: "Salle Lavoisier",
  building: "Sciences",
  capacity: 40,
  active: true,
  equipmentIds: [EQ_1],
  equipments: [{ id: EQ_1, name: "Projecteur" }],
};

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

describe("admin-api : contrats stricts salles, réservations et équipements (UI-05)", () => {
  it("construit les query params GET /api/admin/rooms et GET /api/admin/reservations et rejette from >= to", () => {
    expect(
      buildAdminRoomsQueryParams({ active: "INACTIVE", name: "  Lavoisier ", building: "Sciences" }).toString()
    ).toBe("active=false&name=Lavoisier&building=Sciences");
    expect(buildAdminRoomsQueryParams({ active: "ALL", name: "", building: "" }).toString()).toBe("");

    const resParams = buildAdminReservationsQueryParams({
      roomId: ROOM_1,
      userId: USER_1,
      status: "CONFIRMED",
      displayStatus: "CONFIRMED",
      fromDate: "2027-06-01",
      fromTime: "08:00",
      toDate: "2027-06-30",
      toTime: "18:00",
      timezoneOffset: "+01:00",
    });
    expect(resParams.get("roomId")).toBe(ROOM_1);
    expect(resParams.get("userId")).toBe(USER_1);
    expect(resParams.get("status")).toBe("CONFIRMED");
    expect(resParams.get("displayStatus")).toBe("CONFIRMED");
    expect(resParams.get("from")).toBe("2027-06-01T08:00:00+01:00");
    expect(resParams.get("to")).toBe("2027-06-30T18:00:00+01:00");

    expect(() =>
      buildAdminReservationsQueryParams({
        fromDate: "2027-06-10",
        fromTime: "10:00",
        toDate: "2027-06-10",
        toTime: "10:00",
        timezoneOffset: "Z",
      })
    ).toThrow(ApiBoundaryError);
  });

  it("construit POST /api/admin/rooms (equipmentIds obligatoire, active) et PATCH minimal (sans null ni is_active)", () => {
    const createPayload = buildRoomCreatePayload({
      code: " SCI-401 ",
      name: " Salle Curie ",
      building: " Sciences ",
      capacity: "28",
      active: true,
      equipmentIds: [],
    });
    expect(createPayload).toEqual({
      code: "SCI-401",
      name: "Salle Curie",
      building: "Sciences",
      capacity: 28,
      active: true,
      equipmentIds: [],
    });
    expect("is_active" in createPayload).toBe(false);

    // Aucun changement -> null (pas d'appel PATCH inutile)
    expect(
      buildRoomPatchPayload(BASE_ROOM, {
        code: "SCI-101",
        name: "Salle Lavoisier",
        building: "Sciences",
        capacity: "40",
        active: true,
        equipmentIds: [EQ_1],
      })
    ).toBeNull();

    // Modification partielle uniquement sur capacity et suppression des équipements -> { capacity, equipmentIds: [] }
    const minimalPatch = buildRoomPatchPayload(BASE_ROOM, {
      code: "SCI-101",
      name: "Salle Lavoisier",
      building: "Sciences",
      capacity: "50",
      active: true,
      equipmentIds: [],
    });
    expect(minimalPatch).toEqual({
      capacity: 50,
      equipmentIds: [],
    });
    expect(Object.keys(minimalPatch!)).toEqual(["capacity", "equipmentIds"]);
    expect("is_active" in minimalPatch!).toBe(false);
  });

  it("valide le motif de révocation (<= 1000 chars) et fusionne ReservationResponse en préservant le titulaire", () => {
    expect(buildRevokePayload("   ")).toEqual({});
    expect(buildRevokePayload(" Maintenance ")).toEqual({ reason: "Maintenance" });
    expect(() => buildRevokePayload("a".repeat(MAX_REVOKE_REASON_LENGTH + 1))).toThrow(
      ApiBoundaryError
    );
    expect(buildEquipmentPayload("  Visioconférence  ")).toEqual({ name: "Visioconférence" });

    const adminList: AdminReservationResponse[] = [
      {
        id: RES_1,
        roomId: ROOM_1,
        roomCode: "SCI-101",
        roomName: "Salle Lavoisier",
        roomBuilding: "Sciences",
        userId: USER_1,
        userFullName: "Alice Martin",
        userEmail: "alice@smartcampus.test",
        startAt: "2027-06-08T08:00:00Z",
        endAt: "2027-06-15T08:00:00Z",
        status: "CONFIRMED",
        displayStatus: "CONFIRMED",
        createdAt: "2027-01-04T08:00:00Z",
        cancelledAt: null,
        revokedAt: null,
        revokedBy: null,
        revocationReason: null,
      },
    ];
    const revokeResponse: ReservationResponse = {
      id: RES_1,
      roomId: ROOM_1,
      roomCode: "SCI-101",
      roomName: "Salle Lavoisier",
      roomBuilding: "Sciences",
      userId: USER_1,
      startAt: "2027-06-08T08:00:00Z",
      endAt: "2027-06-15T08:00:00Z",
      status: "REVOKED",
      displayStatus: "REVOKED",
      createdAt: "2027-01-04T08:00:00Z",
      cancelledAt: null,
      revokedBy: "99999999-9999-4999-8999-999999999999",
      revokedAt: "2027-01-05T10:00:00Z",
      revocationReason: "Travaux",
    };

    const merged = mergeRevokedReservationIntoAdminList(adminList, revokeResponse);
    expect(merged[0]!.status).toBe("REVOKED");
    expect(merged[0]!.revocationReason).toBe("Travaux");
    // Les champs spécifiques au DTO admin sont préservés
    expect(merged[0]!.userFullName).toBe("Alice Martin");
    expect(merged[0]!.userEmail).toBe("alice@smartcampus.test");
  });

  it("SmartCampusAuthClient ne rejoue jamais les mutations admin/équipements après HTTP 401 en mode JWT", async () => {
    let patchCalls = 0;
    let deleteCalls = 0;
    let refreshCalls = 0;

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/auth/csrf")) {
        return jsonResponse({ headerName: "X-XSRF-TOKEN", parameterName: "_csrf", token: "csrf" });
      }
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "jwt-admin-tok",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: {
            id: USER_1,
            email: "admin@smartcampus.test",
            fullName: "Admin",
            role: "ADMIN",
            active: true,
            createdAt: "2027-01-01T08:00:00Z",
          },
        });
      }
      if (url.endsWith("/api/auth/refresh")) {
        refreshCalls += 1;
        return jsonResponse({ status: 401 }, 401);
      }
      if (url.includes("/api/admin/rooms/") && method === "PATCH") {
        patchCalls += 1;
        return jsonResponse({ status: 401, message: "Expiré" }, 401);
      }
      if (url.includes("/api/equipment/") && method === "DELETE") {
        deleteCalls += 1;
        return jsonResponse({ status: 401, message: "Expiré" }, 401);
      }
      return jsonResponse({}, 404);
    });

    const client = new SmartCampusAuthClient({
      protocol: "jwt",
      fetchImpl: fetchMock,
      now: () => Date.parse("2027-01-04T08:00:00Z"),
    });
    await client.login({ email: "admin@smartcampus.test", password: "SyntheticPassword1!" });

    await expect(client.patchAdminRoom(ROOM_1, { active: false })).rejects.toMatchObject({
      status: 401,
      code: "SESSION_EXPIRED",
    });
    expect(patchCalls).toBe(1);
    expect(refreshCalls).toBe(0);

    await client.login({ email: "admin@smartcampus.test", password: "SyntheticPassword1!" });
    await expect(client.deleteEquipment(EQ_2)).rejects.toMatchObject({
      status: 401,
      code: "SESSION_EXPIRED",
    });
    expect(deleteCalls).toBe(1);
    expect(refreshCalls).toBe(0);
  });
});
