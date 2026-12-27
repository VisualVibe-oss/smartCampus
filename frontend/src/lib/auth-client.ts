import {
  buildAdminReservationsQueryParams,
  buildAdminRoomsQueryParams,
  buildRoomFullPayload,
  buildEquipmentPayload,
  buildRevokePayload,
  buildUserCreatePayload,
  buildUserUpdatePayload,
  parseAdminReservationList,
  parseAdminRoomList,
  parseAdminUserList,
  parseEquipmentResponse,
  parseUserList,
  parseUserResponse,
  type AdminReservationSearchFilters,
  type AdminRoomSearchFilters,
  type AdminUserFormInput,
} from "@/lib/admin-api";
import {
  ApiBoundaryError,
  type AdminAccessCheckResult,
  type CsrfTokenResponse,
} from "@/lib/api-boundary";
import type { AuthProtocolMode } from "@/lib/env";
import {
  buildReservationCreatePayload,
  parseReservationList,
  parseReservationResponse,
} from "@/lib/reservations-api";
import {
  buildRoomSearchQueryParams,
  parseEquipmentList,
  parseRoomAvailability,
  parseRoomCatalogueList,
  parseRoomDetail,
  type RoomSearchFilters,
} from "@/lib/rooms-api";
import type {
  AdminReservationResponse,
  ApiErrorResponse,
  EquipmentSummary,
  LoginRequest,
  LoginResponse,
  ReservationCreateRequest,
  ReservationResponse,
  ReservationRevokeRequest,
  RoomAvailabilityResponse,
  RoomCatalogueResponse,
  RoomCreateRequest,
  RoomPatchRequest,
  RoomResponse,
  RoomUpdateRequest,
  UserResponse,
} from "@/types/contracts";

const GENERIC_INVALID_CREDENTIALS_MSG = "Adresse e-mail ou mot de passe incorrect.";
const GENERIC_NETWORK_ERROR_MSG =
  "Impossible de joindre le serveur SmartCampus. Vérifie que le backend est accessible puis réessaie.";
const GENERIC_SERVER_ERROR_MSG =
  "Le serveur SmartCampus a rencontré une erreur temporaire. Réessaie dans quelques instants.";
const SESSION_EXPIRED_MSG = "Ta session a expiré ou n'est plus valide. Reconnecte-toi pour continuer.";
const FORBIDDEN_DEFAULT_MSG =
  "Accès refusé : tu ne disposes pas des droits nécessaires pour cette opération.";

export interface SmartCampusAuthClientOptions {
  baseUrl?: string;
  protocol?: AuthProtocolMode;
  fetchImpl?: typeof fetch;
  now?: () => number;
}

interface ParsedErrorBody {
  message?: string;
  details?: Record<string, string>;
}

function isObjectRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function isAbortError(error: unknown): boolean {
  return (
    (error instanceof DOMException && error.name === "AbortError") ||
    (error instanceof Error && error.name === "AbortError")
  );
}

function parseLoginResponse(payload: unknown): LoginResponse {
  if (!isObjectRecord(payload)) {
    throw new ApiBoundaryError(
      "Réponse d'authentification invalide reçue du serveur.",
      502,
      "SERVER_ERROR"
    );
  }
  const { token, tokenType, expiresAt, user } = payload;
  if (
    typeof token !== "string" ||
    !token.trim() ||
    typeof expiresAt !== "string" ||
    Number.isNaN(Date.parse(expiresAt))
  ) {
    throw new ApiBoundaryError(
      "Contrat LoginResponse inattendu reçu du serveur.",
      502,
      "SERVER_ERROR"
    );
  }
  if (tokenType !== "Bearer") {
    throw new ApiBoundaryError(
      "Type de jeton d'authentification non pris en charge.",
      502,
      "SERVER_ERROR"
    );
  }
  return {
    token,
    tokenType: "Bearer",
    expiresAt,
    user: parseUserResponse(user),
  };
}

function parseCsrfResponse(payload: unknown): CsrfTokenResponse {
  if (!isObjectRecord(payload)) {
    throw new ApiBoundaryError("Réponse CSRF invalide reçue du serveur.", 502, "SERVER_ERROR");
  }
  const { headerName, parameterName, token } = payload;
  if (
    typeof headerName !== "string" ||
    !headerName.trim() ||
    typeof token !== "string" ||
    !token.trim()
  ) {
    throw new ApiBoundaryError("Jeton CSRF manquant dans la réponse serveur.", 502, "SERVER_ERROR");
  }
  return {
    headerName,
    parameterName: typeof parameterName === "string" ? parameterName : "_csrf",
    token,
  };
}

async function readErrorBody(response: Response): Promise<ParsedErrorBody> {
  try {
    const contentType = response.headers.get("content-type") ?? "";
    if (!contentType.includes("application/json")) {
      return {};
    }
    const raw = (await response.json()) as Partial<ApiErrorResponse>;
    const details = isObjectRecord(raw.details)
      ? Object.fromEntries(
          Object.entries(raw.details).filter(
            (entry): entry is [string, string] => typeof entry[1] === "string"
          )
        )
      : {};
    return {
      message:
        typeof raw.message === "string" && raw.message.trim() ? raw.message.trim() : undefined,
      details,
    };
  } catch {
    return {};
  }
}

/**
 * Client HTTP authentifié strictement aligné sur Spring Boot (`AuthController`,
 * `RoomController`, `EquipmentController`, `AdminController` et `SecurityConfig`).
 */
export class SmartCampusAuthClient {
  private readonly baseUrl: string;
  private readonly protocol: AuthProtocolMode;
  private readonly fetchImpl: typeof fetch;
  private readonly nowFn: () => number;

  private accessToken: string | null = null;
  private expiresAtMs: number | null = null;
  private sessionGeneration = 0;
  private refreshInFlight: Promise<LoginResponse> | null = null;

  constructor(options: SmartCampusAuthClientOptions = {}) {
    this.baseUrl = (options.baseUrl ?? "").replace(/\/+$/, "");
    this.protocol = options.protocol ?? "opaque";
    this.fetchImpl = options.fetchImpl ?? ((input, init) => globalThis.fetch(input, init));
    this.nowFn = options.now ?? (() => Date.now());
  }

  getProtocol(): AuthProtocolMode {
    return this.protocol;
  }

  getSessionGeneration(): number {
    return this.sessionGeneration;
  }

  hasActiveToken(): boolean {
    if (!this.accessToken) {
      return false;
    }
    if (this.expiresAtMs !== null && this.nowFn() >= this.expiresAtMs) {
      return false;
    }
    return true;
  }

  getExpiresAtIso(): string | null {
    return this.expiresAtMs === null ? null : new Date(this.expiresAtMs).toISOString();
  }

  clearSession(): number {
    this.sessionGeneration += 1;
    this.accessToken = null;
    this.expiresAtMs = null;
    this.refreshInFlight = null;
    return this.sessionGeneration;
  }

  private buildUrl(path: string): string {
    return `${this.baseUrl}${path}`;
  }

  private async safeFetch(path: string, init: RequestInit): Promise<Response> {
    try {
      return await this.fetchImpl(this.buildUrl(path), init);
    } catch (error) {
      if (isAbortError(error)) {
        throw error;
      }
      throw new ApiBoundaryError(GENERIC_NETWORK_ERROR_MSG, 0, "NETWORK_ERROR");
    }
  }

  private async fetchCsrfToken(): Promise<CsrfTokenResponse> {
    const response = await this.safeFetch("/api/auth/csrf", {
      method: "GET",
      credentials: "include",
      headers: {
        Accept: "application/json",
      },
    });
    if (!response.ok) {
      const body = await readErrorBody(response);
      if (response.status >= 500) {
        throw new ApiBoundaryError(GENERIC_SERVER_ERROR_MSG, response.status, "SERVER_ERROR");
      }
      throw new ApiBoundaryError(
        body.message ?? "Impossible d'initialiser la protection CSRF.",
        response.status,
        response.status === 403 ? "FORBIDDEN" : "UNAUTHORIZED"
      );
    }
    const payload = await response.json();
    return parseCsrfResponse(payload);
  }

  async login(request: LoginRequest): Promise<LoginResponse> {
    const generationBefore = this.sessionGeneration;
    const headers: Record<string, string> = {
      Accept: "application/json",
      "Content-Type": "application/json",
    };

    let credentials: RequestCredentials = "same-origin";
    if (this.protocol === "jwt") {
      const csrf = await this.fetchCsrfToken();
      headers[csrf.headerName] = csrf.token;
      credentials = "include";
    }

    const response = await this.safeFetch("/api/auth/login", {
      method: "POST",
      credentials,
      headers,
      body: JSON.stringify({
        email: request.email.trim(),
        password: request.password,
      }),
    });

    if (!response.ok) {
      const body = await readErrorBody(response);
      if (response.status === 401) {
        throw new ApiBoundaryError(
          body.message ?? GENERIC_INVALID_CREDENTIALS_MSG,
          401,
          "UNAUTHORIZED"
        );
      }
      if (response.status === 403) {
        throw new ApiBoundaryError(
          body.message ?? "Ce compte est désactivé ou l'origine n'est pas autorisée.",
          403,
          "FORBIDDEN"
        );
      }
      if (response.status === 400) {
        throw new ApiBoundaryError(
          body.message ?? "Les données fournies sont invalides.",
          400,
          "BAD_REQUEST",
          body.details
        );
      }
      if (response.status >= 500) {
        throw new ApiBoundaryError(GENERIC_SERVER_ERROR_MSG, response.status, "SERVER_ERROR");
      }
      throw new ApiBoundaryError(
        body.message ?? "Impossible de procéder à la connexion.",
        response.status,
        "SERVER_ERROR"
      );
    }

    const parsed = parseLoginResponse(await response.json());

    if (this.sessionGeneration !== generationBefore) {
      throw new ApiBoundaryError("Session annulée pendant la connexion.", 401, "UNAUTHORIZED");
    }

    this.sessionGeneration += 1;
    this.accessToken = parsed.token;
    this.expiresAtMs = Date.parse(parsed.expiresAt);
    return parsed;
  }

  async refreshJwtSession(): Promise<LoginResponse> {
    if (this.protocol !== "jwt") {
      throw new ApiBoundaryError(SESSION_EXPIRED_MSG, 401, "SESSION_EXPIRED");
    }
    if (this.refreshInFlight) {
      return this.refreshInFlight;
    }

    const generationAtStart = this.sessionGeneration;

    const runRefresh = (async (): Promise<LoginResponse> => {
      try {
        const csrf = await this.fetchCsrfToken();
        if (this.sessionGeneration !== generationAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }

        const response = await this.safeFetch("/api/auth/refresh", {
          method: "POST",
          credentials: "include",
          headers: {
            Accept: "application/json",
            [csrf.headerName]: csrf.token,
          },
        });

        if (this.sessionGeneration !== generationAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }

        if (!response.ok) {
          this.clearSession();
          throw new ApiBoundaryError(SESSION_EXPIRED_MSG, response.status, "SESSION_EXPIRED");
        }

        const parsed = parseLoginResponse(await response.json());
        if (this.sessionGeneration !== generationAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }

        this.accessToken = parsed.token;
        this.expiresAtMs = Date.parse(parsed.expiresAt);
        return parsed;
      } catch (error) {
        if (error instanceof ApiBoundaryError && error.code === "NETWORK_ERROR") {
          throw error;
        }
        if (this.sessionGeneration === generationAtStart) {
          this.clearSession();
        }
        throw error;
      } finally {
        this.refreshInFlight = null;
      }
    })();

    this.refreshInFlight = runRefresh;
    return runRefresh;
  }

  async authenticatedRequest(
    path: string,
    init: {
      method?: "GET" | "HEAD" | "POST" | "PUT" | "PATCH" | "DELETE";
      body?: string;
      signal?: AbortSignal;
    } = {}
  ): Promise<Response> {
    const method = init.method ?? "GET";
    const isSafeRead = method === "GET" || method === "HEAD";
    const generationAtStart = this.sessionGeneration;

    if (!this.hasActiveToken()) {
      // Avant l'envoi initial, un jeton JWT expiré peut être renouvelé proprement via cookie HttpOnly
      // sans jamais rejouer une mutation déjà envoyée après un HTTP 401.
      if (this.protocol === "jwt" && this.accessToken !== null) {
        await this.refreshJwtSession();
      } else {
        this.clearSession();
        throw new ApiBoundaryError(SESSION_EXPIRED_MSG, 401, "SESSION_EXPIRED");
      }
    }

    const sendWithCurrentToken = async (): Promise<Response> => {
      if (!this.accessToken || this.sessionGeneration !== generationAtStart) {
        throw new ApiBoundaryError(SESSION_EXPIRED_MSG, 401, "SESSION_EXPIRED");
      }
      const headers: Record<string, string> = {
        Accept: "application/json",
        Authorization: `Bearer ${this.accessToken}`,
      };
      if (init.body !== undefined) {
        headers["Content-Type"] = "application/json";
      }
      return this.safeFetch(path, {
        method,
        credentials: this.protocol === "jwt" ? "include" : "same-origin",
        headers,
        body: init.body,
        signal: init.signal,
      });
    };

    let response = await sendWithCurrentToken();

    if (this.sessionGeneration !== generationAtStart) {
      throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
    }

    if (response.status === 403) {
      const body = await readErrorBody(response);
      throw new ApiBoundaryError(body.message ?? FORBIDDEN_DEFAULT_MSG, 403, "FORBIDDEN");
    }

    if (response.status === 401) {
      if (this.protocol === "jwt" && isSafeRead) {
        await this.refreshJwtSession();
        if (this.sessionGeneration !== generationAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        response = await sendWithCurrentToken();
        if (this.sessionGeneration !== generationAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        if (response.status === 403) {
          const body = await readErrorBody(response);
          throw new ApiBoundaryError(body.message ?? FORBIDDEN_DEFAULT_MSG, 403, "FORBIDDEN");
        }
      }

      if (response.status === 401) {
        this.clearSession();
        const body = await readErrorBody(response);
        throw new ApiBoundaryError(body.message ?? SESSION_EXPIRED_MSG, 401, "SESSION_EXPIRED");
      }
    }

    return response;
  }

  private async throwMappedError(response: Response, fallbackMessage: string): Promise<never> {
    const body = await readErrorBody(response);
    if (response.status === 400) {
      throw new ApiBoundaryError(
        body.message ?? "Les paramètres fournis sont invalides.",
        400,
        "BAD_REQUEST",
        body.details
      );
    }
    if (response.status === 404) {
      throw new ApiBoundaryError(body.message ?? "Ressource introuvable.", 404, "NOT_FOUND");
    }
    if (response.status === 409) {
      throw new ApiBoundaryError(body.message ?? "Conflit détecté.", 409, "CONFLICT");
    }
    if (response.status >= 500) {
      throw new ApiBoundaryError(GENERIC_SERVER_ERROR_MSG, response.status, "SERVER_ERROR");
    }
    throw new ApiBoundaryError(body.message ?? fallbackMessage, response.status, "SERVER_ERROR");
  }

  async fetchCurrentUser(): Promise<UserResponse> {
    const response = await this.authenticatedRequest("/api/auth/me", { method: "GET" });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de vérifier la session courante.");
    }
    return parseUserResponse(await response.json());
  }

  async verifyAdminReadAccess(): Promise<AdminAccessCheckResult> {
    const endpoint = "/api/admin/rooms";
    const response = await this.authenticatedRequest(endpoint, { method: "GET" });
    if (!response.ok) {
      await this.throwMappedError(
        response,
        "Impossible de vérifier les droits d'administration."
      );
    }
    return {
      authorized: true,
      status: response.status,
      endpoint,
      checkedAt: new Date(this.nowFn()).toISOString(),
    };
  }

  async fetchCatalogueRooms(
    filters?: Partial<RoomSearchFilters>,
    signal?: AbortSignal
  ): Promise<RoomCatalogueResponse[]> {
    const params = filters ? buildRoomSearchQueryParams(filters) : new URLSearchParams();
    const qs = params.toString();
    const path = qs ? `/api/rooms?${qs}` : "/api/rooms";
    const response = await this.authenticatedRequest(path, { method: "GET", signal });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de charger le catalogue des salles.");
    }
    return parseRoomCatalogueList(await response.json());
  }

  async fetchEquipments(signal?: AbortSignal): Promise<EquipmentSummary[]> {
    const response = await this.authenticatedRequest("/api/equipment", { method: "GET", signal });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de charger la liste des équipements.");
    }
    return parseEquipmentList(await response.json());
  }

  async fetchEquipmentById(id: string, signal?: AbortSignal): Promise<EquipmentSummary> {
    const response = await this.authenticatedRequest(
      `/api/equipment/${encodeURIComponent(id)}`,
      { method: "GET", signal }
    );
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de charger cet équipement.");
    }
    return parseEquipmentResponse(await response.json());
  }

  async fetchRoomDetail(id: string, signal?: AbortSignal): Promise<RoomResponse> {
    const response = await this.authenticatedRequest(`/api/rooms/${encodeURIComponent(id)}`, {
      method: "GET",
      signal,
    });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de charger la fiche de cette salle.");
    }
    return parseRoomDetail(await response.json());
  }

  async fetchRoomAvailability(
    id: string,
    startAtIso: string,
    signal?: AbortSignal
  ): Promise<RoomAvailabilityResponse> {
    const params = new URLSearchParams({ startAt: startAtIso });
    const response = await this.authenticatedRequest(
      `/api/rooms/${encodeURIComponent(id)}/availability?${params.toString()}`,
      { method: "GET", signal }
    );
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de vérifier la disponibilité de la salle.");
    }
    return parseRoomAvailability(await response.json());
  }

  /**
   * Route historique `GET /api/reservations` : toutes les réservations pour ADMIN,
   * uniquement les siennes pour STUDENT/STAFF. Préférer `/api/admin/reservations`
   * (DTO enrichi) pour l'administration et `/api/reservations/me` pour l'espace personnel.
   */
  async fetchAllReservations(signal?: AbortSignal): Promise<ReservationResponse[]> {
    const response = await this.authenticatedRequest("/api/reservations", {
      method: "GET",
      signal,
    });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de charger les réservations.");
    }
    return parseReservationList(await response.json());
  }

  async fetchMyReservations(signal?: AbortSignal): Promise<ReservationResponse[]> {
    const response = await this.authenticatedRequest("/api/reservations/me", {
      method: "GET",
      signal,
    });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de charger tes réservations.");
    }
    return parseReservationList(await response.json());
  }

  async fetchReservationById(id: string, signal?: AbortSignal): Promise<ReservationResponse> {
    const response = await this.authenticatedRequest(
      `/api/reservations/${encodeURIComponent(id)}`,
      { method: "GET", signal }
    );
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de charger cette réservation.");
    }
    return parseReservationResponse(await response.json());
  }

  async createReservation(
    request: ReservationCreateRequest,
    signal?: AbortSignal
  ): Promise<ReservationResponse> {
    const strictPayload = buildReservationCreatePayload(request.roomId, request.startAt);
    const response = await this.authenticatedRequest("/api/reservations", {
      method: "POST",
      body: JSON.stringify(strictPayload),
      signal,
    });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de créer cette réservation.");
    }
    return parseReservationResponse(await response.json());
  }

  async cancelReservation(id: string, signal?: AbortSignal): Promise<ReservationResponse> {
    const response = await this.authenticatedRequest(
      `/api/reservations/${encodeURIComponent(id)}/cancel`,
      {
        method: "PATCH",
        signal,
      }
    );
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible d'annuler cette réservation.");
    }
    return parseReservationResponse(await response.json());
  }

  async fetchAdminRooms(
    filters?: Partial<AdminRoomSearchFilters>,
    signal?: AbortSignal
  ): Promise<RoomResponse[]> {
    const qs = buildAdminRoomsQueryParams(filters).toString();
    const path = qs ? `/api/admin/rooms?${qs}` : "/api/admin/rooms";
    const response = await this.authenticatedRequest(path, { method: "GET", signal });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de charger les salles d'administration.");
    }
    return parseAdminRoomList(await response.json());
  }

  async createAdminRoom(
    request: RoomCreateRequest,
    signal?: AbortSignal
  ): Promise<RoomResponse> {
    const bodyPayload: RoomCreateRequest = {
      code: request.code.trim(),
      name: request.name.trim(),
      building: request.building.trim(),
      capacity: request.capacity,
      ...(request.active !== undefined ? { active: request.active } : {}),
      equipmentIds: [...request.equipmentIds],
    };
    const response = await this.authenticatedRequest("/api/admin/rooms", {
      method: "POST",
      body: JSON.stringify(bodyPayload),
      signal,
    });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de créer cette salle.");
    }
    return parseRoomDetail(await response.json());
  }

  async patchAdminRoom(
    id: string,
    patch: RoomPatchRequest,
    signal?: AbortSignal
  ): Promise<RoomResponse> {
    const strictPatch: RoomPatchRequest = {};
    if (patch.code !== undefined) strictPatch.code = patch.code;
    if (patch.name !== undefined) strictPatch.name = patch.name;
    if (patch.building !== undefined) strictPatch.building = patch.building;
    if (patch.capacity !== undefined) strictPatch.capacity = patch.capacity;
    if (patch.active !== undefined) strictPatch.active = patch.active;
    if (patch.equipmentIds !== undefined) strictPatch.equipmentIds = [...patch.equipmentIds];

    if (Object.keys(strictPatch).length === 0) {
      throw new ApiBoundaryError("Au moins un champ à modifier doit être fourni.", 400, "BAD_REQUEST");
    }

    const response = await this.authenticatedRequest(
      `/api/admin/rooms/${encodeURIComponent(id)}`,
      {
        method: "PATCH",
        body: JSON.stringify(strictPatch),
        signal,
      }
    );
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de modifier cette salle.");
    }
    return parseRoomDetail(await response.json());
  }

  /**
   * Route historique/dupliquée `POST /api/rooms` (ADMIN), conservée pour
   * rétro-compatibilité avec `POST /api/admin/rooms`. Corps complet `RoomRequest`.
   */
  async createRoom(request: RoomCreateRequest, signal?: AbortSignal): Promise<RoomResponse> {
    const strictPayload = buildRoomFullPayload(request);
    const response = await this.authenticatedRequest("/api/rooms", {
      method: "POST",
      body: JSON.stringify(strictPayload),
      signal,
    });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de créer cette salle.");
    }
    return parseRoomDetail(await response.json());
  }

  /**
   * Route historique/dupliquée `PUT /api/rooms/{id}` (ADMIN), conservée pour
   * rétro-compatibilité. Remplace intégralement la salle (corps complet `RoomRequest`) :
   * contrairement au `PATCH /api/admin/rooms/{id}`, tous les champs doivent être fournis.
   */
  async updateRoom(
    id: string,
    request: RoomUpdateRequest,
    signal?: AbortSignal
  ): Promise<RoomResponse> {
    const strictPayload = buildRoomFullPayload(request);
    const response = await this.authenticatedRequest(`/api/rooms/${encodeURIComponent(id)}`, {
      method: "PUT",
      body: JSON.stringify(strictPayload),
      signal,
    });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de modifier cette salle.");
    }
    return parseRoomDetail(await response.json());
  }

  /** Suppression définitive d'une salle (`DELETE /api/rooms/{id}`, ADMIN uniquement). */
  async deleteRoom(id: string, signal?: AbortSignal): Promise<void> {
    const response = await this.authenticatedRequest(`/api/rooms/${encodeURIComponent(id)}`, {
      method: "DELETE",
      signal,
    });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de supprimer cette salle.");
    }
  }

  async fetchAdminReservations(
    filters?: Partial<AdminReservationSearchFilters>,
    signal?: AbortSignal
  ): Promise<AdminReservationResponse[]> {
    const qs = buildAdminReservationsQueryParams(filters).toString();
    const path = qs ? `/api/admin/reservations?${qs}` : "/api/admin/reservations";
    const response = await this.authenticatedRequest(path, { method: "GET", signal });
    if (!response.ok) {
      await this.throwMappedError(
        response,
        "Impossible de charger les réservations d'administration."
      );
    }
    return parseAdminReservationList(await response.json());
  }

  async revokeAdminReservation(
    id: string,
    request?: ReservationRevokeRequest,
    signal?: AbortSignal
  ): Promise<ReservationResponse> {
    const strictBody = buildRevokePayload(request?.reason);
    const response = await this.authenticatedRequest(
      `/api/admin/reservations/${encodeURIComponent(id)}/revoke`,
      {
        method: "PATCH",
        body: JSON.stringify(strictBody),
        signal,
      }
    );
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de révoquer cette réservation.");
    }
    return parseReservationResponse(await response.json());
  }

  async fetchAdminUsers(signal?: AbortSignal): Promise<UserResponse[]> {
    const response = await this.authenticatedRequest("/api/admin/users", {
      method: "GET",
      signal,
    });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de charger la liste des titulaires.");
    }
    return parseAdminUserList(await response.json());
  }

  async fetchUsers(signal?: AbortSignal): Promise<UserResponse[]> {
    const response = await this.authenticatedRequest("/api/users", { method: "GET", signal });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de charger les utilisateurs.");
    }
    return parseUserList(await response.json());
  }

  async fetchUserById(id: string, signal?: AbortSignal): Promise<UserResponse> {
    const response = await this.authenticatedRequest(`/api/users/${encodeURIComponent(id)}`, {
      method: "GET",
      signal,
    });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de charger cet utilisateur.");
    }
    return parseUserResponse(await response.json());
  }

  async createUser(input: AdminUserFormInput, signal?: AbortSignal): Promise<UserResponse> {
    const strictPayload = buildUserCreatePayload(input);
    const response = await this.authenticatedRequest("/api/users", {
      method: "POST",
      body: JSON.stringify(strictPayload),
      signal,
    });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de créer cet utilisateur.");
    }
    return parseUserResponse(await response.json());
  }

  async updateUser(
    id: string,
    input: AdminUserFormInput,
    signal?: AbortSignal
  ): Promise<UserResponse> {
    const strictPayload = buildUserUpdatePayload(input);
    const response = await this.authenticatedRequest(`/api/users/${encodeURIComponent(id)}`, {
      method: "PUT",
      body: JSON.stringify(strictPayload),
      signal,
    });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de modifier cet utilisateur.");
    }
    return parseUserResponse(await response.json());
  }

  async deleteUser(id: string, signal?: AbortSignal): Promise<void> {
    const response = await this.authenticatedRequest(`/api/users/${encodeURIComponent(id)}`, {
      method: "DELETE",
      signal,
    });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de supprimer cet utilisateur.");
    }
  }

  async createEquipment(name: string, signal?: AbortSignal): Promise<EquipmentSummary> {
    const body = buildEquipmentPayload(name);
    const response = await this.authenticatedRequest("/api/equipment", {
      method: "POST",
      body: JSON.stringify(body),
      signal,
    });
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de créer cet équipement.");
    }
    return parseEquipmentResponse(await response.json());
  }

  async updateEquipment(
    id: string,
    name: string,
    signal?: AbortSignal
  ): Promise<EquipmentSummary> {
    const body = buildEquipmentPayload(name);
    const response = await this.authenticatedRequest(
      `/api/equipment/${encodeURIComponent(id)}`,
      {
        method: "PUT",
        body: JSON.stringify(body),
        signal,
      }
    );
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de renommer cet équipement.");
    }
    return parseEquipmentResponse(await response.json());
  }

  async deleteEquipment(id: string, signal?: AbortSignal): Promise<void> {
    const response = await this.authenticatedRequest(
      `/api/equipment/${encodeURIComponent(id)}`,
      {
        method: "DELETE",
        signal,
      }
    );
    if (!response.ok) {
      await this.throwMappedError(response, "Impossible de supprimer cet équipement.");
    }
  }

  async logout(): Promise<void> {
    const capturedToken = this.accessToken;
    this.clearSession();

    const headers: Record<string, string> = {
      Accept: "application/json",
    };
    if (capturedToken) {
      headers.Authorization = `Bearer ${capturedToken}`;
    }

    try {
      if (this.protocol === "jwt") {
        const csrf = await this.fetchCsrfToken();
        headers[csrf.headerName] = csrf.token;
        await this.safeFetch("/api/auth/logout", {
          method: "POST",
          credentials: "include",
          headers,
        });
      } else if (capturedToken) {
        await this.safeFetch("/api/auth/logout", {
          method: "POST",
          credentials: "same-origin",
          headers,
        });
      }
    } catch {
      // L'état client est déjà effacé : une erreur réseau ou 401 lors du logout ne bloque jamais la sortie.
    }
  }
}
