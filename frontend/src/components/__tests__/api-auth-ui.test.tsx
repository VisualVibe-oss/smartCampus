import React from "react";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";
import AdminDashboardPage from "@/app/admin/page";
import LoginPage from "@/app/login/page";
import HomePage from "@/app/page";
import { SmartCampusProvider } from "@/context/SmartCampusContext";
import { SmartCampusAuthClient } from "@/lib/auth-client";
import type { UserResponse } from "@/types/contracts";

const mockPush = vi.fn();
const mockReplace = vi.fn();
let mockPathname = "/";

vi.mock("next/navigation", () => ({
  useRouter: () => ({
    push: mockPush,
    replace: mockReplace,
  }),
  usePathname: () => mockPathname,
  useSearchParams: () => new URLSearchParams(),
}));

const REAL_STUDENT: UserResponse = {
  id: "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
  email: "student.demo@smartcampus.test",
  fullName: "Étudiant Démo",
  role: "STUDENT",
  active: true,
  createdAt: "2027-01-01T08:00:00Z",
};

const REAL_ADMIN: UserResponse = {
  id: "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb",
  email: "admin.demo@smartcampus.test",
  fullName: "Administrateur Démo",
  role: "ADMIN",
  active: true,
  createdAt: "2027-01-01T08:00:00Z",
};

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

beforeEach(() => {
  mockPush.mockReset();
  mockReplace.mockReset();
});

describe("Intégration UI en mode API réel (SC-68 / SC-71..SC-73 / SC-75)", () => {
  it("masque la démo sur /login en mode API, protège contre le double clic et n'effectue aucun repli fictif", async () => {
    const user = userEvent.setup();
    mockPathname = "/login";

    let resolveFetch!: (res: Response) => void;
    const fetchMock = vi.fn<typeof fetch>(
      () =>
        new Promise<Response>((resolve) => {
          resolveFetch = resolve;
        })
    );

    const authClient = new SmartCampusAuthClient({
      protocol: "opaque",
      fetchImpl: fetchMock,
    });

    render(
      <SmartCampusProvider mode="api" authClient={authClient}>
        <LoginPage />
      </SmartCampusProvider>
    );

    expect(screen.queryByTestId("demo-access-panel")).not.toBeInTheDocument();

    await user.type(screen.getByLabelText("Adresse e-mail"), "student.demo@smartcampus.test");
    await user.type(screen.getByLabelText("Mot de passe"), "WrongPass123!");

    const submitBtn = screen.getByRole("button", { name: "Se connecter" });
    await user.click(submitBtn);
    await user.click(submitBtn);

    expect(fetchMock).toHaveBeenCalledTimes(1);

    resolveFetch(
      jsonResponse({ message: "Adresse e-mail ou mot de passe incorrect." }, 401)
    );

    await waitFor(() => {
      expect(screen.getByTestId("login-error-banner")).toHaveTextContent(
        "Adresse e-mail ou mot de passe incorrect."
      );
    });
    expect(mockReplace).not.toHaveBeenCalled();
  });

  it("n'affiche aucune donnée de démonstration sur l'accueil en mode API et vérifie /api/auth/me", async () => {
    const user = userEvent.setup();
    mockPathname = "/";

    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "opaque-real-token",
          tokenType: "Bearer",
          expiresAt: "2027-01-04T16:00:00Z",
          user: REAL_STUDENT,
        });
      }
      if (url.endsWith("/api/auth/me")) {
        return jsonResponse(REAL_STUDENT);
      }
      if (url.endsWith("/api/reservations/me")) {
        return jsonResponse([]);
      }
      return jsonResponse({}, 404);
    });

    const authClient = new SmartCampusAuthClient({
      protocol: "opaque",
      fetchImpl: fetchMock,
      now: () => Date.parse("2027-01-04T08:00:00Z"),
    });
    await authClient.login({ email: REAL_STUDENT.email, password: "SyntheticPassword1!" });

    render(
      <SmartCampusProvider mode="api" authClient={authClient} initialApiUser={REAL_STUDENT}>
        <HomePage />
      </SmartCampusProvider>
    );

    expect(screen.getByRole("heading", { name: "Bonjour, Étudiant" })).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.getByTestId("dashboard-personal-stats")).toBeInTheDocument();
      expect(screen.getByTestId("dash-stat-total")).toHaveTextContent("0");
    });
    expect(screen.getByText("Aucune réservation à venir")).toBeInTheDocument();
    expect(screen.queryByText("Salle INFO-101")).not.toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Administration" })).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: /Vérifier la session/ }));
    await waitFor(() => {
      expect(screen.getByTestId("me-verification-feedback")).toHaveTextContent(
        "Session confirmée par GET /api/auth/me"
      );
    });
  });

  it("affiche le refus 403 serveur sur /admin pour STUDENT sans fermer sa session", async () => {
    mockPathname = "/admin";

    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "opaque-student-live",
          tokenType: "Bearer",
          expiresAt: "2027-01-04T16:00:00Z",
          user: REAL_STUDENT,
        });
      }
      if (url.endsWith("/api/admin/rooms")) {
        return jsonResponse(
          {
            status: 403,
            error: "Forbidden",
            message: "Accès refusé : vous n'avez pas les droits nécessaires pour cette opération.",
          },
          403
        );
      }
      return jsonResponse({}, 404);
    });

    const authClient = new SmartCampusAuthClient({
      protocol: "opaque",
      fetchImpl: fetchMock,
      now: () => Date.parse("2027-01-04T08:00:00Z"),
    });
    await authClient.login({ email: REAL_STUDENT.email, password: "SyntheticPassword1!" });

    render(
      <SmartCampusProvider mode="api" authClient={authClient} initialApiUser={REAL_STUDENT}>
        <AdminDashboardPage />
      </SmartCampusProvider>
    );

    await waitFor(() => {
      expect(screen.getByTestId("access-denied-view")).toBeInTheDocument();
    });
    expect(screen.getByText(/403 · Accès refusé/)).toBeInTheDocument();
    expect(authClient.hasActiveToken()).toBe(true);
    expect(mockReplace).not.toHaveBeenCalled();
  });

  it("autorise /admin pour ADMIN après confirmation HTTP 200 du serveur sans données fictives", async () => {
    mockPathname = "/admin";

    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "opaque-admin-live",
          tokenType: "Bearer",
          expiresAt: "2027-01-04T16:00:00Z",
          user: REAL_ADMIN,
        });
      }
      if (url.startsWith("/api/admin/rooms")) {
        return jsonResponse([]);
      }
      if (url.startsWith("/api/admin/reservations")) {
        return jsonResponse([]);
      }
      if (url === "/api/equipment") {
        return jsonResponse([]);
      }
      if (url === "/api/admin/users") {
        return jsonResponse([]);
      }
      return jsonResponse({}, 404);
    });

    const authClient = new SmartCampusAuthClient({
      protocol: "opaque",
      fetchImpl: fetchMock,
      now: () => Date.parse("2027-01-04T08:00:00Z"),
    });
    await authClient.login({ email: REAL_ADMIN.email, password: "SyntheticPassword1!" });

    render(
      <SmartCampusProvider mode="api" authClient={authClient} initialApiUser={REAL_ADMIN}>
        <AdminDashboardPage />
      </SmartCampusProvider>
    );

    await waitFor(() => {
      expect(screen.getByTestId("admin-server-verified")).toHaveTextContent("Espace administrateur");
    });
    expect(screen.queryByText(/HTTP 200/)).not.toBeInTheDocument();
    expect(screen.getByTestId("admin-tab-rooms")).toBeInTheDocument();
    expect(screen.getByTestId("admin-tab-reservations")).toBeInTheDocument();
    expect(screen.getByTestId("admin-tab-equipments")).toBeInTheDocument();
    expect(screen.queryByText("Nadia Mansouri")).not.toBeInTheDocument();
  });
});
