import React from "react";
import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";
import RoomDetailPage from "@/app/rooms/[id]/page";
import RoomsCataloguePage from "@/app/rooms/page";
import { SmartCampusProvider } from "@/context/SmartCampusContext";
import { SmartCampusAuthClient } from "@/lib/auth-client";
import type { UserResponse } from "@/types/contracts";

const mockReplace = vi.fn();
const mockPush = vi.fn();
const mockRouter = {
  push: mockPush,
  replace: mockReplace,
};
let mockPathname = "/rooms";
let mockSearchParams = new URLSearchParams();

vi.mock("next/navigation", () => ({
  useRouter: () => mockRouter,
  usePathname: () => mockPathname,
  useSearchParams: () => mockSearchParams,
}));

const EQ_PROJECTOR = "11111111-1111-4111-8111-111111111111";
const EQ_HDMI = "22222222-2222-4222-8222-222222222222";
const ROOM_SCI_101 = "33333333-3333-4333-8333-333333333333";
const ROOM_LET_101 = "44444444-4444-4444-8444-444444444444";

const REAL_STUDENT: UserResponse = {
  id: "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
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

async function createLoggedInClient(fetchImpl: typeof fetch) {
  const client = new SmartCampusAuthClient({
    protocol: "opaque",
    fetchImpl,
    now: () => Date.parse("2027-01-04T08:00:00Z"),
  });
  await client.login({ email: REAL_STUDENT.email, password: "SyntheticPassword1!" });
  return client;
}

beforeEach(() => {
  mockReplace.mockReset();
  mockPush.mockReset();
  mockPathname = "/rooms";
  mockSearchParams = new URLSearchParams();
});

describe("Catalogue /rooms en mode API (SC-82 / SC-85)", () => {
  it("charge GET /api/rooms et GET /api/equipment, ignore les réponses tardives et valide la capacité", async () => {
    const user = userEvent.setup();
    let resolveSlowSearch!: (res: Response) => void;
    let searchCallIndex = 0;

    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-1",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: REAL_STUDENT,
        });
      }
      if (url === "/api/equipment") {
        return jsonResponse([
          { id: EQ_HDMI, name: "HDMI" },
          { id: EQ_PROJECTOR, name: "Projecteur" },
        ]);
      }
      if (url === "/api/rooms") {
        return jsonResponse([
          {
            id: ROOM_LET_101,
            code: "LET-101",
            name: "Salle Voltaire",
            building: "Lettres",
            capacity: 35,
            equipment: [{ id: EQ_PROJECTOR, name: "Projecteur" }],
          },
          {
            id: ROOM_SCI_101,
            code: "SCI-101",
            name: "Salle Lavoisier",
            building: "Sciences",
            capacity: 40,
            equipment: [
              { id: EQ_HDMI, name: "HDMI" },
              { id: EQ_PROJECTOR, name: "Projecteur" },
            ],
          },
        ]);
      }
      if (url.includes("name=Voltaire")) {
        searchCallIndex += 1;
        // Requête lente qui répondra APRÈS la suivante
        return new Promise<Response>((resolve) => {
          resolveSlowSearch = resolve;
        });
      }
      if (url.includes("name=Lavoisier")) {
        searchCallIndex += 1;
        return jsonResponse([
          {
            id: ROOM_SCI_101,
            code: "SCI-101",
            name: "Salle Lavoisier",
            building: "Sciences",
            capacity: 40,
            equipment: [
              { id: EQ_HDMI, name: "HDMI" },
              { id: EQ_PROJECTOR, name: "Projecteur" },
            ],
          },
        ]);
      }
      return jsonResponse([], 200);
    });

    const client = await createLoggedInClient(fetchMock);

    render(
      <SmartCampusProvider mode="api" authClient={client} initialApiUser={REAL_STUDENT}>
        <RoomsCataloguePage />
      </SmartCampusProvider>
    );

    await waitFor(() => {
      expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
      expect(screen.getByTestId("room-card-LET-101")).toBeInTheDocument();
    });

    // Options d'équipement lisibles chargées depuis GET /api/equipment (jamais un UUID brut affiché)
    expect(screen.getByRole("option", { name: "Projecteur" })).toBeInTheDocument();

    // Lance recherche lente #1 ("Voltaire")
    const nameInput = screen.getByLabelText("Nom de salle");
    await user.type(nameInput, "Voltaire");
    await user.click(screen.getByRole("button", { name: "Filtrer" }));

    // Puis lance recherche rapide #2 ("Lavoisier") avant que #1 ne réponde
    await user.clear(nameInput);
    await user.type(nameInput, "Lavoisier");
    await user.click(screen.getByRole("button", { name: "Filtrer" }));

    await waitFor(() => {
      expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
      expect(screen.queryByTestId("room-card-LET-101")).not.toBeInTheDocument();
    });

    // Maintenant la réponse tardive de #1 arrive : elle DOIT être ignorée
    resolveSlowSearch(
      jsonResponse([
        {
          id: ROOM_LET_101,
          code: "LET-101",
          name: "Salle Voltaire",
          building: "Lettres",
          capacity: 35,
          equipment: [],
        },
      ])
    );

    await new Promise((r) => setTimeout(r, 30));
    expect(searchCallIndex).toBeGreaterThanOrEqual(2);
    expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
    expect(screen.queryByTestId("room-card-LET-101")).not.toBeInTheDocument();

    // Validation capacité invalide -> erreur inline sans appel serveur
    await user.type(screen.getByLabelText("Capacité minimale"), "0");
    expect(screen.getByText(/supérieure ou égale à 1/i)).toBeInTheDocument();
  });

  it("distingue l'état vide du campus (0 salle) et l'erreur réseau avec reprise", async () => {
    const user = userEvent.setup();
    let shouldFail = true;

    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-2",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: REAL_STUDENT,
        });
      }
      if (url === "/api/equipment") {
        return jsonResponse([]);
      }
      if (url === "/api/rooms") {
        if (shouldFail) {
          throw new TypeError("Network down");
        }
        return jsonResponse([]);
      }
      return jsonResponse({}, 404);
    });

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider mode="api" authClient={client} initialApiUser={REAL_STUDENT}>
        <RoomsCataloguePage />
      </SmartCampusProvider>
    );

    await waitFor(() => {
      expect(screen.getByText("Impossible de charger les salles")).toBeInTheDocument();
    });

    shouldFail = false;
    await user.click(screen.getByRole("button", { name: "Réessayer" }));

    await waitFor(() => {
      expect(screen.getByText("Aucune salle active disponible")).toBeInTheDocument();
    });
  });
});

describe("Fiche /rooms/[id] et disponibilité 168 h en mode API (SC-89)", () => {
  it("affiche les 3 états AVAILABLE / OCCUPIED / UNAVAILABLE, efface le résultat au changement de date et préserve le lien de retour", async () => {
    const user = userEvent.setup();
    mockPathname = `/rooms/${ROOM_SCI_101}`;
    mockSearchParams = new URLSearchParams("from=building%3DSciences%26minCapacity%3D30");

    let nextStatus: "AVAILABLE" | "OCCUPIED" | "UNAVAILABLE" = "AVAILABLE";

    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-3",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: REAL_STUDENT,
        });
      }
      if (url === `/api/rooms/${ROOM_SCI_101}`) {
        return jsonResponse({
          id: ROOM_SCI_101,
          code: "SCI-101",
          name: "Salle Lavoisier",
          building: "Sciences",
          capacity: 40,
          active: true,
          equipmentIds: [EQ_HDMI, EQ_PROJECTOR],
          equipments: [
            { id: EQ_HDMI, name: "HDMI" },
            { id: EQ_PROJECTOR, name: "Projecteur" },
          ],
        });
      }
      if (url.startsWith(`/api/rooms/${ROOM_SCI_101}/availability?`)) {
        return jsonResponse({
          roomId: ROOM_SCI_101,
          startAt: "2027-06-08T08:00:00Z",
          endAt: "2027-06-15T08:00:00Z",
          available: nextStatus === "AVAILABLE",
          status: nextStatus,
        });
      }
      return jsonResponse({}, 404);
    });

    const client = await createLoggedInClient(fetchMock);
    const stableParams = Promise.resolve({ id: ROOM_SCI_101 });
    await act(async () => {
      render(
        <SmartCampusProvider
          mode="api"
          authClient={client}
          initialApiUser={REAL_STUDENT}
          initialNow={new Date("2027-01-04T08:00:00Z")}
        >
          <RoomDetailPage params={stableParams} />
        </SmartCampusProvider>
      );
    });

    await waitFor(() => {
      expect(screen.getByTestId("room-detail-card")).toBeInTheDocument();
    });

    // Lien retour préserve les critères de recherche précédents
    expect(screen.getByTestId("back-to-catalogue")).toHaveAttribute(
      "href",
      "/rooms?building=Sciences&minCapacity=30"
    );
    // Mention explicite non bloquante
    expect(screen.getByText(/ne bloque pas le créneau/i)).toBeInTheDocument();

    // 1) AVAILABLE
    await user.click(screen.getByTestId("check-availability-btn"));
    await waitFor(() => {
      expect(screen.getByTestId("availability-result-box")).toHaveTextContent(
        "Disponible (libre)"
      );
    });

    // Changer la date EFFACE immédiatement l'ancien résultat
    const dateInput = screen.getByLabelText("Date de début");
    await user.clear(dateInput);
    await user.type(dateInput, "2027-06-08");
    expect(screen.queryByTestId("availability-result-box")).not.toBeInTheDocument();

    // 2) OCCUPIED
    nextStatus = "OCCUPIED";
    await user.click(screen.getByTestId("check-availability-btn"));
    await waitFor(() => {
      expect(screen.getByTestId("availability-result-box")).toHaveTextContent("Occupée");
    });

    // 3) UNAVAILABLE
    nextStatus = "UNAVAILABLE";
    await user.selectOptions(screen.getByLabelText("Fuseau horaire explicite"), "+01:00");
    expect(screen.queryByTestId("availability-result-box")).not.toBeInTheDocument();
    await user.click(screen.getByTestId("check-availability-btn"));
    await waitFor(() => {
      expect(screen.getByTestId("availability-result-box")).toHaveTextContent(
        "Indisponible (désactivée)"
      );
    });

    // 4) Date passée -> erreur de validation claire
    await user.clear(dateInput);
    await user.type(dateInput, "2020-01-01");
    await user.click(screen.getByTestId("check-availability-btn"));
    expect(screen.getByTestId("availability-error-banner")).toHaveTextContent("futur");
  });
});
