import React, { useState } from "react";
import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";
import AdminDashboardPage from "@/app/admin/page";
import MyReservationsPage from "@/app/reservations/page";
import { AppShell } from "@/components/AppShell";
import { ModalDialog } from "@/components/ModalDialog";
import { SmartCampusProvider } from "@/context/SmartCampusContext";
import { SmartCampusAuthClient } from "@/lib/auth-client";
import type { AdminReservationResponse, ReservationResponse, UserResponse } from "@/types/contracts";

const mockPush = vi.fn();
const mockReplace = vi.fn();
let mockPathname = "/admin";

vi.mock("next/navigation", () => ({
  useRouter: () => ({ push: mockPush, replace: mockReplace }),
  usePathname: () => mockPathname,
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
  id: "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb",
  email: "student.demo@smartcampus.test",
  fullName: "Étudiant Démo",
  role: "STUDENT",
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
  mockPathname = "/admin";
});

describe("Finition UI-06 — dialogues clavier, menu mobile, formulations et lisibilité mobile", () => {
  it("ModalDialog piège Tab/Maj+Tab, bloque la fermeture pendant une soumission et restitue le focus même si le déclencheur est démonté", async () => {
    const user = userEvent.setup();

    function ModalHarness() {
      const [open, setOpen] = useState(false);
      const [submitting, setSubmitting] = useState(false);
      const [triggerMounted, setTriggerMounted] = useState(true);

      return (
        <div>
          <main id="main-content" tabIndex={-1}>
            <button type="button" data-testid="outside-before">
              Avant
            </button>
            {triggerMounted ? (
              <button type="button" data-testid="open-trigger" onClick={() => setOpen(true)}>
                Ouvrir le dialogue
              </button>
            ) : null}
            <button type="button" data-testid="outside-after">
              Après
            </button>
          </main>

          <ModalDialog
            open={open}
            title="Action de confirmation"
            description="Vérifie les détails avant de valider."
            closeDisabled={submitting}
            onClose={() => {
              if (!submitting) {
                setOpen(false);
              }
            }}
          >
            <input aria-label="Motif" defaultValue="" />
            <div className="modal-actions">
              <button
                type="button"
                data-testid="toggle-submitting"
                onClick={() => setSubmitting((prev) => !prev)}
              >
                Basculer soumission
              </button>
              <button
                type="button"
                data-testid="confirm-and-unmount"
                onClick={() => {
                  setTriggerMounted(false);
                  setOpen(false);
                }}
              >
                Confirmer et retirer déclencheur
              </button>
            </div>
          </ModalDialog>
        </div>
      );
    }

    render(<ModalHarness />);

    const openTrigger = screen.getByTestId("open-trigger");
    openTrigger.focus();
    await user.click(openTrigger);

    // 1) Focus placé dans le dialogue sur le champ de saisie prioritaire
    const dialog = screen.getByRole("dialog");
    const input = screen.getByLabelText("Motif");
    expect(document.activeElement).toBe(input);

    // 2) Tab et Maj+Tab restent confinés à l'intérieur du dialogue
    await user.tab({ shift: true });
    expect(dialog.contains(document.activeElement)).toBe(true);
    expect(document.activeElement).toBe(screen.getByLabelText("Fermer la fenêtre"));

    await user.tab({ shift: true });
    expect(document.activeElement).toBe(screen.getByTestId("confirm-and-unmount"));

    await user.tab();
    expect(document.activeElement).toBe(screen.getByLabelText("Fermer la fenêtre"));

    // 3) Pendant une soumission (closeDisabled=true), Escape et le bouton X sont bloqués
    await user.click(screen.getByTestId("toggle-submitting"));
    expect(screen.getByLabelText("Fermer la fenêtre")).toBeDisabled();
    await user.keyboard("{Escape}");
    expect(screen.getByRole("dialog")).toBeInTheDocument();

    // 4) Fin de soumission (ex. après erreur) -> l'utilisateur reprend la main (Escape, X, clic extérieur) et le focus revient au déclencheur vivant
    await user.click(screen.getByTestId("toggle-submitting"));
    expect(screen.getByLabelText("Fermer la fenêtre")).not.toBeDisabled();
    await user.keyboard("{Escape}");
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(document.activeElement).toBe(openTrigger);

    // Clic extérieur ferme le dialogue uniquement quand closeDisabled=false
    await user.click(openTrigger);
    await user.click(screen.getByTestId("toggle-submitting"));
    const backdrop = screen.getByRole("dialog").parentElement!;
    await user.pointer({ target: backdrop, keys: "[MouseLeft]" });
    expect(screen.getByRole("dialog")).toBeInTheDocument();
    await user.click(screen.getByTestId("toggle-submitting"));
    await user.pointer({ target: backdrop, keys: "[MouseLeft]" });
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(document.activeElement).toBe(openTrigger);

    // 5) Si le déclencheur est démonté lors de la confirmation, le focus retombe sur #main-content
    await user.click(openTrigger);
    await user.click(screen.getByTestId("confirm-and-unmount"));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(document.activeElement).toBe(document.getElementById("main-content"));
  });

  it("AppShell ferme automatiquement le tiroir mobile lors d'un redimensionnement de 960 à 961 px et ne laisse aucun focus sur un élément masqué", async () => {
    const user = userEvent.setup();
    mockPathname = "/";
    let desktopMatches = false;
    const listeners: Array<(e: MediaQueryListEvent) => void> = [];
    const originalMatchMedia = window.matchMedia;

    Object.defineProperty(window, "matchMedia", {
      writable: true,
      configurable: true,
      value: vi.fn().mockImplementation((query: string) => ({
        matches: query.includes("min-width: 961px") ? desktopMatches : false,
        media: query,
        onchange: null,
        addListener: vi.fn(),
        removeListener: vi.fn(),
        addEventListener: (_event: string, cb: (e: MediaQueryListEvent) => void) => {
          if (query.includes("min-width: 961px")) {
            listeners.push(cb);
          }
        },
        removeEventListener: (_event: string, cb: (e: MediaQueryListEvent) => void) => {
          const idx = listeners.indexOf(cb);
          if (idx >= 0) listeners.splice(idx, 1);
        },
        dispatchEvent: vi.fn(),
      })),
    });

    try {
      const fetchMock = vi.fn<typeof fetch>(async () => jsonResponse({}, 404));
      const client = new SmartCampusAuthClient({ protocol: "opaque", fetchImpl: fetchMock });

      render(
        <SmartCampusProvider mode="api" authClient={client} initialApiUser={STUDENT_USER}>
          <AppShell pageTitle="Accueil">
            <p>Contenu principal</p>
          </AppShell>
        </SmartCampusProvider>
      );

      const menuBtn = screen.getByRole("button", { name: "Ouvrir le menu de navigation" });
      await user.click(menuBtn);
      expect(screen.getByRole("dialog", { name: "Menu de navigation" })).toBeInTheDocument();

      // Simule le passage de 960 px à 961 px (desktop)
      desktopMatches = true;
      act(() => {
        for (const cb of [...listeners]) {
          cb({ matches: true } as MediaQueryListEvent);
        }
      });

      await waitFor(() => {
        expect(screen.queryByRole("dialog", { name: "Menu de navigation" })).not.toBeInTheDocument();
      });
      // Le focus ne reste pas sur le bouton hamburger masqué : il est restitué à #main-content
      expect(document.activeElement).toBe(document.getElementById("main-content"));
    } finally {
      Object.defineProperty(window, "matchMedia", {
        writable: true,
        configurable: true,
        value: originalMatchMedia,
      });
    }
  });

  it("AppShell place le focus dans le menu mobile, piège Tab/Maj+Tab et restitue le focus au bouton menu sur Escape", async () => {
    const user = userEvent.setup();
    mockPathname = "/";

    const fetchMock = vi.fn<typeof fetch>(async () => jsonResponse({}, 404));
    const client = new SmartCampusAuthClient({ protocol: "opaque", fetchImpl: fetchMock });

    render(
      <SmartCampusProvider mode="api" authClient={client} initialApiUser={STUDENT_USER}>
        <AppShell pageTitle="Accueil">
          <p>Contenu principal</p>
        </AppShell>
      </SmartCampusProvider>
    );

    const menuBtn = screen.getByRole("button", { name: "Ouvrir le menu de navigation" });
    menuBtn.focus();
    await user.click(menuBtn);

    const drawer = screen.getByRole("dialog", { name: "Menu de navigation" });
    expect(drawer.contains(document.activeElement)).toBe(true);
    expect(document.activeElement).toBe(within(drawer).getByRole("button", { name: "Fermer le menu" }));

    // Maj+Tab depuis Fermer le menu va sur le lien logo (1er focusable), puis boucle sur Déconnexion (dernier)
    await user.tab({ shift: true });
    expect(drawer.contains(document.activeElement)).toBe(true);
    await user.tab({ shift: true });
    expect(drawer.contains(document.activeElement)).toBe(true);
    expect(document.activeElement).toBe(within(drawer).getByRole("button", { name: "Déconnexion" }));

    // Tab depuis le dernier élément revient sur le premier lien du tiroir
    await user.tab();
    expect(drawer.contains(document.activeElement)).toBe(true);
    expect(document.activeElement?.tagName).toBe("A");

    // Escape ferme le menu et restitue le focus au bouton hamburger
    await user.keyboard("{Escape}");
    expect(screen.queryByRole("dialog", { name: "Menu de navigation" })).not.toBeInTheDocument();
    expect(document.activeElement).toBe(menuBtn);
  });

  it("AdminApiWorkspace affiche Statut enregistré, résume les filtres et erreurs quand le panneau mobile est replié et formate la révocation avec un nom long sans hiatus", async () => {
    const user = userEvent.setup();
    const ROOM_ID = "33333333-3333-4333-8333-333333333333";
    const RES_ID = "66666666-6666-4666-8666-666666666666";
    const LONG_USER_NAME = "Éléonore-Alexandrine Benjelloun-Chraïbi de la Faculté des Sciences";
    const LONG_ROOM_NAME = "Amphithéâtre Interdisciplinaire des Sciences Numériques et Robotique";

    const originalMatchMedia = window.matchMedia;
    Object.defineProperty(window, "matchMedia", {
      writable: true,
      configurable: true,
      value: vi.fn().mockImplementation((query: string) => ({
        matches: query.includes("max-width: 767px"),
        media: query,
        onchange: null,
        addListener: vi.fn(),
        removeListener: vi.fn(),
        addEventListener: vi.fn(),
        removeEventListener: vi.fn(),
        dispatchEvent: vi.fn(),
      })),
    });

    const reservationsList: AdminReservationResponse[] = [
      {
        id: RES_ID,
        roomId: ROOM_ID,
        roomCode: "ADM-101",
        roomName: LONG_ROOM_NAME,
        roomBuilding: "Administration",
        userId: STUDENT_USER.id,
        userFullName: LONG_USER_NAME,
        userEmail: "eleonore.long@smartcampus.test",
        startAt: "2027-07-05T08:00:00Z",
        endAt: "2027-07-12T08:00:00Z",
        status: "CONFIRMED",
        displayStatus: "CONFIRMED",
        createdAt: "2027-01-04T08:00:00Z",
        cancelledAt: null,
        revokedAt: null,
        revokedBy: null,
        revocationReason: null,
      },
    ];

    try {
      const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
        const url = String(input);
        const method = init?.method ?? "GET";
        if (url.endsWith("/api/auth/login")) {
          return jsonResponse({
            token: "tok-ui06-admin",
            tokenType: "Bearer",
            expiresAt: "2027-12-31T23:59:59Z",
            user: ADMIN_USER,
          });
        }
        if (url.startsWith("/api/admin/rooms")) {
          return jsonResponse([
            {
              id: ROOM_ID,
              code: "ADM-101",
              name: LONG_ROOM_NAME,
              building: "Administration",
              capacity: 25,
              active: true,
              equipmentIds: [],
              equipments: [],
            },
          ]);
        }
        if (url === "/api/admin/users") {
          return jsonResponse([
            {
              ...STUDENT_USER,
              fullName: LONG_USER_NAME,
              email: "eleonore.long@smartcampus.test",
            },
          ]);
        }
        if (url === "/api/equipment") return jsonResponse([]);
        if (url.startsWith("/api/admin/reservations") && method === "GET") {
          return jsonResponse(reservationsList);
        }
        if (url === `/api/admin/reservations/${RES_ID}/revoke` && method === "PATCH") {
          return jsonResponse({
            id: RES_ID,
            roomId: ROOM_ID,
            roomCode: "ADM-101",
            roomName: LONG_ROOM_NAME,
            roomBuilding: "Administration",
            userId: STUDENT_USER.id,
            startAt: "2027-07-05T08:00:00Z",
            endAt: "2027-07-12T08:00:00Z",
            status: "REVOKED",
            displayStatus: "REVOKED",
            createdAt: "2027-01-04T08:00:00Z",
            cancelledAt: null,
            revokedBy: ADMIN_USER.id,
            revokedAt: "2027-01-05T10:00:00Z",
            revocationReason: null,
          });
        }
        return jsonResponse({}, 404);
      });

      const client = new SmartCampusAuthClient({
        protocol: "opaque",
        fetchImpl: fetchMock,
        now: () => Date.parse("2027-01-04T08:00:00Z"),
      });
      await client.login({ email: ADMIN_USER.email, password: "SyntheticPassword1!" });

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

      await user.click(await screen.findByTestId("admin-tab-reservations"));
      await screen.findByTestId(`admin-res-card-${RES_ID}`);

      // Ouvre le panneau mobile puis les filtres avancés
      await user.click(screen.getByTestId("admin-res-filters-toggle"));
      await user.selectOptions(screen.getByLabelText("Salle"), ROOM_ID);
      await user.click(screen.getByTestId("admin-res-advanced-toggle"));

      expect(screen.getByLabelText("Statut enregistré")).toBeInTheDocument();
      expect(screen.getByRole("option", { name: "Tous les statuts enregistrés" })).toBeInTheDocument();
      expect(screen.queryByText(/Statut brut/i)).not.toBeInTheDocument();
      expect(
        screen.getByText(/Les réservations terminées peuvent rester enregistrées comme confirmées/i)
      ).toBeInTheDocument();

      // Déclenche une erreur de période sans jargon technique puis replie le panneau mobile
      await user.type(screen.getByLabelText("Date de début"), "2027-07-20");
      await user.type(screen.getByLabelText("Date de fin"), "2027-07-10");
      await user.click(screen.getByTestId("admin-res-filter-submit"));
      expect(screen.getByTestId("admin-res-filter-error")).toHaveTextContent(
        "La date de début doit être strictement antérieure à la date de fin."
      );
      expect(screen.getByTestId("admin-res-filter-error")).not.toHaveTextContent("[from, to)");

      // Replie le panneau mobile : distingue explicitement critères saisis non appliqués vs filtres appliqués + affiche l'erreur !
      await user.click(screen.getByTestId("admin-res-filters-toggle"));
      expect(screen.getByTestId("admin-res-filters-toggle")).toHaveTextContent(
        "Filtres (non appliqués)"
      );
      expect(screen.getByTestId("admin-res-collapsed-summary")).toHaveTextContent(
        "Aucun filtre appliqué · Critères saisis non appliqués"
      );
      expect(screen.getByTestId("admin-res-collapsed-summary")).toHaveTextContent(LONG_ROOM_NAME);
      expect(screen.getByTestId("admin-res-filter-error")).toBeVisible();

      // Réinitialisation depuis l'état replié : efface l'erreur ET les critères non appliqués
      await user.click(screen.getByRole("button", { name: "Réinitialiser" }));
      await waitFor(() => {
        expect(screen.queryByTestId("admin-res-filter-error")).not.toBeInTheDocument();
        expect(screen.queryByTestId("admin-res-collapsed-summary")).not.toBeInTheDocument();
      });
      expect(screen.getByTestId("admin-res-filters-toggle")).toHaveTextContent("Filtres");

      // Révocation avec nom long : pas de hiatus « de É... »
      const card = screen.getByTestId(`admin-res-card-${RES_ID}`);
      await user.click(within(card).getByRole("button", { name: "Révoquer" }));
      await user.click(screen.getByTestId("admin-confirm-revoke-btn"));

      await waitFor(() => {
        expect(screen.getByTestId("admin-feedback")).toHaveTextContent(
          `Réservation révoquée pour ${LONG_USER_NAME}. Le créneau de la salle ADM-101 a été libéré.`
        );
      });
    } finally {
      Object.defineProperty(window, "matchMedia", {
        writable: true,
        configurable: true,
        value: originalMatchMedia,
      });
    }
  });

  it("MyReservationsPage gère la navigation clavier des onglets (flèches, Home, End) et sépare date et heure insécable sur mobile", async () => {
    const user = userEvent.setup();
    mockPathname = "/reservations";

    const sampleReservation: ReservationResponse = {
      id: "77777777-7777-4777-8777-777777777777",
      roomId: "33333333-3333-4333-8333-333333333333",
      roomCode: "SCI-101",
      roomName: "Salle de cours Lavoisier",
      roomBuilding: "Sciences",
      userId: STUDENT_USER.id,
      startAt: "2027-07-05T08:00:00Z",
      endAt: "2027-07-12T08:00:00Z",
      status: "CONFIRMED",
      displayStatus: "CONFIRMED",
      createdAt: "2027-01-04T08:00:00Z",
      cancelledAt: null,
      revokedAt: null,
      revokedBy: null,
      revocationReason: null,
    };

    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-ui06-res",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: STUDENT_USER,
        });
      }
      if (url.endsWith("/api/reservations/me")) {
        return jsonResponse([sampleReservation]);
      }
      return jsonResponse({}, 404);
    });

    const client = new SmartCampusAuthClient({
      protocol: "opaque",
      fetchImpl: fetchMock,
      now: () => Date.parse("2027-01-04T08:00:00Z"),
    });
    await client.login({ email: STUDENT_USER.email, password: "SyntheticPassword1!" });

    render(
      <SmartCampusProvider
        mode="api"
        authClient={client}
        initialApiUser={STUDENT_USER}
        initialNow={new Date("2027-01-04T08:00:00Z")}
      >
        <MyReservationsPage />
      </SmartCampusProvider>
    );

    const card = await screen.findByTestId(`my-res-card-${sampleReservation.id}`);
    // Les heures de la carte mobile sont dans .time-nowrap (séparées de la date)
    const timeSpans = card.querySelectorAll(".time-nowrap");
    expect(timeSpans.length).toBe(2);
    expect(timeSpans[0]).toHaveTextContent("08 h 00");

    // Navigation clavier sur la barre d'onglets de catégories
    const allTab = screen.getByTestId("res-tab-all");
    allTab.focus();
    await user.keyboard("{ArrowRight}");
    const upcomingTab = screen.getByTestId("res-tab-upcoming");
    expect(upcomingTab).toHaveAttribute("aria-selected", "true");
    expect(document.activeElement).toBe(upcomingTab);

    await user.keyboard("{End}");
    const revokedTab = screen.getByTestId("res-tab-revoked");
    expect(revokedTab).toHaveAttribute("aria-selected", "true");
    expect(document.activeElement).toBe(revokedTab);

    await user.keyboard("{Home}");
    expect(allTab).toHaveAttribute("aria-selected", "true");
    expect(document.activeElement).toBe(allTab);
  });
});
