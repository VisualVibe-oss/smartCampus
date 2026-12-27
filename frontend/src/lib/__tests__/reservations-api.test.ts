import { describe, expect, it, vi } from "vitest";
import { ApiBoundaryError } from "@/lib/api-boundary";
import { SmartCampusAuthClient } from "@/lib/auth-client";
import {
  buildReservationCreatePayload,
  classifyReservation,
  computePersonalReservationStats,
  filterPersonalReservations,
  parseReservationList,
  parseReservationResponse,
  resolveEffectiveDisplayStatus,
} from "@/lib/reservations-api";
import type { ReservationResponse } from "@/types/contracts";

const ROOM_ID = "33333333-3333-4333-8333-333333333333";
const USER_ID = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
const RES_ID = "55555555-5555-4555-8555-555555555555";

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

function makeReservation(overrides: Partial<ReservationResponse> = {}): ReservationResponse {
  return {
    id: RES_ID,
    roomId: ROOM_ID,
    roomCode: "SCI-101",
    roomName: "Salle Lavoisier",
    roomBuilding: "Sciences",
    userId: USER_ID,
    startAt: "2027-01-10T08:00:00Z",
    endAt: "2027-01-17T08:00:00Z",
    status: "CONFIRMED",
    displayStatus: "CONFIRMED",
    createdAt: "2027-01-04T08:00:00Z",
    cancelledAt: null,
    revokedBy: null,
    revokedAt: null,
    revocationReason: null,
    ...overrides,
  };
}

describe("reservations-api : contrat strict, statuts dérivés et statistiques (UI-04)", () => {
  it("construit exclusivement { roomId, startAt } et rejette les valeurs invalides", () => {
    const payload = buildReservationCreatePayload(ROOM_ID, "2027-06-08T09:00:00+01:00");
    expect(payload).toEqual({
      roomId: ROOM_ID,
      startAt: "2027-06-08T09:00:00+01:00",
    });
    expect(Object.keys(payload)).toEqual(["roomId", "startAt"]);

    expect(() => buildReservationCreatePayload("not-a-uuid", "2027-06-08T08:00:00Z")).toThrow(
      ApiBoundaryError
    );
    expect(() => buildReservationCreatePayload(ROOM_ID, "2027-06-08T08:00:00")).toThrow(
      ApiBoundaryError
    );
  });

  it("classe les 5 catégories (À venir, En cours, Terminée, Annulée, Révoquée) et calcule les statistiques réelles", () => {
    const now = new Date("2027-01-12T10:00:00Z");
    const ongoing = makeReservation({
      id: "res-ongoing",
      roomCode: "SCI-101",
      startAt: "2027-01-10T08:00:00Z",
      endAt: "2027-01-17T08:00:00Z",
    });
    const upcoming = makeReservation({
      id: "res-upcoming",
      roomCode: "LET-101",
      roomName: "Salle Voltaire",
      roomBuilding: "Lettres",
      startAt: "2027-01-20T08:00:00Z",
      endAt: "2027-01-27T08:00:00Z",
    });
    const completed = makeReservation({
      id: "res-completed",
      roomCode: "ADM-101",
      startAt: "2027-01-01T08:00:00Z",
      endAt: "2027-01-08T08:00:00Z",
      status: "CONFIRMED",
      displayStatus: "CONFIRMED",
    });
    const cancelled = makeReservation({
      id: "res-cancelled",
      roomCode: "INFO-101",
      startAt: "2027-01-18T08:00:00Z",
      endAt: "2027-01-25T08:00:00Z",
      status: "CANCELLED",
      displayStatus: "CANCELLED",
      cancelledAt: "2027-01-11T09:00:00Z",
    });
    const revoked = makeReservation({
      id: "res-revoked",
      roomCode: "SCI-301",
      startAt: "2027-01-22T08:00:00Z",
      endAt: "2027-01-29T08:00:00Z",
      status: "REVOKED",
      displayStatus: "REVOKED",
      revokedAt: "2027-01-11T12:00:00Z",
      revocationReason: "Maintenance électrique",
    });

    expect(classifyReservation(ongoing, now)).toBe("ONGOING");
    expect(classifyReservation(upcoming, now)).toBe("UPCOMING");
    expect(classifyReservation(completed, now)).toBe("COMPLETED");
    expect(resolveEffectiveDisplayStatus(completed, now)).toBe("COMPLETED");
    expect(classifyReservation(cancelled, now)).toBe("CANCELLED");
    expect(classifyReservation(revoked, now)).toBe("REVOKED");

    const all = [upcoming, revoked, ongoing, cancelled, completed];
    const stats = computePersonalReservationStats(all, now);
    expect(stats.total).toBe(5);
    expect(stats.activeConfirmed).toBe(2);
    expect(stats.ongoing).toBe(1);
    expect(stats.upcoming).toBe(1);
    expect(stats.completed).toBe(1);
    expect(stats.cancelled).toBe(1);
    expect(stats.revoked).toBe(1);
    expect(stats.nextReservation?.id).toBe("res-ongoing");
    expect(stats.recentHistory.map((r) => r.id)).toEqual([
      "res-revoked",
      "res-cancelled",
      "res-completed",
    ]);

    const onlyUpcoming = filterPersonalReservations(all, {
      filter: "UPCOMING",
      search: "voltaire",
      sort: "start_asc",
      now,
    });
    expect(onlyUpcoming.map((r) => r.id)).toEqual(["res-upcoming"]);
  });

  it("parse proprement une réponse et une liste de réservations", () => {
    const raw = makeReservation();
    expect(parseReservationResponse(raw).id).toBe(RES_ID);
    expect(parseReservationList([raw])).toHaveLength(1);
    expect(() => parseReservationResponse({ id: "missing-fields" })).toThrow(ApiBoundaryError);
  });
});

describe("SmartCampusAuthClient — endpoints réservations (POST / GET / PATCH)", () => {
  it("envoie strictement { roomId, startAt } sur POST /api/reservations et gère GET /me + PATCH /cancel + 409", async () => {
    const sentBodies: string[] = [];
    let shouldConflict = false;

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "opaque-res-token",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: {
            id: USER_ID,
            email: "student.demo@smartcampus.test",
            fullName: "Étudiant Démo",
            role: "STUDENT",
            active: true,
            createdAt: "2027-01-01T08:00:00Z",
          },
        });
      }
      if (url === "/api/reservations" && method === "POST") {
        sentBodies.push(String(init?.body ?? ""));
        if (shouldConflict) {
          return jsonResponse(
            {
              status: 409,
              error: "Conflict",
              message: "Cette salle est déjà réservée sur une période qui se chevauche.",
            },
            409
          );
        }
        return jsonResponse(makeReservation({ startAt: "2027-06-08T08:00:00Z", endAt: "2027-06-15T08:00:00Z" }), 201);
      }
      if (url === "/api/reservations/me" && method === "GET") {
        return jsonResponse([makeReservation()]);
      }
      if (url === `/api/reservations/${RES_ID}/cancel` && method === "PATCH") {
        return jsonResponse(
          makeReservation({
            status: "CANCELLED",
            displayStatus: "CANCELLED",
            cancelledAt: "2027-01-05T10:00:00Z",
          }),
          200
        );
      }
      return jsonResponse({}, 404);
    });

    const client = new SmartCampusAuthClient({
      protocol: "opaque",
      fetchImpl: fetchMock,
      now: () => Date.parse("2027-01-04T08:00:00Z"),
    });
    await client.login({ email: "student.demo@smartcampus.test", password: "SyntheticPassword1!" });

    const created = await client.createReservation({
      roomId: ROOM_ID,
      startAt: "2027-06-08T08:00:00Z",
    });
    expect(created.status).toBe("CONFIRMED");
    expect(JSON.parse(sentBodies[0]!)).toEqual({
      roomId: ROOM_ID,
      startAt: "2027-06-08T08:00:00Z",
    });
    expect(sentBodies[0]).not.toContain("userId");
    expect(sentBodies[0]).not.toContain("endAt");
    expect(sentBodies[0]).not.toContain("status");

    const mine = await client.fetchMyReservations();
    expect(mine).toHaveLength(1);

    const cancelled = await client.cancelReservation(RES_ID);
    expect(cancelled.status).toBe("CANCELLED");
    expect(cancelled.cancelledAt).toBe("2027-01-05T10:00:00Z");

    shouldConflict = true;
    await expect(
      client.createReservation({ roomId: ROOM_ID, startAt: "2027-06-08T08:00:00Z" })
    ).rejects.toMatchObject({ status: 409, code: "CONFLICT" });
  });

  it("ne rejoue jamais POST /api/reservations ni PATCH /cancel après un HTTP 401 en mode JWT", async () => {
    let postCalls = 0;
    let refreshCalls = 0;

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/auth/csrf")) {
        return jsonResponse({
          headerName: "X-XSRF-TOKEN",
          parameterName: "_csrf",
          token: "csrf-tok-1",
        });
      }
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "jwt-access-token",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: {
            id: USER_ID,
            email: "student.demo@smartcampus.test",
            fullName: "Étudiant Démo",
            role: "STUDENT",
            active: true,
            createdAt: "2027-01-01T08:00:00Z",
          },
        });
      }
      if (url.endsWith("/api/auth/refresh")) {
        refreshCalls += 1;
        return jsonResponse({ status: 401 }, 401);
      }
      if (url === "/api/reservations" && method === "POST") {
        postCalls += 1;
        return jsonResponse({ status: 401, message: "Jeton expiré" }, 401);
      }
      return jsonResponse({}, 404);
    });

    const client = new SmartCampusAuthClient({
      protocol: "jwt",
      fetchImpl: fetchMock,
      now: () => Date.parse("2027-01-04T08:00:00Z"),
    });
    await client.login({ email: "student.demo@smartcampus.test", password: "SyntheticPassword1!" });

    await expect(
      client.createReservation({ roomId: ROOM_ID, startAt: "2027-06-08T08:00:00Z" })
    ).rejects.toMatchObject({ status: 401, code: "SESSION_EXPIRED" });

    expect(postCalls).toBe(1);
    expect(refreshCalls).toBe(0);
    expect(client.hasActiveToken()).toBe(false);
  });
});
