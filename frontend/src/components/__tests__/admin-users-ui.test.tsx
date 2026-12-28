import React from "react";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";
import AdminDashboardPage from "@/app/admin/page";
import { SmartCampusProvider } from "@/context/SmartCampusContext";
import { SmartCampusAuthClient } from "@/lib/auth-client";
import type { UserResponse } from "@/types/contracts";

const mockPush = vi.fn();
const mockReplace = vi.fn();

vi.mock("next/navigation", () => ({
  useRouter: () => ({ push: mockPush, replace: mockReplace }),
  usePathname: () => "/admin",
  useSearchParams: () => new URLSearchParams(),
}));

const ADMIN_USER: UserResponse = {
  id: "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
  email: "admin.demo@smartcampus.test",
  fullName: "Administrateur Démo",
  role: "ADMIN",
  active: true,
  createdAt: "2027-01-01T08:00:00Z",
};

const STUDENT_USER: UserResponse = {
  id: "55555555-5555-4555-8555-555555555555",
  email: "student.demo@smartcampus.test",
  fullName: "Étudiant Démo",
  role: "STUDENT",
  active: true,
  createdAt: "2027-01-02T08:00:00Z",
};

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

async function createLoggedInClient(fetchImpl: typeof fetch): Promise<SmartCampusAuthClient> {
  const client = new SmartCampusAuthClient({
    protocol: "opaque",
    fetchImpl,
    now: () => Date.parse("2027-01-04T08:00:00Z"),
  });
  await client.login({ email: ADMIN_USER.email, password: "SyntheticPassword1!" });
  return client;
}

beforeEach(() => {
  mockPush.mockReset();
  mockReplace.mockReset();
});

describe("Administration /admin — Gestion des utilisateurs (CRUD complet)", () => {
  // Ce scénario enchaîne la saisie au clavier, deux conflits 409 et les opérations CRUD.
  const crudTimeoutMs = 15_000;

  it("charge, filtre, crée, modifie et supprime des comptes via /api/users", async () => {
    const user = userEvent.setup();
    const sentBodies: { method: string; url: string; body?: unknown }[] = [];
    let currentUsers: UserResponse[] = [ADMIN_USER, STUDENT_USER];
    let deleteConflictPending = true;

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      const body = init?.body ? JSON.parse(String(init.body)) : undefined;

      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-users-ui",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: ADMIN_USER,
        });
      }
      if (url.startsWith("/api/admin/rooms") || url === "/api/admin/users") {
        return jsonResponse(url === "/api/admin/users" ? currentUsers : []);
      }
      if (url.startsWith("/api/admin/reservations") || url === "/api/equipment") {
        return jsonResponse([]);
      }
      if (url === "/api/users" && method === "GET") {
        return jsonResponse(currentUsers);
      }
      if (url.startsWith("/api/users/") && method === "GET") {
        const id = url.split("/").pop();
        const found = currentUsers.find((item) => item.id === id);
        return found ? jsonResponse(found) : jsonResponse({ status: 404, message: "Introuvable" }, 404);
      }
      if (url === "/api/users" && method === "POST") {
        sentBodies.push({ method, url, body });
        if (String(body.email).toLowerCase() === STUDENT_USER.email) {
          return jsonResponse(
            { status: 409, message: "Cette adresse email est déjà utilisée." },
            409
          );
        }
        const created: UserResponse = {
          id: "66666666-6666-4666-8666-666666666666",
          email: String(body.email),
          fullName: String(body.fullName),
          role: body.role as UserResponse["role"],
          active: Boolean(body.active ?? true),
          createdAt: "2027-01-04T08:00:00Z",
        };
        currentUsers = [...currentUsers, created];
        return jsonResponse(created, 201);
      }
      if (url === `/api/users/${STUDENT_USER.id}` && method === "PUT") {
        sentBodies.push({ method, url, body });
        const updated: UserResponse = {
          ...STUDENT_USER,
          email: String(body.email),
          fullName: String(body.fullName),
          role: body.role as UserResponse["role"],
          active: Boolean(body.active),
        };
        currentUsers = currentUsers.map((item) => (item.id === updated.id ? updated : item));
        return jsonResponse(updated);
      }
      if (url.startsWith("/api/users/") && method === "DELETE") {
        sentBodies.push({ method, url });
        const id = url.split("/").pop();
        if (id === "66666666-6666-4666-8666-666666666666" && deleteConflictPending) {
          deleteConflictPending = false;
          return jsonResponse(
            { status: 409, message: "Cet utilisateur est encore référencé par une réservation." },
            409
          );
        }
        currentUsers = currentUsers.filter((item) => item.id !== id);
        return new Response(null, { status: 204 });
      }
      return jsonResponse({ status: 404, message: "Introuvable" }, 404);
    });

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider
        mode="api"
        authClient={client}
        initialApiUser={ADMIN_USER}
        initialNow={new Date("2027-01-04T08:00:00Z")}
      >
        <AdminDashboardPage />
      </SmartCampusProvider>
    );

    // Attend la fin de la vérification des droits d'administration
    await waitFor(() => {
      expect(screen.getByTestId("admin-tab-rooms")).toBeInTheDocument();
    });

    // Navigation clavier jusqu'à l'onglet Utilisateurs
    await user.click(screen.getByTestId("admin-tab-rooms"));
    await user.keyboard("{End}");
    await waitFor(() => {
      expect(screen.getByTestId("admin-tab-users")).toHaveAttribute("aria-selected", "true");
      expect(screen.getByTestId("admin-user-row-admin.demo@smartcampus.test")).toBeInTheDocument();
      expect(screen.getByTestId("admin-user-row-student.demo@smartcampus.test")).toBeInTheDocument();
    });

    // Protection : pas de suppression de son propre compte
    expect(
      within(screen.getByTestId("admin-user-row-admin.demo@smartcampus.test")).getByRole("button", {
        name: "Supprimer",
      })
    ).toBeDisabled();

    // Filtres côté client : recherche, rôle, état
    await user.type(screen.getByLabelText("Rechercher un compte"), "student");
    expect(screen.getByTestId("admin-users-count")).toHaveTextContent("1 utilisateur affiché");
    expect(screen.queryByTestId("admin-user-row-admin.demo@smartcampus.test")).not.toBeInTheDocument();
    await user.selectOptions(screen.getByLabelText("Rôle"), "ADMIN");
    expect(screen.getByTestId("admin-users-count")).toHaveTextContent("0 utilisateur affiché");
    await user.click(screen.getByRole("button", { name: "Réinitialiser" }));
    expect(screen.getByTestId("admin-users-count")).toHaveTextContent("2 utilisateurs affichés");

    // Création : doublon 409 puis succès
    await user.click(screen.getByTestId("admin-add-user-btn"));
    const createDialog = screen.getByRole("dialog");
    await user.type(within(createDialog).getByLabelText("Nom complet"), "Amina Benali");
    await user.type(
      within(createDialog).getByLabelText("Adresse e-mail"),
      "student.demo@smartcampus.test"
    );
    await user.selectOptions(within(createDialog).getByLabelText("Rôle"), "STAFF");
    await user.type(within(createDialog).getByLabelText(/Mot de passe initial/), "MotDePasse123!");
    await user.click(screen.getByTestId("admin-user-modal-submit"));
    await waitFor(() => {
      expect(screen.getByTestId("admin-user-modal-error")).toHaveTextContent("déjà utilisée");
    });

    const emailInput = within(createDialog).getByLabelText("Adresse e-mail");
    await user.clear(emailInput);
    await user.type(emailInput, "amina.benali@universite.ma");
    await user.click(screen.getByTestId("admin-user-modal-submit"));
    await waitFor(() => {
      expect(screen.getByTestId("admin-feedback")).toHaveTextContent("amina.benali@universite.ma");
      expect(screen.getByTestId("admin-user-row-amina.benali@universite.ma")).toBeInTheDocument();
    });
    expect(sentBodies.at(-1)).toEqual({
      method: "POST",
      url: "/api/users",
      body: {
        email: "amina.benali@universite.ma",
        fullName: "Amina Benali",
        role: "STAFF",
        password: "MotDePasse123!",
        active: true,
      },
    });

    // Modification : GET /api/users/{id} + PUT sans mot de passe
    await user.click(
      within(screen.getByTestId("admin-user-row-student.demo@smartcampus.test")).getByRole("button", {
        name: "Modifier",
      })
    );
    const editDialog = screen.getByRole("dialog");
    const fullNameInput = within(editDialog).getByLabelText("Nom complet");
    await user.clear(fullNameInput);
    await user.type(fullNameInput, "Étudiante Démo");
    await user.selectOptions(within(editDialog).getByLabelText("Rôle"), "STAFF");
    await user.click(within(editDialog).getByLabelText(/Compte actif/));
    await user.click(screen.getByTestId("admin-user-modal-submit"));
    await waitFor(() => {
      expect(screen.getByTestId("admin-feedback")).toHaveTextContent("Étudiante Démo");
    });
    expect(fetchMock).toHaveBeenCalledWith(
      `/api/users/${STUDENT_USER.id}`,
      expect.objectContaining({ method: "GET" })
    );
    expect(sentBodies.at(-1)).toEqual({
      method: "PUT",
      url: `/api/users/${STUDENT_USER.id}`,
      body: {
        email: "student.demo@smartcampus.test",
        fullName: "Étudiante Démo",
        role: "STAFF",
        active: false,
      },
    });
    expect(screen.getByTestId("admin-user-row-student.demo@smartcampus.test")).toHaveTextContent(
      "Désactivé"
    );

    // Suppression : conflit 409 puis succès
    await user.click(
      within(screen.getByTestId("admin-user-row-amina.benali@universite.ma")).getByRole("button", {
        name: "Supprimer",
      })
    );
    await user.click(screen.getByTestId("admin-confirm-delete-user-btn"));
    await waitFor(() => {
      expect(screen.getByTestId("admin-feedback")).toHaveTextContent("référencé par une réservation");
    });
    expect(screen.getByTestId("admin-user-row-amina.benali@universite.ma")).toBeInTheDocument();

    const createdId = "66666666-6666-4666-8666-666666666666";
    await user.click(
      within(screen.getByTestId("admin-user-row-amina.benali@universite.ma")).getByRole("button", {
        name: "Supprimer",
      })
    );
    await user.click(screen.getByTestId("admin-confirm-delete-user-btn"));
    await waitFor(() => {
      expect(screen.getByTestId("admin-feedback")).toHaveTextContent("a été supprimé");
      expect(screen.queryByTestId("admin-user-row-amina.benali@universite.ma")).not.toBeInTheDocument();
    });
    expect(sentBodies.at(-1)).toEqual({
      method: "DELETE",
      url: `/api/users/${createdId}`,
    });
  }, crudTimeoutMs);

  it("affiche les erreurs de validation avant toute soumission et gère le refus 403", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-users-validation",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: ADMIN_USER,
        });
      }
      if (url === "/api/users" && method === "POST") {
        return jsonResponse(
          { status: 403, message: "Accès refusé : droits insuffisants." },
          403
        );
      }
      if (url.startsWith("/api/admin/rooms")) {
        return jsonResponse([]);
      }
      return jsonResponse([]);
    });

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider
        mode="api"
        authClient={client}
        initialApiUser={ADMIN_USER}
        initialNow={new Date("2027-01-04T08:00:00Z")}
      >
        <AdminDashboardPage />
      </SmartCampusProvider>
    );

    await waitFor(() => {
      expect(screen.getByTestId("admin-tab-users")).toBeInTheDocument();
    });
    await user.click(screen.getByTestId("admin-tab-users"));
    await waitFor(() => {
      expect(screen.getByTestId("admin-users-count")).toHaveTextContent("0 utilisateur affiché");
    });

    await user.click(screen.getByTestId("admin-add-user-btn"));
    const dialog = screen.getByRole("dialog");
    await user.click(screen.getByTestId("admin-user-modal-submit"));
    expect(within(dialog).getByText("L'adresse e-mail est obligatoire.")).toBeInTheDocument();
    expect(within(dialog).getByText("Le nom complet est obligatoire.")).toBeInTheDocument();
    expect(within(dialog).getByText("Sélectionne un rôle valide.")).toBeInTheDocument();
    expect(within(dialog).getByText("Le mot de passe est obligatoire.")).toBeInTheDocument();
    expect(
      fetchMock.mock.calls.some(([input, init]) =>
        String(input) === "/api/users" && init?.method === "POST"
      )
    ).toBe(false);

    await user.type(within(dialog).getByLabelText("Nom complet"), "Jon Snow");
    await user.type(within(dialog).getByLabelText("Adresse e-mail"), "jon.snow@universite.ma");
    await user.selectOptions(within(dialog).getByLabelText("Rôle"), "STUDENT");
    await user.type(within(dialog).getByLabelText(/Mot de passe initial/), "TropCourt1");
    await user.click(screen.getByTestId("admin-user-modal-submit"));
    expect(within(dialog).getByText(/8 caractères/)).toBeInTheDocument();

    await user.clear(within(dialog).getByLabelText(/Mot de passe initial/));
    await user.type(within(dialog).getByLabelText(/Mot de passe initial/), "MotDePasse123!");
    await user.click(screen.getByTestId("admin-user-modal-submit"));
    await waitFor(() => {
      expect(screen.getByTestId("admin-user-modal-error")).toHaveTextContent("droits insuffisants");
    });
  });
});
