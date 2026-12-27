import React from "react";
import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";
import HomePage from "@/app/page";
import MyReservationsPage from "@/app/reservations/page";
import RoomDetailPage from "@/app/rooms/[id]/page";
import { SmartCampusProvider, useSmartCampus } from "@/context/SmartCampusContext";
import { SmartCampusAuthClient } from "@/lib/auth-client";
import type { ReservationResponse, UserResponse } from "@/types/contracts";

const mockPush = vi.fn();
const mockReplace = vi.fn();
let mockPathname = "/";
let mockSearchParams = new URLSearchParams();

vi.mock("next/navigation", () => ({
  useRouter: () => ({
    push: mockPush,
    replace: mockReplace,
  }),
  usePathname: () => mockPathname,
  useSearchParams: () => mockSearchParams,
}));

const ROOM_SCI_101 = "33333333-3333-4333-8333-333333333333";
const ROOM_ADM_201 = "44444444-4444-4444-8444-444444444444";
const EQ_PROJECTOR = "11111111-1111-4111-8111-111111111111";

const STUDENT_A: UserResponse = {
  id: "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
  email: "student.a@smartcampus.test",
  fullName: "Alice Martin",
  role: "STUDENT",
  active: true,
  createdAt: "2027-01-01T08:00:00Z",
};

const STAFF_B: UserResponse = {
  id: "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb",
  email: "staff.b@smartcampus.test",
  fullName: "Karim Benali",
  role: "STAFF",
  active: true,
  createdAt: "2027-01-01T08:00:00Z",
};

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

function createDeferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

function makeReservation(overrides: Partial<ReservationResponse> = {}): ReservationResponse {
  return {
    id: "55555555-5555-4555-8555-555555555555",
    roomId: ROOM_SCI_101,
    roomCode: "SCI-101",
    roomName: "Salle Lavoisier",
    roomBuilding: "Sciences",
    userId: STUDENT_A.id,
    startAt: "2027-06-08T08:00:00Z",
    endAt: "2027-06-15T08:00:00Z",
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

async function createLoggedInClient(fetchImpl: typeof fetch, user: UserResponse = STUDENT_A) {
  const client = new SmartCampusAuthClient({
    protocol: "opaque",
    fetchImpl,
    now: () => Date.parse("2027-01-04T08:00:00Z"),
  });
  await client.login({ email: user.email, password: "SyntheticPassword1!" });
  return client;
}

beforeEach(() => {
  mockPush.mockReset();
  mockReplace.mockReset();
  mockPathname = "/";
  mockSearchParams = new URLSearchParams();
});

describe("Création de réservation sur /rooms/[id] en mode API (SC-34 / SC-108)", () => {
  it("crée une réservation 168 h avec récapitulatif, corps strict { roomId, startAt }, protection double soumission et rafraîchit la disponibilité", async () => {
    const user = userEvent.setup();
    mockPathname = `/rooms/${ROOM_SCI_101}`;
    const postDeferred = createDeferred<Response>();
    const sentPayloads: Record<string, unknown>[] = [];
    let availabilityCalls = 0;

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-book-1",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: STUDENT_A,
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
          equipmentIds: [EQ_PROJECTOR],
          equipments: [{ id: EQ_PROJECTOR, name: "Projecteur" }],
        });
      }
      if (url.startsWith(`/api/rooms/${ROOM_SCI_101}/availability?`)) {
        availabilityCalls += 1;
        const occupied = availabilityCalls > 1;
        return jsonResponse({
          roomId: ROOM_SCI_101,
          startAt: "2027-06-08T08:00:00Z",
          endAt: "2027-06-15T08:00:00Z",
          available: !occupied,
          status: occupied ? "OCCUPIED" : "AVAILABLE",
        });
      }
      if (url === "/api/reservations" && method === "POST") {
        sentPayloads.push(JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown>);
        return postDeferred.promise;
      }
      if (url === "/api/reservations/me") {
        return jsonResponse([makeReservation()]);
      }
      return jsonResponse({}, 404);
    });

    const client = await createLoggedInClient(fetchMock);
    const params = Promise.resolve({ id: ROOM_SCI_101 });

    await act(async () => {
      render(
        <SmartCampusProvider
          mode="api"
          authClient={client}
          initialApiUser={STUDENT_A}
          initialNow={new Date("2027-01-04T08:00:00Z")}
        >
          <RoomDetailPage params={params} />
        </SmartCampusProvider>
      );
    });

    await waitFor(() => {
      expect(screen.getByTestId("room-detail-card")).toBeInTheDocument();
    });

    const dateInput = screen.getByLabelText("Date de début");
    const timeInput = screen.getByLabelText("Heure de début");
    await user.clear(dateInput);
    await user.type(dateInput, "2027-06-08");
    await user.clear(timeInput);
    await user.type(timeInput, "08:00");

    // Prévisualisation immédiate des 168 heures
    expect(screen.getByTestId("preview-start")).toHaveTextContent("8 juin 2027");
    expect(screen.getByTestId("preview-end")).toHaveTextContent("15 juin 2027");

    // Vérifie la disponibilité puis ouvre la modale de confirmation
    await user.click(screen.getByTestId("check-availability-btn"));
    await waitFor(() => {
      expect(screen.getByTestId("availability-result-box")).toHaveTextContent("Disponible (libre)");
    });

    await user.click(screen.getByTestId("open-booking-modal-btn"));
    const dialog = screen.getByRole("dialog");
    expect(within(dialog).getByText(/168 heures écoulées/i)).toBeInTheDocument();
    expect(within(dialog).getByText(/SCI-101/)).toBeInTheDocument();

    // Double clic rapide sur Confirmer -> exactement UN seul POST /api/reservations
    const confirmBtn = screen.getByTestId("confirm-booking-btn");
    await user.dblClick(confirmBtn);
    expect(sentPayloads).toHaveLength(1);
    expect(sentPayloads[0]).toEqual({
      roomId: ROOM_SCI_101,
      startAt: "2027-06-08T08:00:00Z",
    });
    expect(confirmBtn).toBeDisabled();

    // Résolution 201 Created
    await act(async () => {
      postDeferred.resolve(jsonResponse(makeReservation(), 201));
      await Promise.resolve();
    });

    await waitFor(() => {
      expect(screen.getByTestId("booking-success-banner")).toHaveTextContent(
        "Réservation confirmée pour SCI-101"
      );
      // Disponibilité automatiquement rafraîchie après création
      expect(screen.getByTestId("availability-result-box")).toHaveTextContent("Occupée");
    });
  });

  it("gère le conflit concurrent 409 après disponibilité positive et désactive la réservation sur salle désactivée", async () => {
    const user = userEvent.setup();
    mockPathname = `/rooms/${ROOM_SCI_101}`;
    let availCall = 0;

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-conflict",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: STUDENT_A,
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
          equipmentIds: [],
          equipments: [],
        });
      }
      if (url === `/api/rooms/${ROOM_ADM_201}`) {
        return jsonResponse({
          id: ROOM_ADM_201,
          code: "ADM-201",
          name: "Salle Désactivée",
          building: "Administration",
          capacity: 20,
          active: false,
          equipmentIds: [],
          equipments: [],
        });
      }
      if (url.startsWith(`/api/rooms/${ROOM_SCI_101}/availability?`)) {
        availCall += 1;
        return jsonResponse({
          roomId: ROOM_SCI_101,
          startAt: "2027-06-08T08:00:00Z",
          endAt: "2027-06-15T08:00:00Z",
          available: availCall === 1,
          status: availCall === 1 ? "AVAILABLE" : "OCCUPIED",
        });
      }
      if (url === "/api/reservations" && method === "POST") {
        return jsonResponse(
          {
            status: 409,
            error: "Conflict",
            message: "Cette salle est déjà réservée sur une période qui se chevauche.",
          },
          409
        );
      }
      return jsonResponse({}, 404);
    });

    const client = await createLoggedInClient(fetchMock);
    const paramsActive = Promise.resolve({ id: ROOM_SCI_101 });
    const paramsInactive = Promise.resolve({ id: ROOM_ADM_201 });

    let view!: ReturnType<typeof render>;
    await act(async () => {
      view = render(
        <SmartCampusProvider
          mode="api"
          authClient={client}
          initialApiUser={STUDENT_A}
          initialNow={new Date("2027-01-04T08:00:00Z")}
        >
          <RoomDetailPage params={paramsActive} />
        </SmartCampusProvider>
      );
    });

    await waitFor(() => {
      expect(screen.getByTestId("room-detail-card")).toBeInTheDocument();
    });

    await user.click(screen.getByTestId("check-availability-btn"));
    await waitFor(() => {
      expect(screen.getByTestId("availability-result-box")).toHaveTextContent("Disponible (libre)");
    });

    // Un autre utilisateur a pris le créneau entre-temps -> POST renvoie 409
    await user.click(screen.getByTestId("open-booking-modal-btn"));
    await user.click(screen.getByTestId("confirm-booking-btn"));

    await waitFor(() => {
      expect(screen.getByTestId("booking-error-banner")).toHaveTextContent("chevauche");
      expect(screen.getByTestId("availability-result-box")).toHaveTextContent("Occupée");
      expect(screen.getByTestId("open-booking-modal-btn")).toBeDisabled();
    });

    // Bascule sur une salle désactivée -> bouton de réservation désactivé
    await act(async () => {
      view.rerender(
        <SmartCampusProvider
          mode="api"
          authClient={client}
          initialApiUser={STUDENT_A}
          initialNow={new Date("2027-01-04T08:00:00Z")}
        >
          <RoomDetailPage params={paramsInactive} />
        </SmartCampusProvider>
      );
    });

    await waitFor(() => {
      expect(screen.getByTestId("room-inactive-banner")).toBeInTheDocument();
      expect(screen.getByTestId("open-booking-modal-btn")).toBeDisabled();
    });
  });

  it("gère l'expiration de session 401 pendant POST /api/reservations sans rejouer la mutation", async () => {
    const user = userEvent.setup();
    mockPathname = `/rooms/${ROOM_SCI_101}`;
    let postCalls = 0;

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-expire-booking",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: STUDENT_A,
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
          equipmentIds: [],
          equipments: [],
        });
      }
      if (url === "/api/reservations" && method === "POST") {
        postCalls += 1;
        return jsonResponse({ status: 401, message: "Session expirée." }, 401);
      }
      return jsonResponse({}, 404);
    });

    const client = await createLoggedInClient(fetchMock);
    const params = Promise.resolve({ id: ROOM_SCI_101 });

    await act(async () => {
      render(
        <SmartCampusProvider
          mode="api"
          authClient={client}
          initialApiUser={STUDENT_A}
          initialNow={new Date("2027-01-04T08:00:00Z")}
        >
          <RoomDetailPage params={params} />
        </SmartCampusProvider>
      );
    });

    await waitFor(() => {
      expect(screen.getByTestId("room-detail-card")).toBeInTheDocument();
    });

    await user.click(screen.getByTestId("open-booking-modal-btn"));
    await user.click(screen.getByTestId("confirm-booking-btn"));

    await waitFor(() => {
      expect(client.hasActiveToken()).toBe(false);
      expect(mockReplace).toHaveBeenCalledWith(expect.stringMatching(/^\/login/));
    });
    expect(postCalls).toBe(1);
  });
});

describe("Mes réservations (/reservations) & annulation en mode API (SC-35 / SC-36 / SC-37)", () => {
  it("affiche les 5 états (à venir, en cours, terminée, annulée, révoquée + motif), filtre, annule sans double clic et gère 409/403", async () => {
    const user = userEvent.setup();
    mockPathname = "/reservations";
    const fixedNow = new Date("2027-01-12T10:00:00Z");

    const cancelDeferred = createDeferred<Response>();
    let cancelCalls = 0;

    let serverList: ReservationResponse[] = [
      makeReservation({
        id: "res-ongoing",
        roomCode: "SCI-101",
        roomName: "Salle Lavoisier",
        startAt: "2027-01-10T08:00:00Z",
        endAt: "2027-01-17T08:00:00Z",
      }),
      makeReservation({
        id: "res-upcoming",
        roomCode: "LET-101",
        roomName: "Salle Voltaire",
        roomBuilding: "Lettres",
        startAt: "2027-01-20T08:00:00Z",
        endAt: "2027-01-27T08:00:00Z",
      }),
      makeReservation({
        id: "res-completed",
        roomCode: "ADM-101",
        roomName: "Salle Pasteur",
        roomBuilding: "Administration",
        startAt: "2027-01-01T08:00:00Z",
        endAt: "2027-01-08T08:00:00Z",
        status: "CONFIRMED",
        displayStatus: "COMPLETED",
      }),
      makeReservation({
        id: "res-cancelled",
        roomCode: "INFO-101",
        roomName: "Labo Turing",
        roomBuilding: "Informatique",
        startAt: "2027-01-18T08:00:00Z",
        endAt: "2027-01-25T08:00:00Z",
        status: "CANCELLED",
        displayStatus: "CANCELLED",
        cancelledAt: "2027-01-11T09:00:00Z",
      }),
      makeReservation({
        id: "res-revoked",
        roomCode: "SCI-301",
        roomName: "Amphi Curie",
        roomBuilding: "Sciences",
        startAt: "2027-01-22T08:00:00Z",
        endAt: "2027-01-29T08:00:00Z",
        status: "REVOKED",
        displayStatus: "REVOKED",
        revokedAt: "2027-01-11T12:00:00Z",
        revocationReason: "Travaux électriques urgents",
      }),
    ];

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-myres",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: STUDENT_A,
        });
      }
      if (url === "/api/reservations/me" && method === "GET") {
        return jsonResponse(serverList);
      }
      if (url === "/api/reservations/res-upcoming/cancel" && method === "PATCH") {
        cancelCalls += 1;
        return cancelDeferred.promise;
      }
      if (url === "/api/reservations/res-ongoing/cancel" && method === "PATCH") {
        // Simulation d'une révocation concurrente entre-temps -> HTTP 409
        serverList = serverList.map((r) =>
          r.id === "res-ongoing"
            ? {
                ...r,
                status: "REVOKED",
                displayStatus: "REVOKED",
                revokedAt: "2027-01-12T10:01:00Z",
                revocationReason: "Réquisition",
              }
            : r
        );
        return jsonResponse(
          {
            status: 409,
            error: "Conflict",
            message: "Cette réservation a déjà été révoquée et ne peut plus être annulée.",
          },
          409
        );
      }
      return jsonResponse({}, 404);
    });

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider
        mode="api"
        authClient={client}
        initialApiUser={STUDENT_A}
        initialNow={fixedNow}
      >
        <MyReservationsPage />
      </SmartCampusProvider>
    );

    await waitFor(() => {
      expect(screen.getByTestId("kpi-active-count")).toHaveTextContent("2");
      expect(screen.getByTestId("kpi-completed-count")).toHaveTextContent("1");
      expect(screen.getByTestId("kpi-closed-count")).toHaveTextContent("2");
    });

    // Motif de révocation affiché (SC-37)
    expect(screen.getAllByText(/Travaux électriques urgents/).length).toBeGreaterThan(0);

    // Les réservations terminée/annulée/révoquée n'exposent pas le bouton Annuler
    expect(
      within(screen.getByTestId("my-res-row-res-completed")).queryByRole("button", {
        name: "Annuler",
      })
    ).not.toBeInTheDocument();
    expect(
      within(screen.getByTestId("my-res-row-res-revoked")).queryByRole("button", {
        name: "Annuler",
      })
    ).not.toBeInTheDocument();

    // Filtrage par onglet "À venir"
    await user.click(screen.getByTestId("res-tab-upcoming"));
    expect(screen.getByTestId("my-res-row-res-upcoming")).toBeInTheDocument();
    expect(screen.queryByTestId("my-res-row-res-completed")).not.toBeInTheDocument();

    // Annulation avec protection double clic
    await user.click(
      within(screen.getByTestId("my-res-row-res-upcoming")).getByRole("button", { name: "Annuler" })
    );
    const confirmCancelBtn = screen.getByTestId("confirm-cancel-btn");
    await user.dblClick(confirmCancelBtn);
    expect(cancelCalls).toBe(1);
    expect(confirmCancelBtn).toBeDisabled();

    const cancelledItem: ReservationResponse = {
      ...serverList[1]!,
      status: "CANCELLED",
      displayStatus: "CANCELLED",
      cancelledAt: "2027-01-12T10:00:30Z",
    };
    serverList = serverList.map((r) => (r.id === "res-upcoming" ? cancelledItem : r));

    await act(async () => {
      cancelDeferred.resolve(jsonResponse(cancelledItem, 200));
      await Promise.resolve();
    });

    await waitFor(() => {
      expect(screen.getByTestId("reservations-feedback")).toHaveTextContent("LET-101");
      expect(screen.getByTestId("kpi-active-count")).toHaveTextContent("1");
    });

    // Retour à tous les statuts puis conflit concurrent 409 sur res-ongoing -> resynchronise en Révoquée
    await user.click(screen.getByTestId("res-tab-all"));
    await user.click(
      within(screen.getByTestId("my-res-row-res-ongoing")).getByRole("button", { name: "Annuler" })
    );
    await user.click(screen.getByTestId("confirm-cancel-btn"));

    await waitFor(() => {
      expect(screen.getByTestId("reservations-feedback")).toHaveTextContent("déjà été révoquée");
      expect(screen.getByTestId("my-res-row-res-ongoing")).toHaveTextContent("Révoquée");
    });
  });

  it("charge les détails frais d'une réservation et ferme la modale sans erreur", async () => {
    const user = userEvent.setup();
    mockPathname = "/reservations";
    const reservation = makeReservation({
      id: "res-detail-fresh",
      roomCode: "SCI-101",
      roomName: "Salle Lavoisier",
      startAt: "2027-06-08T08:00:00Z",
      endAt: "2027-06-15T08:00:00Z",
    });
    const freshReservation = {
      ...reservation,
      status: "REVOKED" as const,
      displayStatus: "REVOKED" as const,
      revokedAt: "2027-01-05T08:00:00Z",
      revocationReason: "Mise à jour serveur",
    };
    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-detail-fresh",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: STUDENT_A,
        });
      }
      if (url === "/api/reservations/me" && (init?.method ?? "GET") === "GET") {
        return jsonResponse([reservation]);
      }
      if (url === `/api/reservations/${reservation.id}`) {
        return jsonResponse(freshReservation);
      }
      return jsonResponse({}, 404);
    });

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider
        mode="api"
        authClient={client}
        initialApiUser={STUDENT_A}
        initialNow={new Date("2027-01-04T08:00:00Z")}
      >
        <MyReservationsPage />
      </SmartCampusProvider>
    );

    const row = await screen.findByTestId("my-res-row-res-detail-fresh");
    await user.click(within(row).getByRole("button", { name: "Détails" }));

    await screen.findByRole("dialog");
    expect(await screen.findByText("Mise à jour serveur")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledWith(
      `/api/reservations/${reservation.id}`,
      expect.objectContaining({ method: "GET" })
    );

    await user.click(within(screen.getByRole("dialog")).getByRole("button", { name: "Fermer" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });

  it("gère une erreur réseau avec reprise puis une expiration de session 401", async () => {
    const user = userEvent.setup();
    mockPathname = "/reservations";
    let mode: "network_err" | "ok" | "expired" = "network_err";

    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-retry",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: STUDENT_A,
        });
      }
      if (url === "/api/reservations/me") {
        if (mode === "network_err") {
          throw new TypeError("Failed to fetch");
        }
        if (mode === "expired") {
          return jsonResponse({ status: 401, message: "Session expirée." }, 401);
        }
        return jsonResponse([makeReservation()]);
      }
      return jsonResponse({}, 404);
    });

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider
        mode="api"
        authClient={client}
        initialApiUser={STUDENT_A}
        initialNow={new Date("2027-01-04T08:00:00Z")}
      >
        <MyReservationsPage />
      </SmartCampusProvider>
    );

    await waitFor(() => {
      expect(screen.getByText("Impossible de charger tes réservations")).toBeInTheDocument();
    });

    // Reprise réussie
    mode = "ok";
    await user.click(screen.getByRole("button", { name: "Réessayer" }));
    await waitFor(() => {
      expect(screen.getByTestId("my-res-row-55555555-5555-4555-8555-555555555555")).toBeInTheDocument();
    });

    // Session expirée 401 sur actualisation -> invalide session et redirige vers /login
    mode = "expired";
    await user.click(screen.getByTestId("refresh-reservations-btn"));
    await waitFor(() => {
      expect(client.hasActiveToken()).toBe(false);
      expect(mockReplace).toHaveBeenCalledWith(expect.stringMatching(/^\/login/));
    });
  });

  it("préserve l'état annulé et la liste si le rafraîchissement réseau en arrière-plan après PATCH /cancel échoue", async () => {
    const user = userEvent.setup();
    mockPathname = "/reservations";
    let meCalls = 0;

    const initialRes = makeReservation({
      id: "res-cancel-bg-fail",
      roomCode: "SCI-101",
      startAt: "2027-06-08T08:00:00Z",
      endAt: "2027-06-15T08:00:00Z",
    });

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-bg-fail",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: STUDENT_A,
        });
      }
      if (url === "/api/reservations/me" && method === "GET") {
        meCalls += 1;
        if (meCalls === 1) {
          return jsonResponse([initialRes]);
        }
        // Échec réseau transitoire du rafraîchissement post-mutation
        throw new TypeError("Transient network drop after cancel");
      }
      if (url === "/api/reservations/res-cancel-bg-fail/cancel" && method === "PATCH") {
        return jsonResponse(
          {
            ...initialRes,
            status: "CANCELLED",
            displayStatus: "CANCELLED",
            cancelledAt: "2027-01-05T10:00:00Z",
          },
          200
        );
      }
      return jsonResponse({}, 404);
    });

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider
        mode="api"
        authClient={client}
        initialApiUser={STUDENT_A}
        initialNow={new Date("2027-01-04T08:00:00Z")}
      >
        <MyReservationsPage />
      </SmartCampusProvider>
    );

    const row = await screen.findByTestId("my-res-row-res-cancel-bg-fail");
    await user.click(within(row).getByRole("button", { name: "Annuler" }));
    await user.click(screen.getByTestId("confirm-cancel-btn"));

    await waitFor(() => {
      expect(screen.getByTestId("reservations-feedback")).toHaveTextContent("annulée");
      expect(screen.getByTestId("my-res-row-res-cancel-bg-fail")).toHaveTextContent("Annulée");
    });
    // L'écran d'erreur global ne doit PAS écraser la liste après une annulation réussie
    await new Promise((r) => setTimeout(r, 30));
    expect(screen.queryByText("Impossible de charger tes réservations")).not.toBeInTheDocument();
    expect(screen.getByTestId("my-res-row-res-cancel-bg-fail")).toBeInTheDocument();
  });

  it("UI-04C : débloque le bouton Actualiser après annulation pendant un rafraîchissement en attente (succès du refresh silencieux + réponse tardive ignorée)", async () => {
    const user = userEvent.setup();
    mockPathname = "/reservations";
    let meCalls = 0;
    const pendingManualRefresh = createDeferred<Response>();
    const pendingSilentRefresh = createDeferred<Response>();

    const activeRes = makeReservation({
      id: "res-refresh-lock-ok",
      roomCode: "SCI-101",
      startAt: "2027-06-08T08:00:00Z",
      endAt: "2027-06-15T08:00:00Z",
    });
    const cancelledRes: ReservationResponse = {
      ...activeRes,
      status: "CANCELLED",
      displayStatus: "CANCELLED",
      cancelledAt: "2027-01-05T10:00:00Z",
    };

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-ui04c-ok",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: STUDENT_A,
        });
      }
      if (url === "/api/reservations/me" && method === "GET") {
        meCalls += 1;
        if (meCalls === 1) {
          return jsonResponse([activeRes]);
        }
        if (meCalls === 2) {
          // Lecture visible « Actualiser » maintenue en attente (ignore AbortSignal)
          return pendingManualRefresh.promise;
        }
        if (meCalls === 3) {
          // Lecture silencieuse déclenchée après le PATCH /cancel
          return pendingSilentRefresh.promise;
        }
        return jsonResponse([cancelledRes]);
      }
      if (url === "/api/reservations/res-refresh-lock-ok/cancel" && method === "PATCH") {
        return jsonResponse(cancelledRes, 200);
      }
      return jsonResponse({}, 404);
    });

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider
        mode="api"
        authClient={client}
        initialApiUser={STUDENT_A}
        initialNow={new Date("2027-01-04T08:00:00Z")}
      >
        <MyReservationsPage />
      </SmartCampusProvider>
    );

    const row = await screen.findByTestId("my-res-row-res-refresh-lock-ok");
    const refreshBtn = screen.getByTestId("refresh-reservations-btn");

    // 1) Lance Actualiser et garde GET /me (#2) en attente
    await user.click(refreshBtn);
    await waitFor(() => {
      expect(meCalls).toBe(2);
      expect(refreshBtn).toBeDisabled();
    });

    // 2) Confirme l'annulation pendant que Actualiser est en attente -> PATCH 200 + refresh silencieux (#3)
    await user.click(within(row).getByRole("button", { name: "Annuler" }));
    await user.click(screen.getByTestId("confirm-cancel-btn"));

    await waitFor(() => {
      expect(meCalls).toBe(3);
      expect(screen.getByTestId("my-res-row-res-refresh-lock-ok")).toHaveTextContent("Annulée");
    });

    // 3) Le refresh silencieux (#3) réussit -> le bouton Actualiser DOIT redevenir actif
    await act(async () => {
      pendingSilentRefresh.resolve(jsonResponse([cancelledRes]));
      await Promise.resolve();
    });

    await waitFor(() => {
      expect(refreshBtn).not.toBeDisabled();
      expect(refreshBtn).toHaveTextContent("Actualiser");
    });

    // 4) L'ancienne réponse tardive (#2, encore CONFIRMED) revient : elle DOIT être ignorée
    await act(async () => {
      pendingManualRefresh.resolve(jsonResponse([activeRes]));
      await Promise.resolve();
    });
    expect(screen.getByTestId("my-res-row-res-refresh-lock-ok")).toHaveTextContent("Annulée");

    // 5) Un nouveau clic sur Actualiser déclenche bien une nouvelle lecture (#4)
    await user.click(refreshBtn);
    await waitFor(() => {
      expect(meCalls).toBe(4);
      expect(refreshBtn).not.toBeDisabled();
    });
  });

  it("UI-04C : débloque le bouton Actualiser après annulation pendant un rafraîchissement en attente (échec réseau du refresh silencieux + réponse tardive ignorée)", async () => {
    const user = userEvent.setup();
    mockPathname = "/reservations";
    let meCalls = 0;
    const pendingManualRefresh = createDeferred<Response>();
    const pendingSilentRefresh = createDeferred<Response>();

    const activeRes = makeReservation({
      id: "res-refresh-lock-err",
      roomCode: "SCI-101",
      startAt: "2027-06-08T08:00:00Z",
      endAt: "2027-06-15T08:00:00Z",
    });
    const cancelledRes: ReservationResponse = {
      ...activeRes,
      status: "CANCELLED",
      displayStatus: "CANCELLED",
      cancelledAt: "2027-01-05T10:00:00Z",
    };

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-ui04c-err",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: STUDENT_A,
        });
      }
      if (url === "/api/reservations/me" && method === "GET") {
        meCalls += 1;
        if (meCalls === 1) {
          return jsonResponse([activeRes]);
        }
        if (meCalls === 2) {
          return pendingManualRefresh.promise;
        }
        if (meCalls === 3) {
          return pendingSilentRefresh.promise;
        }
        return jsonResponse([cancelledRes]);
      }
      if (url === "/api/reservations/res-refresh-lock-err/cancel" && method === "PATCH") {
        return jsonResponse(cancelledRes, 200);
      }
      return jsonResponse({}, 404);
    });

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider
        mode="api"
        authClient={client}
        initialApiUser={STUDENT_A}
        initialNow={new Date("2027-01-04T08:00:00Z")}
      >
        <MyReservationsPage />
      </SmartCampusProvider>
    );

    const row = await screen.findByTestId("my-res-row-res-refresh-lock-err");
    const refreshBtn = screen.getByTestId("refresh-reservations-btn");

    // 1) Actualiser en attente (#2)
    await user.click(refreshBtn);
    await waitFor(() => {
      expect(meCalls).toBe(2);
      expect(refreshBtn).toBeDisabled();
    });

    // 2) Annulation confirmée pendant l'attente -> PATCH 200 + refresh silencieux (#3)
    await user.click(within(row).getByRole("button", { name: "Annuler" }));
    await user.click(screen.getByTestId("confirm-cancel-btn"));
    await waitFor(() => {
      expect(meCalls).toBe(3);
    });

    // 3) Le refresh silencieux (#3) échoue en erreur réseau : la liste reste intacte ET Actualiser redevient actif
    await act(async () => {
      pendingSilentRefresh.reject(new TypeError("Silent refresh network drop"));
      await Promise.resolve();
    });

    await waitFor(() => {
      expect(refreshBtn).not.toBeDisabled();
      expect(refreshBtn).toHaveTextContent("Actualiser");
    });
    expect(screen.queryByText("Impossible de charger tes réservations")).not.toBeInTheDocument();
    expect(screen.getByTestId("my-res-row-res-refresh-lock-err")).toHaveTextContent("Annulée");

    // 4) L'ancienne réponse tardive (#2) arrive en retard : ignorée
    await act(async () => {
      pendingManualRefresh.resolve(jsonResponse([activeRes]));
      await Promise.resolve();
    });
    expect(screen.getByTestId("my-res-row-res-refresh-lock-err")).toHaveTextContent("Annulée");

    // 5) Un nouveau clic sur Actualiser déclenche une nouvelle lecture (#4)
    await user.click(refreshBtn);
    await waitFor(() => {
      expect(meCalls).toBe(4);
      expect(refreshBtn).not.toBeDisabled();
    });
  });

  it("UI-04C : une requête périmée qui se termine ne masque pas un chargement plus récent", async () => {
    const user = userEvent.setup();
    mockPathname = "/reservations";
    let meCalls = 0;
    const firstPending = createDeferred<Response>();
    const secondPending = createDeferred<Response>();

    const activeRes = makeReservation({ id: "res-seq-guard" });

    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-ui04c-seq",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: STUDENT_A,
        });
      }
      if (url === "/api/reservations/me") {
        meCalls += 1;
        if (meCalls === 1) return jsonResponse([activeRes]);
        if (meCalls === 2) return firstPending.promise;
        return secondPending.promise;
      }
      return jsonResponse({}, 404);
    });

    function TriggerTwiceHarness() {
      const { fetchApiMyReservations } = useSmartCampus();
      return (
        <div>
          <button type="button" onClick={() => void fetchApiMyReservations().catch(() => {})}>
            trigger-visible-refresh
          </button>
          <MyReservationsPage />
        </div>
      );
    }

    const client = await createLoggedInClient(fetchMock);
    render(
      <SmartCampusProvider
        mode="api"
        authClient={client}
        initialApiUser={STUDENT_A}
        initialNow={new Date("2027-01-04T08:00:00Z")}
      >
        <TriggerTwiceHarness />
      </SmartCampusProvider>
    );

    await screen.findByTestId("my-res-row-res-seq-guard");
    const refreshBtn = screen.getByTestId("refresh-reservations-btn");

    // Lance deux lectures visibles successives (#2 puis #3)
    await user.click(screen.getByRole("button", { name: "trigger-visible-refresh" }));
    await user.click(screen.getByRole("button", { name: "trigger-visible-refresh" }));
    await waitFor(() => {
      expect(meCalls).toBe(3);
      expect(refreshBtn).toBeDisabled();
    });

    // La requête périmée (#2) se termine en premier -> le chargement de #3 doit rester actif
    await act(async () => {
      firstPending.resolve(jsonResponse([activeRes]));
      await Promise.resolve();
    });
    expect(refreshBtn).toBeDisabled();

    // La requête la plus récente (#3) se termine -> le bouton se débloque
    await act(async () => {
      secondPending.resolve(jsonResponse([activeRes]));
      await Promise.resolve();
    });
    await waitFor(() => {
      expect(refreshBtn).not.toBeDisabled();
    });
  });
});

describe("Tableau de bord (/) & isolation après déconnexion / changement d'utilisateur", () => {
  it("affiche les statistiques réelles et purge immédiatement les réservations à la déconnexion puis au changement de compte", async () => {
    const user = userEvent.setup();
    mockPathname = "/";
    const staleUserAResponse = createDeferred<Response>();
    let currentToken = "tok-user-a";
    let userAMeCalls = 0;

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const auth = new Headers(init?.headers).get("Authorization");
      if (url.endsWith("/api/auth/login")) {
        const body = JSON.parse(String(init?.body ?? "{}")) as { email: string };
        const isA = body.email === STUDENT_A.email;
        currentToken = isA ? "tok-user-a" : "tok-user-b";
        return jsonResponse({
          token: currentToken,
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: isA ? STUDENT_A : STAFF_B,
        });
      }
      if (url.endsWith("/api/auth/logout")) {
        return new Response(null, { status: 204 });
      }
      if (url === "/api/reservations/me") {
        if (auth === "Bearer tok-user-a") {
          userAMeCalls += 1;
          if (userAMeCalls === 1) {
            return jsonResponse([
              makeReservation({
                id: "res-user-a",
                roomCode: "SCI-101",
                roomName: "Salle Lavoisier",
                userId: STUDENT_A.id,
              }),
            ]);
          }
          return staleUserAResponse.promise;
        }
        if (auth === "Bearer tok-user-b") {
          return jsonResponse([
            makeReservation({
              id: "res-user-b",
              roomCode: "LET-201",
              roomName: "Amphi Hugo",
              roomBuilding: "Lettres",
              userId: STAFF_B.id,
            }),
          ]);
        }
      }
      return jsonResponse({}, 404);
    });

    function SwitchUserHarness() {
      const { loginWithCredentials, logout, fetchApiMyReservations } = useSmartCampus();
      return (
        <div>
          <button type="button" onClick={() => void fetchApiMyReservations().catch(() => {})}>
            trigger-slow-a
          </button>
          <button type="button" onClick={() => void logout()}>
            force-logout
          </button>
          <button
            type="button"
            onClick={() => void loginWithCredentials(STAFF_B.email, "SyntheticPassword1!")}
          >
            login-b
          </button>
          <HomePage />
        </div>
      );
    }

    const client = await createLoggedInClient(fetchMock, STUDENT_A);
    render(
      <SmartCampusProvider
        mode="api"
        authClient={client}
        initialApiUser={STUDENT_A}
        initialNow={new Date("2027-01-04T08:00:00Z")}
      >
        <SwitchUserHarness />
      </SmartCampusProvider>
    );

    await waitFor(() => {
      expect(screen.getByTestId("dashboard-next-reservation")).toHaveTextContent("Salle SCI-101");
      expect(screen.getByTestId("dash-stat-active")).toHaveTextContent("1");
      expect(screen.getByTestId("dash-stat-total")).toHaveTextContent("1");
    });

    // Lance une requête lente pour A, déconnecte A, puis connecte B
    await user.click(screen.getByRole("button", { name: "trigger-slow-a" }));
    await user.click(screen.getByRole("button", { name: "force-logout" }));
    await user.click(screen.getByRole("button", { name: "login-b" }));

    await waitFor(() => {
      expect(screen.getByTestId("dashboard-next-reservation")).toHaveTextContent("Salle LET-201");
      expect(screen.queryByText(/SCI-101/)).not.toBeInTheDocument();
    });

    // La réponse tardive de l'ancien utilisateur A arrive : elle DOIT être ignorée
    await act(async () => {
      staleUserAResponse.resolve(
        jsonResponse([
          makeReservation({
            id: "res-user-a-stale",
            roomCode: "SCI-101",
            userId: STUDENT_A.id,
          }),
        ])
      );
      await Promise.resolve();
    });

    expect(screen.getByTestId("dashboard-next-reservation")).toHaveTextContent("Salle LET-201");
    expect(screen.queryByText(/SCI-101/)).not.toBeInTheDocument();
  });
});
