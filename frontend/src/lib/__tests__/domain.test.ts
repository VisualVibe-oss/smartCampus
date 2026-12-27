import { describe, expect, it } from "vitest";
import { createDemoDataset } from "@/lib/demo-data";
import {
  addReservationDuration,
  canCancelReservation,
  canRevokeReservation,
  computeDisplayStatus,
  formatDateTime,
  resolveReservationEndAt,
  RESERVATION_DURATION_HOURS,
} from "@/lib/format";
import { validateLoginForm, validateRoomEdit } from "@/lib/validation";

const FIXED_NOW = new Date("2027-01-04T08:00:00.000Z");

describe("Règles métier SmartCampus (alignement Spring Boot)", () => {
  it("calcule exactement 168 heures écoulées et privilégie endAt du contrat", () => {
    const start = "2027-01-05T09:00:00.000Z";
    const expectedEnd = "2027-01-12T09:00:00.000Z";
    expect(RESERVATION_DURATION_HOURS).toBe(168);
    expect(addReservationDuration(start)).toBe(expectedEnd);
    expect(resolveReservationEndAt(start, "2027-01-12T09:00:00.000Z")).toBe(expectedEnd);
    expect(resolveReservationEndAt(start, null)).toBe(expectedEnd);
    expect(formatDateTime(start)).toContain("09 h 00");
  });

  it("dérive COMPLETED lorsque status=CONFIRMED et endAt <= now", () => {
    expect(computeDisplayStatus("CONFIRMED", "2027-01-04T08:00:00.000Z", FIXED_NOW)).toBe(
      "COMPLETED"
    );
    expect(computeDisplayStatus("CONFIRMED", "2027-01-04T07:59:59.000Z", FIXED_NOW)).toBe(
      "COMPLETED"
    );
    expect(computeDisplayStatus("CONFIRMED", "2027-01-04T08:00:01.000Z", FIXED_NOW)).toBe(
      "CONFIRMED"
    );
    expect(computeDisplayStatus("CANCELLED", "2027-01-10T08:00:00.000Z", FIXED_NOW)).toBe(
      "CANCELLED"
    );
    expect(computeDisplayStatus("REVOKED", "2027-01-10T08:00:00.000Z", FIXED_NOW)).toBe(
      "REVOKED"
    );
  });

  it("autorise l'annulation uniquement au titulaire sur une réservation CONFIRMED non échue", () => {
    const base = {
      userId: "u-1",
      status: "CONFIRMED" as const,
      endAt: "2027-01-10T08:00:00.000Z",
    };
    expect(canCancelReservation(base, "u-1", FIXED_NOW)).toBe(true);
    expect(canCancelReservation(base, "u-2", FIXED_NOW)).toBe(false);
    expect(
      canCancelReservation({ ...base, endAt: "2027-01-04T08:00:00.000Z" }, "u-1", FIXED_NOW)
    ).toBe(false);
    expect(
      canCancelReservation({ ...base, status: "CANCELLED" }, "u-1", FIXED_NOW)
    ).toBe(false);
  });

  it("autorise la révocation uniquement pour ADMIN sur une réservation CONFIRMED non échue", () => {
    const base = {
      status: "CONFIRMED" as const,
      endAt: "2027-01-10T08:00:00.000Z",
    };
    expect(canRevokeReservation(base, "ADMIN", FIXED_NOW)).toBe(true);
    expect(canRevokeReservation(base, "STUDENT", FIXED_NOW)).toBe(false);
    expect(canRevokeReservation(base, "STAFF", FIXED_NOW)).toBe(false);
    expect(
      canRevokeReservation({ ...base, endAt: "2027-01-04T08:00:00.000Z" }, "ADMIN", FIXED_NOW)
    ).toBe(false);
  });

  it("isole strictement les profils et génère des dates relatives sur 168 h", () => {
    const dataset = createDemoDataset(FIXED_NOW);
    const studentRes = dataset.reservations.filter((r) => r.userId === dataset.users.student.id);
    const staffRes = dataset.reservations.filter((r) => r.userId === dataset.users.staff.id);

    expect(studentRes.length).toBeGreaterThan(0);
    expect(staffRes.length).toBeGreaterThan(0);
    expect(studentRes.some((r) => r.userId === dataset.users.staff.id)).toBe(false);

    for (const res of dataset.reservations) {
      const diffHours = (Date.parse(res.endAt) - Date.parse(res.startAt)) / (60 * 60 * 1000);
      expect(diffHours).toBe(168);
    }
  });

  it("valide le formulaire de connexion et l'unicité (building, code) des salles", () => {
    expect(validateLoginForm({ email: "", password: "" })).toEqual({
      email: "L'adresse e-mail est obligatoire.",
      password: "Le mot de passe est obligatoire.",
    });
    expect(validateLoginForm({ email: "invalide", password: "secret" }).email).toBeDefined();
    expect(
      validateLoginForm({ email: "etudiant.demo@smartcampus.test", password: "secret" })
    ).toEqual({});

    const dataset = createDemoDataset(FIXED_NOW);
    const firstRoom = dataset.rooms[0]!;
    const secondRoom = dataset.rooms[1]!;
    const dupErrors = validateRoomEdit(
      {
        code: secondRoom.code,
        name: firstRoom.name,
        building: secondRoom.building,
        capacity: firstRoom.capacity,
      },
      dataset.rooms,
      firstRoom.id
    );
    expect(dupErrors.code).toContain("utilise déjà ce code");
  });
});
