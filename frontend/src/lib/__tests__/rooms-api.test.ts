import { describe, expect, it, vi } from "vitest";
import { SmartCampusAuthClient } from "@/lib/auth-client";
import {
  buildAvailabilityStartAtIso,
  buildRoomSearchQueryParams,
  buildSafeRoomsReturnHref,
  parseRoomAvailability,
  parseRoomCatalogueList,
  parseRoomDetail,
  validateAvailabilityStartInput,
  validateRoomSearchFilters,
} from "@/lib/rooms-api";

const SAMPLE_UUID = "11111111-1111-4111-8111-111111111111";
const SAMPLE_ROOM_ID = "22222222-2222-4222-8222-222222222222";

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

describe("Validation & normalisation rooms-api (SC-82, SC-85, SC-89)", () => {
  it("valide les filtres selon RoomSearchCriteria et n'inclut que les critères renseignés", () => {
    expect(
      validateRoomSearchFilters({
        name: "  Lavoisier  ",
        building: "Sciences",
        minCapacity: "30",
        equipmentId: SAMPLE_UUID,
      })
    ).toEqual({});

    const bad = validateRoomSearchFilters({
      name: "a".repeat(121),
      building: "b".repeat(121),
      minCapacity: "0",
      equipmentId: "not-a-uuid",
    });
    expect(bad.name).toContain("120");
    expect(bad.building).toContain("120");
    expect(bad.minCapacity).toBeDefined();
    expect(bad.equipmentId).toBeDefined();

    const params = buildRoomSearchQueryParams({
      name: "  Lavoisier  ",
      building: "",
      minCapacity: "040",
      equipmentId: SAMPLE_UUID,
    });
    expect(params.toString()).toBe(`name=Lavoisier&minCapacity=40&equipmentId=${SAMPLE_UUID}`);
  });

  it("normalise le champ liste equipment et le champ fiche equipments/equipmentIds", () => {
    const catalogue = parseRoomCatalogueList([
      {
        id: SAMPLE_ROOM_ID,
        code: "SCI-101",
        name: "Salle Lavoisier",
        building: "Sciences",
        capacity: 40,
        equipment: [{ id: SAMPLE_UUID, name: "Projecteur" }],
      },
    ]);
    expect(catalogue[0]!.equipment[0]!.name).toBe("Projecteur");

    const detail = parseRoomDetail({
      id: SAMPLE_ROOM_ID,
      code: "SCI-101",
      name: "Salle Lavoisier",
      building: "Sciences",
      capacity: 40,
      active: true,
      equipmentIds: [SAMPLE_UUID],
      equipments: [{ id: SAMPLE_UUID, name: "Projecteur" }],
    });
    expect(detail.active).toBe(true);
    expect(detail.equipments[0]!.name).toBe("Projecteur");
    expect(detail.equipmentIds).toEqual([SAMPLE_UUID]);
  });

  it("construit toujours un instant ISO 8601 avec fuseau explicite et rejette les dates passées ou invalides", () => {
    expect(buildAvailabilityStartAtIso("2027-06-08", "08:00", "Z")).toBe("2027-06-08T08:00:00Z");
    expect(buildAvailabilityStartAtIso("2027-06-08", "09:00", "+01:00")).toBe(
      "2027-06-08T09:00:00+01:00"
    );
    // Date calendaire impossible ou fuseau absent -> rejeté
    expect(buildAvailabilityStartAtIso("2027-02-31", "09:00", "Z")).toBeNull();
    expect(buildAvailabilityStartAtIso("2027-06-08", "09:00", "")).toBeNull();

    const now = new Date("2027-01-04T08:00:00Z");
    const past = validateAvailabilityStartInput("2027-01-03", "08:00", "Z", now);
    expect(past.iso).toBeNull();
    expect(past.error).toContain("futur");

    const future = validateAvailabilityStartInput("2027-01-05", "09:00", "+01:00", now);
    expect(future.error).toBeNull();
    expect(future.iso).toBe("2027-01-05T09:00:00+01:00");
  });

  it("sécurise le lien de retour vers /rooms en préservant uniquement les filtres valides", () => {
    expect(
      buildSafeRoomsReturnHref(`building=Sciences&minCapacity=30&equipmentId=${SAMPLE_UUID}`)
    ).toBe(`/rooms?building=Sciences&minCapacity=30&equipmentId=${SAMPLE_UUID}`);
    expect(buildSafeRoomsReturnHref("equipmentId=invalid-uuid")).toBe("/rooms");
    expect(buildSafeRoomsReturnHref("https://evil.example")).toBe("/rooms");
  });

  it("parse les trois statuts de disponibilité AVAILABLE, OCCUPIED et UNAVAILABLE", () => {
    for (const status of ["AVAILABLE", "OCCUPIED", "UNAVAILABLE"] as const) {
      const parsed = parseRoomAvailability({
        roomId: SAMPLE_ROOM_ID,
        startAt: "2027-06-01T08:00:00Z",
        endAt: "2027-06-08T08:00:00Z",
        available: status === "AVAILABLE",
        status,
      });
      expect(parsed.status).toBe(status);
    }
  });
});

describe("SmartCampusAuthClient — endpoints salles & disponibilité", () => {
  it("encode proprement les paramètres GET /api/rooms et GET /api/rooms/{id}/availability?startAt=...", async () => {
    const requestedUrls: string[] = [];
    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      requestedUrls.push(url);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "opaque-rooms-token",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: {
            id: "u1",
            email: "student.demo@smartcampus.test",
            fullName: "Étudiant Démo",
            role: "STUDENT",
            active: true,
            createdAt: "2027-01-01T00:00:00Z",
          },
        });
      }
      if (url.startsWith("/api/rooms?")) {
        return jsonResponse([]);
      }
      if (url.includes("/availability?")) {
        return jsonResponse({
          roomId: SAMPLE_ROOM_ID,
          startAt: "2027-06-08T08:00:00Z",
          endAt: "2027-06-15T08:00:00Z",
          available: true,
          status: "AVAILABLE",
        });
      }
      return jsonResponse({}, 404);
    });

    const client = new SmartCampusAuthClient({
      protocol: "opaque",
      fetchImpl: fetchMock,
      now: () => Date.parse("2027-01-04T08:00:00Z"),
    });
    await client.login({ email: "student.demo@smartcampus.test", password: "SyntheticPassword1!" });

    await client.fetchCatalogueRooms({
      name: "Lavoisier",
      building: "Sciences",
      minCapacity: "30",
      equipmentId: SAMPLE_UUID,
    });
    expect(requestedUrls.at(-1)).toBe(
      `/api/rooms?name=Lavoisier&building=Sciences&minCapacity=30&equipmentId=${SAMPLE_UUID}`
    );

    const avail = await client.fetchRoomAvailability(SAMPLE_ROOM_ID, "2027-06-08T09:00:00+01:00");
    // +01:00 doit être encodé en %2B01%3A00 pour ne jamais devenir un espace
    expect(requestedUrls.at(-1)).toContain("startAt=2027-06-08T09%3A00%3A00%2B01%3A00");
    expect(avail.status).toBe("AVAILABLE");
  });
});
