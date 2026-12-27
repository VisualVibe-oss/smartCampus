import React from "react";
import { act, render, screen, waitFor, within } from "@testing-library/react";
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

interface Deferred<T> {
  promise: Promise<T>;
  resolve: (value: T) => void;
  reject: (reason?: unknown) => void;
}

function createDeferred<T>(): Deferred<T> {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

const ROOM_ITEM_LET = {
  id: ROOM_LET_101,
  code: "LET-101",
  name: "Salle Voltaire",
  building: "Lettres",
  capacity: 35,
  equipment: [{ id: EQ_PROJECTOR, name: "Projecteur" }],
};

const ROOM_ITEM_SCI = {
  id: ROOM_SCI_101,
  code: "SCI-101",
  name: "Salle Lavoisier",
  building: "Sciences",
  capacity: 40,
  equipment: [
    { id: EQ_HDMI, name: "HDMI" },
    { id: EQ_PROJECTOR, name: "Projecteur" },
  ],
};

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

  it("scénario A-B-A : annule et invalide B au retour sur A, évite un second appel A et ignore la réponse tardive B", async () => {
    const user = userEvent.setup();
    const pendingVoltaire = createDeferred<Response>();
    let voltaireSignal: AbortSignal | undefined;
    let lavoisierCalls = 0;

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-aba",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: REAL_STUDENT,
        });
      }
      if (url === "/api/equipment") {
        return jsonResponse([{ id: EQ_PROJECTOR, name: "Projecteur" }]);
      }
      if (url === "/api/rooms") {
        return jsonResponse([ROOM_ITEM_LET, ROOM_ITEM_SCI]);
      }
      if (url === "/api/rooms?name=Lavoisier") {
        lavoisierCalls += 1;
        return jsonResponse([ROOM_ITEM_SCI]);
      }
      if (url === "/api/rooms?name=Voltaire") {
        voltaireSignal = init?.signal ?? undefined;
        // Ignore volontairement AbortSignal pour prouver l'invalidation séquentielle
        return pendingVoltaire.promise;
      }
      return jsonResponse([]);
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

    const nameInput = screen.getByLabelText("Nom de salle");

    // 1) Recherche A (Lavoisier) terminée avec succès
    await user.type(nameInput, "Lavoisier");
    await waitFor(() => {
      expect(lavoisierCalls).toBe(1);
      expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
      expect(screen.queryByTestId("room-card-LET-101")).not.toBeInTheDocument();
    });

    // 2) Recherche B (Voltaire) lancée et toujours en attente
    await user.clear(nameInput);
    await user.type(nameInput, "Voltaire");
    await waitFor(() => {
      expect(voltaireSignal).toBeDefined();
      expect(screen.getByTestId("rooms-result-count")).toHaveTextContent(
        "Recherche des salles en cours…"
      );
    });

    // 3) Retour au filtre A (Lavoisier) avant la réponse B
    await user.clear(nameInput);
    await user.type(nameInput, "Lavoisier");

    await waitFor(() => {
      expect(voltaireSignal?.aborted).toBe(true);
      expect(screen.getByTestId("rooms-result-count")).toHaveTextContent(
        "1 salle active affichée"
      );
    });

    // Aucun second appel réseau inutile pour Lavoisier
    expect(lavoisierCalls).toBe(1);

    // 4) La réponse tardive B arrive malgré l'annulation : elle NE DOIT PAS remplacer A
    await act(async () => {
      pendingVoltaire.resolve(jsonResponse([ROOM_ITEM_LET]));
      await Promise.resolve();
    });

    await new Promise((r) => setTimeout(r, 30));
    expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
    expect(screen.queryByTestId("room-card-LET-101")).not.toBeInTheDocument();
    expect(mockReplace.mock.calls.at(-1)?.[0]).toBe("/rooms?name=Lavoisier");
    expect(
      within(screen.getByTestId("room-card-SCI-101")).getByRole("link", {
        name: "Voir la fiche et la disponibilité",
      })
    ).toHaveAttribute("href", `/rooms/${ROOM_SCI_101}?from=name%3DLavoisier`);
  });

  it("réinitialisation pendant une recherche en cours : annule B, ne duplique pas le reset et ignore B tardif", async () => {
    const user = userEvent.setup();
    const pendingVoltaire = createDeferred<Response>();
    const pendingReset = createDeferred<Response>();
    let voltaireSignal: AbortSignal | undefined;
    let unfilteredCalls = 0;

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-reset",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: REAL_STUDENT,
        });
      }
      if (url === "/api/equipment") {
        return jsonResponse([]);
      }
      if (url === "/api/rooms") {
        unfilteredCalls += 1;
        if (unfilteredCalls === 1) {
          return jsonResponse([ROOM_ITEM_LET, ROOM_ITEM_SCI]);
        }
        return pendingReset.promise;
      }
      if (url === "/api/rooms?name=Lavoisier") {
        return jsonResponse([ROOM_ITEM_SCI]);
      }
      if (url === "/api/rooms?name=Voltaire") {
        voltaireSignal = init?.signal ?? undefined;
        return pendingVoltaire.promise;
      }
      return jsonResponse([]);
    });

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider mode="api" authClient={client} initialApiUser={REAL_STUDENT}>
        <RoomsCataloguePage />
      </SmartCampusProvider>
    );

    await waitFor(() => {
      expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
    });

    const nameInput = screen.getByLabelText("Nom de salle");
    await user.type(nameInput, "Lavoisier");
    await waitFor(() => {
      expect(screen.queryByTestId("room-card-LET-101")).not.toBeInTheDocument();
    });

    // Lance B (Voltaire) en attente
    await user.clear(nameInput);
    await user.type(nameInput, "Voltaire");
    await waitFor(() => {
      expect(voltaireSignal).toBeDefined();
    });

    // Réinitialise pendant que B est encore en attente
    await user.click(screen.getByRole("button", { name: "Réinitialiser les filtres" }));
    expect(voltaireSignal?.aborted).toBe(true);

    // Laisse passer la fenêtre d'anti-rebond pour vérifier qu'aucun second appel reset n'est déclenché
    await new Promise((r) => setTimeout(r, 260));
    expect(unfilteredCalls).toBe(2);

    // Réponse tardive B arrive avant le reset : doit être ignorée
    await act(async () => {
      pendingVoltaire.resolve(jsonResponse([ROOM_ITEM_LET]));
      await Promise.resolve();
    });
    expect(screen.queryByTestId("room-card-LET-101")).not.toBeInTheDocument();

    // Réponse du reset arrive : affiche les 2 salles et synchronise l'URL sur /rooms
    await act(async () => {
      pendingReset.resolve(jsonResponse([ROOM_ITEM_LET, ROOM_ITEM_SCI]));
      await Promise.resolve();
    });

    await waitFor(() => {
      expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
      expect(screen.getByTestId("room-card-LET-101")).toBeInTheDocument();
    });
    expect(mockReplace.mock.calls.at(-1)?.[0]).toBe("/rooms");
  });

  it("filtres invalides pendant une recherche : annule B et empêche une réponse tardive d'écraser les résultats", async () => {
    const user = userEvent.setup();
    const pendingVoltaire = createDeferred<Response>();
    let voltaireSignal: AbortSignal | undefined;

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-invalid",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: REAL_STUDENT,
        });
      }
      if (url === "/api/equipment") {
        return jsonResponse([]);
      }
      if (url === "/api/rooms") {
        return jsonResponse([ROOM_ITEM_LET, ROOM_ITEM_SCI]);
      }
      if (url === "/api/rooms?name=Lavoisier") {
        return jsonResponse([ROOM_ITEM_SCI]);
      }
      if (url === "/api/rooms?name=Voltaire") {
        voltaireSignal = init?.signal ?? undefined;
        return pendingVoltaire.promise;
      }
      return jsonResponse([]);
    });

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider mode="api" authClient={client} initialApiUser={REAL_STUDENT}>
        <RoomsCataloguePage />
      </SmartCampusProvider>
    );

    await waitFor(() => {
      expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
    });

    const nameInput = screen.getByLabelText("Nom de salle");
    await user.type(nameInput, "Lavoisier");
    await waitFor(() => {
      expect(screen.queryByTestId("room-card-LET-101")).not.toBeInTheDocument();
    });

    // Lance B (Voltaire) en attente
    await user.clear(nameInput);
    await user.type(nameInput, "Voltaire");
    await waitFor(() => {
      expect(voltaireSignal).toBeDefined();
    });

    // Saisit une capacité minimale invalide pendant que B est en attente
    await user.type(screen.getByLabelText("Capacité minimale"), "0");
    await waitFor(() => {
      expect(voltaireSignal?.aborted).toBe(true);
      expect(screen.getByText(/supérieure ou égale à 1/i)).toBeInTheDocument();
      expect(screen.getByTestId("rooms-result-count")).toHaveTextContent(
        "Corrige les filtres invalides pour lancer la recherche."
      );
    });

    // Réponse tardive B malgré l'annulation : doit être ignorée
    await act(async () => {
      pendingVoltaire.resolve(jsonResponse([ROOM_ITEM_LET]));
      await Promise.resolve();
    });

    await new Promise((r) => setTimeout(r, 30));
    expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
    expect(screen.queryByTestId("room-card-LET-101")).not.toBeInTheDocument();
    expect(screen.getByText(/supérieure ou égale à 1/i)).toBeInTheDocument();
    expect(mockReplace.mock.calls.at(-1)?.[0]).toBe("/rooms?name=Lavoisier");
  });

  it("retour à une recherche précédente après une erreur : efface l'erreur et recharge proprement A", async () => {
    const user = userEvent.setup();
    let lavoisierCalls = 0;

    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-err-return",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: REAL_STUDENT,
        });
      }
      if (url === "/api/equipment") {
        return jsonResponse([]);
      }
      if (url === "/api/rooms") {
        return jsonResponse([ROOM_ITEM_LET, ROOM_ITEM_SCI]);
      }
      if (url === "/api/rooms?name=Lavoisier") {
        lavoisierCalls += 1;
        return jsonResponse([ROOM_ITEM_SCI]);
      }
      if (url === "/api/rooms?name=Voltaire") {
        return jsonResponse({ message: "Erreur serveur temporaire" }, 500);
      }
      return jsonResponse([]);
    });

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider mode="api" authClient={client} initialApiUser={REAL_STUDENT}>
        <RoomsCataloguePage />
      </SmartCampusProvider>
    );

    await waitFor(() => {
      expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
    });

    const nameInput = screen.getByLabelText("Nom de salle");
    await user.type(nameInput, "Lavoisier");
    await waitFor(() => {
      expect(lavoisierCalls).toBe(1);
      expect(screen.queryByTestId("room-card-LET-101")).not.toBeInTheDocument();
    });

    // Recherche B échoue en HTTP 500
    await user.clear(nameInput);
    await user.type(nameInput, "Voltaire");
    await waitFor(() => {
      expect(screen.getByText("Impossible de charger les salles")).toBeInTheDocument();
    });

    // Retour à A (Lavoisier) : doit effacer l'erreur et réafficher Lavoisier
    await user.clear(nameInput);
    await user.type(nameInput, "Lavoisier");
    await waitFor(() => {
      expect(screen.queryByText("Impossible de charger les salles")).not.toBeInTheDocument();
      expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
    });
    expect(mockReplace.mock.calls.at(-1)?.[0]).toBe("/rooms?name=Lavoisier");
  });

  it("ignore les erreurs tardives d'une requête annulée malgré un fetch qui n'honore pas AbortSignal", async () => {
    const user = userEvent.setup();
    const pendingVoltaire = createDeferred<Response>();

    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-late-err",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: REAL_STUDENT,
        });
      }
      if (url === "/api/equipment") {
        return jsonResponse([]);
      }
      if (url === "/api/rooms") {
        return jsonResponse([ROOM_ITEM_LET, ROOM_ITEM_SCI]);
      }
      if (url === "/api/rooms?name=Voltaire") {
        return pendingVoltaire.promise;
      }
      if (url === "/api/rooms?name=Lavoisier") {
        return jsonResponse([ROOM_ITEM_SCI]);
      }
      return jsonResponse([]);
    });

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider mode="api" authClient={client} initialApiUser={REAL_STUDENT}>
        <RoomsCataloguePage />
      </SmartCampusProvider>
    );

    await waitFor(() => {
      expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
    });

    const nameInput = screen.getByLabelText("Nom de salle");
    await user.type(nameInput, "Voltaire");
    await user.click(screen.getByRole("button", { name: "Filtrer" }));

    await user.clear(nameInput);
    await user.type(nameInput, "Lavoisier");
    await user.click(screen.getByRole("button", { name: "Filtrer" }));

    await waitFor(() => {
      expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
      expect(screen.queryByTestId("room-card-LET-101")).not.toBeInTheDocument();
    });

    // Rejet tardif non-AbortError de la requête annulée : ne doit afficher aucune erreur
    await act(async () => {
      pendingVoltaire.reject(new TypeError("Late network failure"));
      await Promise.resolve();
    });

    await new Promise((r) => setTimeout(r, 30));
    expect(screen.queryByText("Impossible de charger les salles")).not.toBeInTheDocument();
    expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
    expect(screen.getByTestId("rooms-result-count")).toHaveTextContent("1 salle active affichée");
  });

  it("maintient une cohérence stricte entre l'URL, les liens de fiche et les résultats affichés", async () => {
    const user = userEvent.setup();
    mockSearchParams = new URLSearchParams("building=Sciences");
    const pendingLettres = createDeferred<Response>();

    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-url",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: REAL_STUDENT,
        });
      }
      if (url === "/api/equipment") {
        return jsonResponse([]);
      }
      if (url === "/api/rooms") {
        return jsonResponse([ROOM_ITEM_LET, ROOM_ITEM_SCI]);
      }
      if (url === "/api/rooms?building=Sciences") {
        return jsonResponse([ROOM_ITEM_SCI]);
      }
      if (url === "/api/rooms?building=Lettres") {
        return pendingLettres.promise;
      }
      return jsonResponse([]);
    });

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider mode="api" authClient={client} initialApiUser={REAL_STUDENT}>
        <RoomsCataloguePage />
      </SmartCampusProvider>
    );

    await waitFor(() => {
      expect(screen.getByTestId("room-card-SCI-101")).toBeInTheDocument();
      expect(screen.getByRole("option", { name: "Lettres" })).toBeInTheDocument();
    });

    // Sélectionne Lettres (requête en attente) : tant que Lettres n'a pas répondu,
    // l'URL et le lien de la carte affichée (SCI-101) ne doivent pas prétendre building=Lettres
    await user.selectOptions(screen.getByLabelText("Bâtiment"), "Lettres");
    await waitFor(() => {
      expect(screen.getByTestId("rooms-result-count")).toHaveTextContent(
        "Recherche des salles en cours…"
      );
    });
    expect(mockReplace).not.toHaveBeenCalledWith("/rooms?building=Lettres", { scroll: false });
    expect(
      within(screen.getByTestId("room-card-SCI-101")).getByRole("link", {
        name: "Voir la fiche et la disponibilité",
      })
    ).toHaveAttribute("href", `/rooms/${ROOM_SCI_101}?from=building%3DSciences`);

    // Une fois la réponse Lettres reçue : URL, résultats et lien de fiche basculent de concert
    await act(async () => {
      pendingLettres.resolve(jsonResponse([ROOM_ITEM_LET]));
      await Promise.resolve();
    });

    await waitFor(() => {
      expect(screen.getByTestId("room-card-LET-101")).toBeInTheDocument();
      expect(screen.queryByTestId("room-card-SCI-101")).not.toBeInTheDocument();
    });
    expect(mockReplace).toHaveBeenLastCalledWith("/rooms?building=Lettres", { scroll: false });
    expect(
      within(screen.getByTestId("room-card-LET-101")).getByRole("link", {
        name: "Voir la fiche et la disponibilité",
      })
    ).toHaveAttribute("href", `/rooms/${ROOM_LET_101}?from=building%3DLettres`);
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

  it("annule le chargement de l'ancienne salle lors d'un changement d'identifiant et ignore les réponses tardives de détail ou de disponibilité", async () => {
    const user = userEvent.setup();
    const pendingFirstRoom = createDeferred<Response>();
    const pendingAvailability = createDeferred<Response>();
    let firstRoomSignal: AbortSignal | undefined;
    let availabilitySignal: AbortSignal | undefined;

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-detail-race",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: REAL_STUDENT,
        });
      }
      if (url === `/api/rooms/${ROOM_SCI_101}`) {
        firstRoomSignal = init?.signal ?? undefined;
        return pendingFirstRoom.promise;
      }
      if (url === `/api/rooms/${ROOM_LET_101}`) {
        return jsonResponse({
          id: ROOM_LET_101,
          code: "LET-101",
          name: "Salle Voltaire",
          building: "Lettres",
          capacity: 35,
          active: true,
          equipmentIds: [EQ_PROJECTOR],
          equipments: [{ id: EQ_PROJECTOR, name: "Projecteur" }],
        });
      }
      if (url.startsWith(`/api/rooms/${ROOM_LET_101}/availability?`)) {
        availabilitySignal = init?.signal ?? undefined;
        return pendingAvailability.promise;
      }
      return jsonResponse({}, 404);
    });

    const client = await createLoggedInClient(fetchMock);
    const paramsRoom1 = Promise.resolve({ id: ROOM_SCI_101 });
    const paramsRoom2 = Promise.resolve({ id: ROOM_LET_101 });

    let view!: ReturnType<typeof render>;
    await act(async () => {
      view = render(
        <SmartCampusProvider
          mode="api"
          authClient={client}
          initialApiUser={REAL_STUDENT}
          initialNow={new Date("2027-01-04T08:00:00Z")}
        >
          <RoomDetailPage params={paramsRoom1} />
        </SmartCampusProvider>
      );
    });

    await waitFor(() => {
      expect(firstRoomSignal).toBeDefined();
    });

    // Bascule immédiatement vers la seconde salle avant que la première ne réponde
    await act(async () => {
      view.rerender(
        <SmartCampusProvider
          mode="api"
          authClient={client}
          initialApiUser={REAL_STUDENT}
          initialNow={new Date("2027-01-04T08:00:00Z")}
        >
          <RoomDetailPage params={paramsRoom2} />
        </SmartCampusProvider>
      );
    });

    await waitFor(() => {
      expect(firstRoomSignal?.aborted).toBe(true);
      expect(screen.getByTestId("room-detail-card")).toHaveTextContent("Salle Voltaire");
    });

    // Réponse tardive de la première salle malgré l'annulation : doit être ignorée
    await act(async () => {
      pendingFirstRoom.resolve(
        jsonResponse({
          id: ROOM_SCI_101,
          code: "SCI-101",
          name: "Salle Lavoisier",
          building: "Sciences",
          capacity: 40,
          active: true,
          equipmentIds: [],
          equipments: [],
        })
      );
      await Promise.resolve();
    });
    expect(screen.getByTestId("room-detail-card")).toHaveTextContent("Salle Voltaire");

    // Lance une vérification de disponibilité lente puis modifie la date avant la réponse
    await user.click(screen.getByTestId("check-availability-btn"));
    await waitFor(() => {
      expect(availabilitySignal).toBeDefined();
    });

    const dateInput = screen.getByLabelText("Date de début");
    await user.clear(dateInput);
    await user.type(dateInput, "2027-07-01");
    expect(availabilitySignal?.aborted).toBe(true);

    // Réponse tardive de disponibilité ignorée
    await act(async () => {
      pendingAvailability.resolve(
        jsonResponse({
          roomId: ROOM_LET_101,
          startAt: "2027-01-05T09:00:00Z",
          endAt: "2027-01-12T09:00:00Z",
          available: true,
          status: "AVAILABLE",
        })
      );
      await Promise.resolve();
    });
    expect(screen.queryByTestId("availability-result-box")).not.toBeInTheDocument();
  });
});
