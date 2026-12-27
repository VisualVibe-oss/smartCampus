import { describe, expect, it, vi } from "vitest";
import {
  buildUserCreatePayload,
  buildUserUpdatePayload,
  EMPTY_ADMIN_USER_FORM,
  filterAdminUsers,
  hasAdminUserFormErrors,
  parseUserList,
  parseUserResponse,
  validateAdminUserForm,
} from "@/lib/admin-api";
import { ApiBoundaryError } from "@/lib/api-boundary";
import { SmartCampusAuthClient } from "@/lib/auth-client";
import type { UserResponse } from "@/types/contracts";

const USER_1: UserResponse = {
  id: "11111111-1111-4111-8111-111111111111",
  email: "admin.demo@smartcampus.test",
  fullName: "Administrateur Démo",
  role: "ADMIN",
  active: true,
  createdAt: "2027-01-01T08:00:00Z",
};

const USER_2: UserResponse = {
  id: "22222222-2222-4222-8222-222222222222",
  email: "student.demo@smartcampus.test",
  fullName: "Étudiant Démo",
  role: "STUDENT",
  active: false,
  createdAt: "2027-01-02T08:00:00Z",
};

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

describe("admin-api : contrats stricts utilisateurs", () => {
  it("valide les champs obligatoires, le rôle, l'e-mail et la limite BCrypt en création", () => {
    const emptyErrors = validateAdminUserForm(EMPTY_ADMIN_USER_FORM, "create");
    expect(emptyErrors.email).toBeTruthy();
    expect(emptyErrors.fullName).toBeTruthy();
    expect(emptyErrors.role).toBeTruthy();
    expect(emptyErrors.password).toBeTruthy();
    expect(hasAdminUserFormErrors(emptyErrors)).toBe(true);

    const shortPassword = validateAdminUserForm(
      {
        email: "prenom.nom@universite.ma",
        fullName: "Amina Benali",
        role: "STUDENT",
        password: "Court1!",
        active: true,
      },
      "create"
    );
    expect(shortPassword.password).toContain("8 caractères");
    expect(hasAdminUserFormErrors(shortPassword)).toBe(true);

    const tooLongBytes = validateAdminUserForm(
      {
        email: "prenom.nom@universite.ma",
        fullName: "Amina Benali",
        role: "STUDENT",
        password: "é".repeat(37), // 74 octets UTF-8
        active: true,
      },
      "create"
    );
    expect(tooLongBytes.password).toContain("72 octets UTF-8");

    const invalidEmail = validateAdminUserForm(
      {
        email: "pas-un-email",
        fullName: "Amina Benali",
        role: "ADMIN",
        password: "MotDePasse123!",
        active: true,
      },
      "create"
    );
    expect(invalidEmail.email).toContain("valide");
  });

  it("autorise un mot de passe vide en modification mais valide celui qui est fourni", () => {
    const base = {
      email: "amina.benali@universite.ma",
      fullName: "Amina Benali",
      role: "STAFF" as const,
      password: "",
      active: true,
    };
    expect(validateAdminUserForm(base, "edit")).toEqual({});
    expect(buildUserUpdatePayload(base)).toEqual({
      email: "amina.benali@universite.ma",
      fullName: "Amina Benali",
      role: "STAFF",
      active: true,
    });
    expect(buildUserUpdatePayload(base)).not.toHaveProperty("password");

    const payload = buildUserUpdatePayload({ ...base, password: " NouveauMotDePasse1! " });
    // Le mot de passe n'est jamais trimmé (les espaces font partie du secret)
    expect(payload.password).toBe(" NouveauMotDePasse1! ");
    expect(validateAdminUserForm({ ...base, password: "1234567" }, "edit").password).toBeTruthy();
  });

  it("construit le corps strict de création et rejette un payload invalide", () => {
    expect(
      buildUserCreatePayload({
        email: "  amina.benali@universite.ma  ",
        fullName: "  Amina Benali  ",
        role: "STAFF",
        password: "MotDePasse123!",
        active: false,
      })
    ).toEqual({
      email: "amina.benali@universite.ma",
      fullName: "Amina Benali",
      role: "STAFF",
      password: "MotDePasse123!",
      active: false,
    });
    expect(() => buildUserCreatePayload(EMPTY_ADMIN_USER_FORM)).toThrow(ApiBoundaryError);
  });

  it("parse strictement UserResponse et les listes, puis filtre côté client", () => {
    expect(parseUserResponse(USER_1)).toEqual(USER_1);
    expect(parseUserList([USER_1, USER_2])).toEqual([USER_1, USER_2]);
    expect(() => parseUserResponse({ ...USER_1, role: "SUPERADMIN" })).toThrow(ApiBoundaryError);
    expect(() => parseUserList({})).toThrow(ApiBoundaryError);

    expect(filterAdminUsers([USER_1, USER_2], { search: "", role: "", active: "ALL" })).toEqual([
      USER_1,
      USER_2,
    ]);
    expect(
      filterAdminUsers([USER_1, USER_2], { search: "étudiant", role: "", active: "ALL" })
    ).toEqual([USER_2]);
    expect(
      filterAdminUsers([USER_1, USER_2], { search: "", role: "ADMIN", active: "ACTIVE" })
    ).toEqual([USER_1]);
    expect(
      filterAdminUsers([USER_1, USER_2], { search: "", role: "", active: "INACTIVE" })
    ).toEqual([USER_2]);
  });

  it("brancher les 5 endpoints /api/users dans SmartCampusAuthClient", async () => {
    const calls: { method?: string; url: string; body?: unknown }[] = [];
    const fetchImpl = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : undefined });

      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-users",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: USER_1,
        });
      }
      if (url === "/api/users" && method === "GET") {
        return jsonResponse([USER_1]);
      }
      if (url === `/api/users/${USER_2.id}` && method === "GET") {
        return jsonResponse(USER_2);
      }
      if (url === "/api/users" && method === "POST") {
        return jsonResponse(USER_2, 201);
      }
      if (url === `/api/users/${USER_2.id}` && method === "PUT") {
        return jsonResponse({ ...USER_2, fullName: "Étudiante Démo" });
      }
      if (url === `/api/users/${USER_2.id}` && method === "DELETE") {
        return new Response(null, { status: 204 });
      }
      return jsonResponse({ status: 404, message: "Introuvable" }, 404);
    });

    const client = new SmartCampusAuthClient({ protocol: "opaque", fetchImpl });
    await client.login({ email: USER_1.email, password: "SyntheticPassword1!" });

    expect(await client.fetchUsers()).toEqual([USER_1]);
    expect(await client.fetchUserById(USER_2.id)).toEqual(USER_2);
    expect(
      await client.createUser({
        email: USER_2.email,
        fullName: USER_2.fullName,
        role: "STUDENT",
        password: "MotDePasse123!",
        active: true,
      })
    ).toEqual(USER_2);
    expect(
      await client.updateUser(USER_2.id, {
        email: USER_2.email,
        fullName: "Étudiante Démo",
        role: "STUDENT",
        password: "",
        active: true,
      })
    ).toEqual({ ...USER_2, fullName: "Étudiante Démo" });
    await client.deleteUser(USER_2.id);

    expect(calls.map((c) => `${c.method} ${c.url}`)).toEqual([
      "POST /api/auth/login",
      "GET /api/users",
      `GET /api/users/${USER_2.id}`,
      "POST /api/users",
      `PUT /api/users/${USER_2.id}`,
      `DELETE /api/users/${USER_2.id}`,
    ]);
    expect(calls[3]?.body).not.toHaveProperty("is_active");
    expect(calls[4]?.body).not.toHaveProperty("password");
  });
});
