import React from "react";
import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";
import AdminDashboardPage from "@/app/admin/page";
import { SmartCampusProvider, useSmartCampus } from "@/context/SmartCampusContext";
import { SmartCampusAuthClient } from "@/lib/auth-client";
import type { AdminReservationResponse, EquipmentSummary, RoomResponse, UserResponse } from "@/types/contracts";

const mockPush = vi.fn();
const mockReplace = vi.fn();

vi.mock("next/navigation", () => ({
  useRouter: () => ({ push: mockPush, replace: mockReplace }),
  usePathname: () => "/admin",
  useSearchParams: () => new URLSearchParams(),
}));

const EQ_PROJ = "11111111-1111-4111-8111-111111111111";
const EQ_HDMI = "22222222-2222-4222-8222-222222222222";
const ROOM_SCI = "33333333-3333-4333-8333-333333333333";
const ROOM_INACTIVE = "44444444-4444-4444-8444-444444444444";
const USER_STUDENT_ID = "55555555-5555-4555-8555-555555555555";
const RES_ACTIVE_ID = "66666666-6666-4666-8666-666666666666";

const ADMIN_USER: UserResponse = {
  id: "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
  email: "admin.demo@smartcampus.test",
  fullName: "Administrateur Démo",
  role: "ADMIN",
  active: true,
  createdAt: "2027-01-01T08:00:00Z",
};

const STUDENT_USER: UserResponse = {
  id: USER_STUDENT_ID,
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

function createDeferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

async function createLoggedInClient(fetchImpl: typeof fetch, user: UserResponse = ADMIN_USER) {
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
});

describe("Administration réelle /admin — Salles, Réservations, Équipements (UI-05)", () => {
  it("gère le cycle de vie des salles (filtres, réponses tardives ignorées, création, PATCH minimal sans is_active, désactivation/réactivation)", async () => {
    const user = userEvent.setup();
    const slowFilterDeferred = createDeferred<Response>();
    const sentPatchBodies: Record<string, unknown>[] = [];
    const sentCreateBodies: Record<string, unknown>[] = [];

    const initialRooms: RoomResponse[] = [
      {
        id: ROOM_SCI,
        code: "SCI-101",
        name: "Salle Lavoisier",
        building: "Sciences",
        capacity: 40,
        active: true,
        equipmentIds: [EQ_PROJ],
        equipments: [{ id: EQ_PROJ, name: "Projecteur" }],
      },
      {
        id: ROOM_INACTIVE,
        code: "ADM-201",
        name: "Salle Archive",
        building: "Administration",
        capacity: 15,
        active: false,
        equipmentIds: [],
        equipments: [],
      },
    ];
    let currentRooms = [...initialRooms];

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-admin-rooms",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: ADMIN_USER,
        });
      }
      if (url === "/api/equipment" && method === "GET") {
        return jsonResponse([
          { id: EQ_HDMI, name: "HDMI" },
          { id: EQ_PROJ, name: "Projecteur" },
        ]);
      }
      if (url === "/api/admin/users") {
        return jsonResponse([ADMIN_USER, STUDENT_USER]);
      }
      if (url.startsWith("/api/admin/reservations")) {
        return jsonResponse([]);
      }
      if (url === "/api/admin/rooms" && method === "GET") {
        return jsonResponse(currentRooms);
      }
      if (url === "/api/admin/rooms?active=false" && method === "GET") {
        // Requête lente pour tester l'invalidation des réponses tardives
        return slowFilterDeferred.promise;
      }
      if (url === "/api/admin/rooms?active=true" && method === "GET") {
        return jsonResponse(currentRooms.filter((r) => r.active));
      }
      if (url === "/api/admin/rooms" && method === "POST") {
        const body = JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown>;
        sentCreateBodies.push(body);
        if (body.code === "SCI-101") {
          return jsonResponse(
            { status: 409, message: "Une salle utilise déjà ce code dans ce bâtiment." },
            409
          );
        }
        const created: RoomResponse = {
          id: "77777777-7777-4777-8777-777777777777",
          code: String(body.code),
          name: String(body.name),
          building: String(body.building),
          capacity: Number(body.capacity),
          active: Boolean(body.active ?? true),
          equipmentIds: (body.equipmentIds as string[]) ?? [],
          equipments: [],
        };
        currentRooms = [...currentRooms, created];
        return jsonResponse(created, 201);
      }
      if (url === `/api/admin/rooms/${ROOM_SCI}` && method === "PATCH") {
        const body = JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown>;
        sentPatchBodies.push(body);
        currentRooms = currentRooms.map((r) =>
          r.id === ROOM_SCI
            ? {
                ...r,
                capacity: body.capacity !== undefined ? Number(body.capacity) : r.capacity,
                active: body.active !== undefined ? Boolean(body.active) : r.active,
                equipmentIds:
                  body.equipmentIds !== undefined ? (body.equipmentIds as string[]) : r.equipmentIds,
                equipments:
                  body.equipmentIds !== undefined && (body.equipmentIds as string[]).length === 0
                    ? []
                    : r.equipments,
              }
            : r
        );
        return jsonResponse(currentRooms.find((r) => r.id === ROOM_SCI)!);
      }
      return jsonResponse({}, 404);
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

    // Charge toutes les salles (actives ET désactivées)
    await waitFor(() => {
      expect(screen.getByTestId("admin-room-row-SCI-101")).toBeInTheDocument();
      expect(screen.getByTestId("admin-room-row-ADM-201")).toBeInTheDocument();
    });

    // Filtre lent INACTIVE puis filtre rapide ACTIVE -> la réponse tardive INACTIVE doit être ignorée
    const activeSelect = screen.getByLabelText("État d'activation");
    await user.selectOptions(activeSelect, "INACTIVE");
    await user.selectOptions(activeSelect, "ACTIVE");
    await waitFor(() => {
      expect(screen.getByTestId("admin-room-row-SCI-101")).toBeInTheDocument();
      expect(screen.queryByTestId("admin-room-row-ADM-201")).not.toBeInTheDocument();
    });
    await act(async () => {
      slowFilterDeferred.resolve(jsonResponse([initialRooms[1]!]));
      await Promise.resolve();
    });
    expect(screen.getByTestId("admin-room-row-SCI-101")).toBeInTheDocument();
    expect(screen.queryByTestId("admin-room-row-ADM-201")).not.toBeInTheDocument();

    // Création de salle avec equipmentIds: [] (et gestion doublon 409)
    await user.click(screen.getByTestId("admin-add-room-btn"));
    const createDialog = screen.getByRole("dialog");
    await user.type(within(createDialog).getByLabelText("Code salle"), "SCI-101");
    await user.type(within(createDialog).getByLabelText("Nom de la salle"), "Doublon");
    await user.type(within(createDialog).getByLabelText("Bâtiment"), "Sciences");
    await user.type(within(createDialog).getByLabelText("Capacité"), "20");
    await user.click(screen.getByTestId("admin-room-modal-submit"));
    await waitFor(() => {
      expect(screen.getByTestId("admin-room-modal-error")).toHaveTextContent("déjà ce code");
    });

    const codeInput = within(createDialog).getByLabelText("Code salle");
    await user.clear(codeInput);
    await user.type(codeInput, "SCI-401");
    await user.click(screen.getByTestId("admin-room-modal-submit"));
    await waitFor(() => {
      expect(screen.getByTestId("admin-feedback")).toHaveTextContent("SCI-401");
      expect(screen.getByTestId("admin-room-row-SCI-401")).toBeInTheDocument();
    });
    expect(sentCreateBodies.at(-1)).toEqual({
      code: "SCI-401",
      name: "Doublon",
      building: "Sciences",
      capacity: 20,
      active: true,
      equipmentIds: [],
    });

    // PATCH partiel minimal sur SCI-101 (capacité 40 -> 55 et retrait Projecteur -> equipmentIds: [])
    await user.click(
      within(screen.getByTestId("admin-room-row-SCI-101")).getByRole("button", { name: "Modifier" })
    );
    const editDialog = screen.getByRole("dialog");
    const capInput = within(editDialog).getByLabelText("Capacité");
    await user.clear(capInput);
    await user.type(capInput, "55");
    await user.click(within(editDialog).getByLabelText("Projecteur"));
    await user.click(screen.getByTestId("admin-room-modal-submit"));

    await waitFor(() => {
      expect(screen.getByTestId("admin-feedback")).toHaveTextContent("SCI-101");
    });
    expect(sentPatchBodies[0]).toEqual({ capacity: 55, equipmentIds: [] });
    expect("is_active" in sentPatchBodies[0]!).toBe(false);

    // Désactivation de SCI-101 -> PATCH strict { active: false } et le filtre ACTIVE est préservé
    await user.click(
      within(screen.getByTestId("admin-room-row-SCI-101")).getByRole("button", {
        name: "Désactiver",
      })
    );
    await user.click(screen.getByTestId("admin-confirm-toggle-room-btn"));
    await waitFor(() => {
      expect(screen.getByTestId("admin-feedback")).toHaveTextContent("désactivée");
    });
    expect(sentPatchBodies[1]).toEqual({ active: false });
    // Filtre ACTIVE préservé : SCI-101 n'apparaît plus sous le filtre Actives uniquement
    await waitFor(() => {
      expect(screen.queryByTestId("admin-room-row-SCI-101")).not.toBeInTheDocument();
    });
  });

  it("gère les réservations admin (filtres [from, to), révocation préservant le titulaire, motif <= 1000) et les équipements (création, doublon 409, renommage, conflit suppression 409)", async () => {
    const user = userEvent.setup();
    const sentRevokeBodies: Record<string, unknown>[] = [];
    let currentEquipments: EquipmentSummary[] = [{ id: EQ_PROJ, name: "Projecteur" }];
    let currentReservations: AdminReservationResponse[] = [
      {
        id: RES_ACTIVE_ID,
        roomId: ROOM_SCI,
        roomCode: "SCI-101",
        roomName: "Salle Lavoisier",
        roomBuilding: "Sciences",
        userId: USER_STUDENT_ID,
        userFullName: "Étudiant Démo",
        userEmail: "student.demo@smartcampus.test",
        startAt: "2027-06-08T08:00:00Z",
        endAt: "2027-06-15T08:00:00Z",
        status: "CONFIRMED",
        displayStatus: "CONFIRMED",
        createdAt: "2027-01-04T08:00:00Z",
        cancelledAt: null,
        revokedAt: null,
        revokedBy: null,
        revocationReason: null,
      },
    ];

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "tok-admin-res-eq",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: ADMIN_USER,
        });
      }
      if (url.startsWith("/api/admin/rooms")) {
        return jsonResponse([
          {
            id: ROOM_SCI,
            code: "SCI-101",
            name: "Salle Lavoisier",
            building: "Sciences",
            capacity: 40,
            active: true,
            equipmentIds: [EQ_PROJ],
            equipments: [{ id: EQ_PROJ, name: "Projecteur" }],
          },
        ]);
      }
      if (url === "/api/admin/users") {
        return jsonResponse([ADMIN_USER, STUDENT_USER]);
      }
      if (url.startsWith("/api/admin/reservations") && method === "GET") {
        return jsonResponse(currentReservations);
      }
      if (url === `/api/admin/reservations/${RES_ACTIVE_ID}/revoke` && method === "PATCH") {
        const body = JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown>;
        sentRevokeBodies.push(body);
        currentReservations = currentReservations.map((r) =>
          r.id === RES_ACTIVE_ID
            ? {
                ...r,
                status: "REVOKED",
                displayStatus: "REVOKED",
                revokedBy: ADMIN_USER.id,
                revokedAt: "2027-01-05T09:00:00Z",
                revocationReason: typeof body.reason === "string" ? body.reason : null,
              }
            : r
        );
        // Réponse backend = ReservationResponse (sans userFullName ni userEmail !)
        return jsonResponse({
          id: RES_ACTIVE_ID,
          roomId: ROOM_SCI,
          roomCode: "SCI-101",
          roomName: "Salle Lavoisier",
          roomBuilding: "Sciences",
          userId: USER_STUDENT_ID,
          startAt: "2027-06-08T08:00:00Z",
          endAt: "2027-06-15T08:00:00Z",
          status: "REVOKED",
          displayStatus: "REVOKED",
          createdAt: "2027-01-04T08:00:00Z",
          cancelledAt: null,
          revokedBy: ADMIN_USER.id,
          revokedAt: "2027-01-05T09:00:00Z",
          revocationReason: typeof body.reason === "string" ? body.reason : null,
        });
      }
      if (url === "/api/equipment" && method === "GET") {
        return jsonResponse(currentEquipments);
      }
      if (url === "/api/equipment" && method === "POST") {
        const body = JSON.parse(String(init?.body ?? "{}")) as { name: string };
        if (currentEquipments.some((e) => e.name === body.name)) {
          return jsonResponse({ status: 409, message: "Un équipement porte déjà ce nom." }, 409);
        }
        const created = { id: EQ_HDMI, name: body.name };
        currentEquipments = [...currentEquipments, created];
        return jsonResponse(created, 201);
      }
      if (url === `/api/equipment/${EQ_HDMI}` && method === "PUT") {
        const body = JSON.parse(String(init?.body ?? "{}")) as { name: string };
        currentEquipments = currentEquipments.map((e) =>
          e.id === EQ_HDMI ? { ...e, name: body.name } : e
        );
        return jsonResponse({ id: EQ_HDMI, name: body.name }, 200);
      }
      if (url === `/api/equipment/${EQ_PROJ}` && method === "DELETE") {
        return jsonResponse(
          { status: 409, message: "Cet équipement est encore associé à une salle." },
          409
        );
      }
      if (url === `/api/equipment/${EQ_HDMI}` && method === "DELETE") {
        currentEquipments = currentEquipments.filter((e) => e.id !== EQ_HDMI);
        return new Response(null, { status: 204 });
      }
      return jsonResponse({}, 404);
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

    await screen.findByTestId("admin-tab-reservations");

    // Onglet Réservations : filtres avancés Période + validation intervalle invalide [from, to) + status vs displayStatus
    const requestedReservationUrls: string[] = [];
    const origImpl = fetchMock.getMockImplementation()!;
    fetchMock.mockImplementation(async (input, init) => {
      const url = String(input);
      if (url.startsWith("/api/admin/reservations") && (init?.method ?? "GET") === "GET") {
        requestedReservationUrls.push(url);
      }
      return origImpl(input, init);
    });

    await user.click(screen.getByTestId("admin-tab-reservations"));
    await screen.findByTestId(`admin-res-row-${RES_ACTIVE_ID}`);

    // Les filtres avancés (Titulaire, Statut brut, Période) sont repliés par défaut
    expect(screen.queryByLabelText("Date de début")).not.toBeInTheDocument();
    await user.click(screen.getByTestId("admin-res-advanced-toggle"));
    expect(screen.getByText("Période")).toBeInTheDocument();
    expect(
      screen.getByText(/chevauchent la période choisie et exclut la borne de fin/i)
    ).toBeInTheDocument();

    // Validation intervalle invalide [from, to)
    await user.type(screen.getByLabelText("Date de début"), "2027-06-15");
    await user.type(screen.getByLabelText("Date de fin"), "2027-06-10");
    await user.click(screen.getByTestId("admin-res-filter-submit"));
    expect(screen.getByTestId("admin-res-filter-error")).toHaveTextContent("strictement antérieure");

    // Préserve la distinction des paramètres displayStatus et status
    await user.clear(screen.getByLabelText("Date de début"));
    await user.clear(screen.getByLabelText("Date de fin"));
    await user.selectOptions(screen.getByLabelText("Statut"), "CONFIRMED");
    await user.selectOptions(screen.getByLabelText("Statut brut (base)"), "CONFIRMED");
    await user.click(screen.getByTestId("admin-res-filter-submit"));
    await waitFor(() => {
      expect(requestedReservationUrls.at(-1)).toContain("status=CONFIRMED");
      expect(requestedReservationUrls.at(-1)).toContain("displayStatus=CONFIRMED");
    });

    // Révocation avec motif -> préserve Étudiant Démo et affiche le motif
    const resRow = screen.getByTestId(`admin-res-row-${RES_ACTIVE_ID}`);
    await user.click(within(resRow).getByRole("button", { name: "Révoquer" }));
    const revokeDialog = screen.getByRole("dialog");
    expect(within(revokeDialog).getByText("Étudiant Démo")).toBeInTheDocument();
    await user.type(
      within(revokeDialog).getByLabelText("Motif de révocation (facultatif)"),
      "Maintenance sécurité"
    );
    await user.click(screen.getByTestId("admin-confirm-revoke-btn"));

    await waitFor(() => {
      expect(screen.getByTestId(`admin-res-row-${RES_ACTIVE_ID}`)).toHaveTextContent("Révoquée");
      expect(screen.getByTestId(`admin-res-row-${RES_ACTIVE_ID}`)).toHaveTextContent("Étudiant Démo");
      expect(screen.getByTestId(`admin-res-row-${RES_ACTIVE_ID}`)).toHaveTextContent(
        "Maintenance sécurité"
      );
    });
    expect(sentRevokeBodies[0]).toEqual({ reason: "Maintenance sécurité" });

    // Onglet Équipements : doublon 409, création, renommage, conflit suppression 409, suppression 204
    await user.click(screen.getByTestId("admin-tab-equipments"));
    await screen.findByTestId(`admin-eq-row-${EQ_PROJ}`);

    await user.click(screen.getByTestId("admin-add-equipment-btn"));
    await user.type(screen.getByLabelText("Nom de l'équipement"), "Projecteur");
    await user.click(screen.getByTestId("admin-eq-modal-submit"));
    await waitFor(() => {
      expect(screen.getByTestId("admin-eq-modal-error")).toHaveTextContent("déjà ce nom");
    });

    const eqInput = screen.getByLabelText("Nom de l'équipement");
    await user.clear(eqInput);
    await user.type(eqInput, "Caméra 4K");
    await user.click(screen.getByTestId("admin-eq-modal-submit"));
    await waitFor(() => {
      expect(screen.getByTestId(`admin-eq-row-${EQ_HDMI}`)).toHaveTextContent("Caméra 4K");
    });

    // Renommer
    await user.click(
      within(screen.getByTestId(`admin-eq-row-${EQ_HDMI}`)).getByRole("button", {
        name: "Renommer",
      })
    );
    const renameInput = screen.getByLabelText("Nom de l'équipement");
    await user.clear(renameInput);
    await user.type(renameInput, "Caméra UHD");
    await user.click(screen.getByTestId("admin-eq-modal-submit"));
    await waitFor(() => {
      expect(screen.getByTestId(`admin-eq-row-${EQ_HDMI}`)).toHaveTextContent("Caméra UHD");
    });

    // Conflit suppression 409 sur équipement associé (Projecteur)
    await user.click(
      within(screen.getByTestId(`admin-eq-row-${EQ_PROJ}`)).getByRole("button", {
        name: "Supprimer",
      })
    );
    await user.click(screen.getByTestId("admin-confirm-delete-eq-btn"));
    await waitFor(() => {
      expect(screen.getByTestId("admin-eq-delete-error")).toHaveTextContent("associé à une salle");
    });
    await user.click(within(screen.getByRole("dialog")).getByRole("button", { name: "Annuler" }));

    // Suppression 204 sur équipement libre (Caméra UHD)
    await user.click(
      within(screen.getByTestId(`admin-eq-row-${EQ_HDMI}`)).getByRole("button", {
        name: "Supprimer",
      })
    );
    await user.click(screen.getByTestId("admin-confirm-delete-eq-btn"));
    await waitFor(() => {
      expect(screen.queryByTestId(`admin-eq-row-${EQ_HDMI}`)).not.toBeInTheDocument();
    });
  });

  it("purge les données admin lors du changement de compte vers STUDENT (refus 403)", async () => {
    const user = userEvent.setup();

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const auth = new Headers(init?.headers).get("Authorization");
      if (url.endsWith("/api/auth/login")) {
        const body = JSON.parse(String(init?.body ?? "{}")) as { email: string };
        const isAdmin = body.email === ADMIN_USER.email;
        return jsonResponse({
          token: isAdmin ? "tok-a" : "tok-s",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: isAdmin ? ADMIN_USER : STUDENT_USER,
        });
      }
      if (url.endsWith("/api/auth/logout")) {
        return new Response(null, { status: 204 });
      }
      if (auth === "Bearer tok-s" && url.startsWith("/api/admin/")) {
        return jsonResponse({ status: 403, message: "Accès réservé aux administrateurs." }, 403);
      }
      if (url.startsWith("/api/admin/rooms")) {
        return jsonResponse([
          {
            id: ROOM_SCI,
            code: "SCI-101",
            name: "Salle Confidentielle Admin",
            building: "Sciences",
            capacity: 40,
            active: true,
            equipmentIds: [],
            equipments: [],
          },
        ]);
      }
      if (url.startsWith("/api/admin/reservations")) return jsonResponse([]);
      if (url === "/api/admin/users") return jsonResponse([]);
      if (url === "/api/equipment") return jsonResponse([]);
      return jsonResponse({}, 404);
    });

    function AccountSwitchHarness() {
      const { logout, loginWithCredentials } = useSmartCampus();
      return (
        <div>
          <button type="button" onClick={() => void logout()}>
            do-logout
          </button>
          <button
            type="button"
            onClick={() => void loginWithCredentials(STUDENT_USER.email, "SyntheticPassword1!")}
          >
            login-student
          </button>
          <AdminDashboardPage />
        </div>
      );
    }

    const client = await createLoggedInClient(fetchMock, ADMIN_USER);
    render(
      <SmartCampusProvider
        mode="api"
        authClient={client}
        initialApiUser={ADMIN_USER}
        initialNow={new Date("2027-01-04T08:00:00Z")}
      >
        <AccountSwitchHarness />
      </SmartCampusProvider>
    );

    await screen.findByTestId("admin-room-row-SCI-101");

    await user.click(screen.getByRole("button", { name: "do-logout" }));
    await user.click(screen.getByRole("button", { name: "login-student" }));

    await waitFor(() => {
      expect(screen.getByTestId("access-denied-view")).toBeInTheDocument();
    });
    expect(screen.queryByText("Salle Confidentielle Admin")).not.toBeInTheDocument();
  });

  it("efface la bannière de succès au changement d'onglet, gère la navigation clavier des onglets, les filtres repliables sur mobile et la protection contre les doubles clics / erreurs réseau (UI-05B)", async () => {
    const user = userEvent.setup();
    let roomsGetAttempt = 0;
    let createRoomCalls = 0;
    const createRoomDeferred = createDeferred<Response>();

    // Simule un viewport mobile (<= 767 px) via matchMedia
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

    try {
      const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
        const url = String(input);
        const method = init?.method ?? "GET";
        if (url.endsWith("/api/auth/login")) {
          return jsonResponse({
            token: "tok-admin-ui05b",
            tokenType: "Bearer",
            expiresAt: "2027-12-31T23:59:59Z",
            user: ADMIN_USER,
          });
        }
        if (url === "/api/admin/rooms" && method === "GET") {
          roomsGetAttempt += 1;
          // 1er appel sonde /admin -> 200 ; 2e appel (loadRooms) -> simule erreur réseau temporaire ; suivants -> 200
          if (roomsGetAttempt === 2) {
            throw new TypeError("Failed to fetch");
          }
          return jsonResponse([
            {
              id: ROOM_SCI,
              code: "SCI-101",
              name: "Salle Lavoisier",
              building: "Sciences",
              capacity: 40,
              active: true,
              equipmentIds: [EQ_PROJ],
              equipments: [{ id: EQ_PROJ, name: "Projecteur" }],
            },
          ]);
        }
        if (url.startsWith("/api/admin/rooms") && method === "GET") {
          return jsonResponse([]);
        }
        if (url === "/api/admin/rooms" && method === "POST") {
          createRoomCalls += 1;
          return createRoomDeferred.promise;
        }
        if (url.startsWith("/api/admin/reservations")) {
          return jsonResponse([]);
        }
        if (url === "/api/equipment") {
          return jsonResponse([{ id: EQ_PROJ, name: "Projecteur" }]);
        }
        if (url === "/api/admin/users") {
          return jsonResponse([ADMIN_USER]);
        }
        return jsonResponse({}, 404);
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

      // Récupération après erreur réseau sur le chargement des salles
      await waitFor(() => {
        expect(screen.getByText("Impossible de charger les salles")).toBeInTheDocument();
      });
      await user.click(screen.getByRole("button", { name: /Réessayer/i }));
      await waitFor(() => {
        expect(screen.getByTestId("admin-room-row-SCI-101")).toBeInTheDocument();
      });

      // Sur mobile, les filtres Salles sont repliés par défaut puis dépliables avec compteur d'actifs
      const roomsToggle = screen.getByTestId("admin-rooms-filters-toggle");
      expect(roomsToggle).toHaveAttribute("aria-expanded", "false");
      expect(screen.queryByLabelText("Nom de salle")).not.toBeInTheDocument();

      await user.click(roomsToggle);
      expect(roomsToggle).toHaveAttribute("aria-expanded", "true");
      await user.selectOptions(screen.getByLabelText("État d'activation"), "ACTIVE");
      expect(roomsToggle).toHaveTextContent("Filtres (1 actif)");

      // Double clic protégé lors de la création d'une salle
      await user.click(screen.getByTestId("admin-add-room-btn"));
      const dialog = screen.getByRole("dialog");
      await user.type(within(dialog).getByLabelText("Code salle"), "SCI-999");
      await user.type(within(dialog).getByLabelText("Nom de la salle"), "Salle Test Double");
      await user.type(within(dialog).getByLabelText("Bâtiment"), "Sciences");
      await user.type(within(dialog).getByLabelText("Capacité"), "30");

      const submitBtn = screen.getByTestId("admin-room-modal-submit");
      await user.click(submitBtn);
      await user.click(submitBtn);
      expect(createRoomCalls).toBe(1);

      await act(async () => {
        createRoomDeferred.resolve(
          jsonResponse(
            {
              id: "88888888-8888-4888-8888-888888888888",
              code: "SCI-999",
              name: "Salle Test Double",
              building: "Sciences",
              capacity: 30,
              active: true,
              equipmentIds: [],
              equipments: [],
            },
            201
          )
        );
        await Promise.resolve();
      });

      await waitFor(() => {
        expect(screen.getByTestId("admin-feedback")).toHaveTextContent("SCI-999");
      });

      // Navigation clavier (ArrowRight) : change d'onglet, déplace le focus ET efface la bannière de succès précédente
      const roomsTab = screen.getByTestId("admin-tab-rooms");
      roomsTab.focus();
      await user.keyboard("{ArrowRight}");
      const reservationsTab = screen.getByTestId("admin-tab-reservations");
      expect(reservationsTab).toHaveAttribute("aria-selected", "true");
      expect(document.activeElement).toBe(reservationsTab);
      expect(screen.queryByTestId("admin-feedback")).not.toBeInTheDocument();

      // Revenir sur Salles au clavier (ArrowLeft) : la bannière ne réapparaît pas
      await user.keyboard("{ArrowLeft}");
      expect(roomsTab).toHaveAttribute("aria-selected", "true");
      expect(document.activeElement).toBe(roomsTab);
      expect(screen.queryByTestId("admin-feedback")).not.toBeInTheDocument();
    } finally {
      Object.defineProperty(window, "matchMedia", {
        writable: true,
        configurable: true,
        value: originalMatchMedia,
      });
    }
  });
});
