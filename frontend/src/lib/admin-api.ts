import { ApiBoundaryError } from "@/lib/api-boundary";
import { computeDisplayStatus, getRoleLabel } from "@/lib/format";
import { buildAvailabilityStartAtIso, MAX_TEXT_FILTER_LENGTH, parseRoomDetail, UUID_PATTERN } from "@/lib/rooms-api";
import type {
  AdminReservationResponse,
  EquipmentRequest,
  EquipmentSummary,
  ReservationDisplayStatus,
  ReservationResponse,
  ReservationRevokeRequest,
  ReservationStatus,
  Role,
  RoomCreateRequest,
  RoomPatchRequest,
  RoomResponse,
  UserCreateRequest,
  UserResponse,
  UserUpdateRequest,
} from "@/types/contracts";

export const MAX_ROOM_CODE_LENGTH = 30;
export const MAX_ROOM_NAME_LENGTH = 120;
export const MAX_ROOM_BUILDING_LENGTH = 120;
export const MAX_REVOKE_REASON_LENGTH = 1000;
export const MAX_EQUIPMENT_NAME_LENGTH = 255;
export const MAX_USER_EMAIL_LENGTH = 255;
export const MAX_USER_FULL_NAME_LENGTH = 150;
export const MIN_USER_PASSWORD_LENGTH = 8;
export const MAX_USER_PASSWORD_BYTES = 72;

const EMAIL_PATTERN = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

const VALID_ROLES = new Set<Role>(["STUDENT", "STAFF", "ADMIN"]);
const VALID_RESERVATION_STATUSES = new Set<ReservationStatus>([
  "CONFIRMED",
  "CANCELLED",
  "REVOKED",
]);
const VALID_DISPLAY_STATUSES = new Set<ReservationDisplayStatus>([
  "CONFIRMED",
  "COMPLETED",
  "CANCELLED",
  "REVOKED",
]);

export interface AdminRoomSearchFilters {
  active: "ALL" | "ACTIVE" | "INACTIVE";
  name: string;
  building: string;
}

export const EMPTY_ADMIN_ROOM_FILTERS: AdminRoomSearchFilters = {
  active: "ALL",
  name: "",
  building: "",
};

export interface AdminRoomFilterErrors {
  name?: string;
  building?: string;
}

export interface AdminReservationSearchFilters {
  roomId: string;
  userId: string;
  status: "" | ReservationStatus;
  displayStatus: "" | ReservationDisplayStatus;
  fromDate: string;
  fromTime: string;
  toDate: string;
  toTime: string;
  timezoneOffset: string;
}

export const EMPTY_ADMIN_RESERVATION_FILTERS: AdminReservationSearchFilters = {
  roomId: "",
  userId: "",
  status: "",
  displayStatus: "",
  fromDate: "",
  fromTime: "",
  toDate: "",
  toTime: "",
  timezoneOffset: "Z",
};

export interface AdminReservationFilterErrors {
  roomId?: string;
  userId?: string;
  from?: string;
  to?: string;
  range?: string;
}

export interface AdminRoomFormInput {
  code: string;
  name: string;
  building: string;
  capacity: string;
  active: boolean;
  equipmentIds: string[];
}

export interface AdminRoomFormErrors {
  code?: string;
  name?: string;
  building?: string;
  capacity?: string;
  equipmentIds?: string;
}

export interface AdminUserFormInput {
  email: string;
  fullName: string;
  role: Role | "";
  password: string;
  active: boolean;
}

export const EMPTY_ADMIN_USER_FORM: AdminUserFormInput = {
  email: "",
  fullName: "",
  role: "",
  password: "",
  active: true,
};

export interface AdminUserFormErrors {
  email?: string;
  fullName?: string;
  role?: string;
  password?: string;
}

export interface AdminUserSearchFilters {
  search: string;
  role: "" | Role;
  active: "ALL" | "ACTIVE" | "INACTIVE";
}

export const EMPTY_ADMIN_USER_FILTERS: AdminUserSearchFilters = {
  search: "",
  role: "",
  active: "ALL",
};

function isObjectRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function parseNullableIso(value: unknown, fieldName: string): string | null {
  if (value === null || value === undefined) {
    return null;
  }
  if (typeof value !== "string" || Number.isNaN(Date.parse(value))) {
    throw new ApiBoundaryError(
      `Champ date ${fieldName} invalide reçu du serveur.`,
      502,
      "SERVER_ERROR"
    );
  }
  return value;
}

export function validateAdminRoomSearchFilters(
  filters: AdminRoomSearchFilters
): AdminRoomFilterErrors {
  const errors: AdminRoomFilterErrors = {};
  if (filters.name.trim().length > MAX_TEXT_FILTER_LENGTH) {
    errors.name = `Le filtre de nom ne doit pas dépasser ${MAX_TEXT_FILTER_LENGTH} caractères.`;
  }
  if (filters.building.trim().length > MAX_TEXT_FILTER_LENGTH) {
    errors.building = `Le filtre de bâtiment ne doit pas dépasser ${MAX_TEXT_FILTER_LENGTH} caractères.`;
  }
  return errors;
}

export function buildAdminRoomsQueryParams(
  filters?: Partial<AdminRoomSearchFilters>
): URLSearchParams {
  const params = new URLSearchParams();
  if (!filters) {
    return params;
  }
  if (filters.active === "ACTIVE") {
    params.set("active", "true");
  } else if (filters.active === "INACTIVE") {
    params.set("active", "false");
  }
  const name = filters.name?.trim() ?? "";
  if (name) {
    params.set("name", name);
  }
  const building = filters.building?.trim() ?? "";
  if (building) {
    params.set("building", building);
  }
  return params;
}

export function validateAdminReservationSearchFilters(
  filters: AdminReservationSearchFilters
): {
  errors: AdminReservationFilterErrors;
  fromIso: string | null;
  toIso: string | null;
} {
  const errors: AdminReservationFilterErrors = {};

  const roomId = filters.roomId.trim();
  if (roomId && !UUID_PATTERN.test(roomId)) {
    errors.roomId = "Identifiant de salle invalide.";
  }

  const userId = filters.userId.trim();
  if (userId && !UUID_PATTERN.test(userId)) {
    errors.userId = "Identifiant de titulaire invalide.";
  }

  let fromIso: string | null = null;
  if (filters.fromDate.trim()) {
    const time = filters.fromTime.trim() || "00:00";
    fromIso = buildAvailabilityStartAtIso(filters.fromDate, time, filters.timezoneOffset);
    if (!fromIso) {
      errors.from = "La date de début de période est invalide (ISO 8601 requis).";
    }
  } else if (filters.fromTime.trim()) {
    errors.from = "Sélectionne également une date pour la borne « Du ».";
  }

  let toIso: string | null = null;
  if (filters.toDate.trim()) {
    const time = filters.toTime.trim() || "00:00";
    toIso = buildAvailabilityStartAtIso(filters.toDate, time, filters.timezoneOffset);
    if (!toIso) {
      errors.to = "La date de fin de période est invalide (ISO 8601 requis).";
    }
  } else if (filters.toTime.trim()) {
    errors.to = "Sélectionne également une date pour la borne « Au ».";
  }

  if (fromIso && toIso && Date.parse(fromIso) >= Date.parse(toIso)) {
    errors.range =
      "L'intervalle [from, to) est invalide : la borne « Du » doit être strictement antérieure à « Au ».";
  }

  return { errors, fromIso, toIso };
}

export function hasAdminReservationFilterErrors(errors: AdminReservationFilterErrors): boolean {
  return Boolean(errors.roomId || errors.userId || errors.from || errors.to || errors.range);
}

export function buildAdminReservationsQueryParams(
  filters?: Partial<AdminReservationSearchFilters>
): URLSearchParams {
  const params = new URLSearchParams();
  if (!filters) {
    return params;
  }
  const merged: AdminReservationSearchFilters = {
    ...EMPTY_ADMIN_RESERVATION_FILTERS,
    ...filters,
  };
  const { errors, fromIso, toIso } = validateAdminReservationSearchFilters(merged);
  if (hasAdminReservationFilterErrors(errors)) {
    throw new ApiBoundaryError(
      errors.range ?? errors.from ?? errors.to ?? errors.roomId ?? errors.userId ?? "Filtres invalides.",
      400,
      "BAD_REQUEST"
    );
  }
  if (merged.roomId.trim()) {
    params.set("roomId", merged.roomId.trim());
  }
  if (merged.userId.trim()) {
    params.set("userId", merged.userId.trim());
  }
  if (merged.status) {
    params.set("status", merged.status);
  }
  if (merged.displayStatus) {
    params.set("displayStatus", merged.displayStatus);
  }
  if (fromIso) {
    params.set("from", fromIso);
  }
  if (toIso) {
    params.set("to", toIso);
  }
  return params;
}

export function validateAdminRoomForm(input: AdminRoomFormInput): AdminRoomFormErrors {
  const errors: AdminRoomFormErrors = {};
  const code = input.code.trim();
  const name = input.name.trim();
  const building = input.building.trim();
  const capStr = input.capacity.trim();

  if (!code) {
    errors.code = "Le code est obligatoire.";
  } else if (code.length > MAX_ROOM_CODE_LENGTH) {
    errors.code = `Le code ne doit pas dépasser ${MAX_ROOM_CODE_LENGTH} caractères.`;
  }

  if (!name) {
    errors.name = "Le nom est obligatoire.";
  } else if (name.length > MAX_ROOM_NAME_LENGTH) {
    errors.name = `Le nom ne doit pas dépasser ${MAX_ROOM_NAME_LENGTH} caractères.`;
  }

  if (!building) {
    errors.building = "Le bâtiment est obligatoire.";
  } else if (building.length > MAX_ROOM_BUILDING_LENGTH) {
    errors.building = `Le bâtiment ne doit pas dépasser ${MAX_ROOM_BUILDING_LENGTH} caractères.`;
  }

  if (!capStr) {
    errors.capacity = "La capacité est obligatoire.";
  } else if (!/^\d+$/.test(capStr)) {
    errors.capacity = "La capacité doit être un entier strictement positif.";
  } else {
    const parsed = Number(capStr);
    if (!Number.isSafeInteger(parsed) || parsed < 1) {
      errors.capacity = "La capacité doit être strictement positive (>= 1).";
    }
  }

  if (input.equipmentIds.some((id) => !UUID_PATTERN.test(id))) {
    errors.equipmentIds = "Un identifiant d'équipement sélectionné est invalide.";
  }

  return errors;
}

export function hasAdminRoomFormErrors(errors: AdminRoomFormErrors): boolean {
  return Boolean(
    errors.code || errors.name || errors.building || errors.capacity || errors.equipmentIds
  );
}

/**
 * Construit le corps strict de `POST /api/admin/rooms` (`RoomRequest.java`).
 * `equipmentIds` est toujours présent (éventuellement `[]`). Utilise `active`, jamais `is_active`.
 */
export function buildRoomCreatePayload(input: AdminRoomFormInput): RoomCreateRequest {
  const errors = validateAdminRoomForm(input);
  if (hasAdminRoomFormErrors(errors)) {
    throw new ApiBoundaryError(
      Object.values(errors).find(Boolean) ?? "Données de salle invalides.",
      400,
      "BAD_REQUEST"
    );
  }
  const uniqueEquipmentIds = Array.from(new Set(input.equipmentIds.map((id) => id.trim())));
  return {
    code: input.code.trim(),
    name: input.name.trim(),
    building: input.building.trim(),
    capacity: Number(input.capacity.trim()),
    active: Boolean(input.active),
    equipmentIds: uniqueEquipmentIds,
  };
}

/**
 * Construit le corps complet strict `RoomRequest.java` consommé par les routes
 * historiques/dupliquées `POST /api/rooms` et `PUT /api/rooms/{id}`.
 * Contrairement au PATCH partiel, tous les champs sont envoyés (y compris `equipmentIds: []`).
 */
export function buildRoomFullPayload(request: RoomCreateRequest): RoomCreateRequest {
  const payload = buildRoomCreatePayload({
    code: request.code,
    name: request.name,
    building: request.building,
    capacity: String(request.capacity),
    active: Boolean(request.active ?? true),
    equipmentIds: [...request.equipmentIds],
  });
  return payload;
}

function areIdSetsEqual(a: readonly string[], b: readonly string[]): boolean {
  const setA = new Set(a);
  const setB = new Set(b);
  if (setA.size !== setB.size) {
    return false;
  }
  for (const id of setA) {
    if (!setB.has(id)) {
      return false;
    }
  }
  return true;
}

/**
 * Construit le diff minimal de `PATCH /api/admin/rooms/{id}` (`RoomPatchRequest.java`) :
 * - inclut EXCLUSIVEMENT les champs modifiés ;
 * - n'envoie jamais `null` ni `is_active` ;
 * - envoie `equipmentIds: []` lorsque les associations sont retirées ;
 * - retourne `null` si aucun champ n'a été modifié.
 */
export function buildRoomPatchPayload(
  original: RoomResponse,
  next: AdminRoomFormInput
): RoomPatchRequest | null {
  const errors = validateAdminRoomForm(next);
  if (hasAdminRoomFormErrors(errors)) {
    throw new ApiBoundaryError(
      Object.values(errors).find(Boolean) ?? "Données de modification invalides.",
      400,
      "BAD_REQUEST"
    );
  }

  const patch: RoomPatchRequest = {};
  const trimmedCode = next.code.trim();
  const trimmedName = next.name.trim();
  const trimmedBuilding = next.building.trim();
  const parsedCapacity = Number(next.capacity.trim());
  const uniqueEqIds = Array.from(new Set(next.equipmentIds.map((id) => id.trim())));

  if (trimmedCode !== original.code) {
    patch.code = trimmedCode;
  }
  if (trimmedName !== original.name) {
    patch.name = trimmedName;
  }
  if (trimmedBuilding !== original.building) {
    patch.building = trimmedBuilding;
  }
  if (parsedCapacity !== original.capacity) {
    patch.capacity = parsedCapacity;
  }
  if (Boolean(next.active) !== original.active) {
    patch.active = Boolean(next.active);
  }
  if (!areIdSetsEqual(original.equipmentIds, uniqueEqIds)) {
    patch.equipmentIds = uniqueEqIds;
  }

  return Object.keys(patch).length > 0 ? patch : null;
}

export function validateRevokeReason(rawReason: string): string | null {
  if (rawReason.trim().length > MAX_REVOKE_REASON_LENGTH) {
    return `Le motif ne doit pas dépasser ${MAX_REVOKE_REASON_LENGTH} caractères.`;
  }
  return null;
}

/**
 * Construit le corps strict de `PATCH /api/admin/reservations/{id}/revoke`.
 * Seul le champ facultatif `reason` (<= 1000 caractères) est envoyé.
 */
export function buildRevokePayload(rawReason?: string): ReservationRevokeRequest {
  const trimmed = rawReason?.trim() ?? "";
  if (trimmed.length > MAX_REVOKE_REASON_LENGTH) {
    throw new ApiBoundaryError(
      `Le motif ne doit pas dépasser ${MAX_REVOKE_REASON_LENGTH} caractères.`,
      400,
      "BAD_REQUEST"
    );
  }
  return trimmed ? { reason: trimmed } : {};
}

export function validateEquipmentName(rawName: string): string | null {
  const trimmed = rawName.trim();
  if (!trimmed) {
    return "Le nom de l'équipement est obligatoire.";
  }
  if (trimmed.length > MAX_EQUIPMENT_NAME_LENGTH) {
    return `Le nom ne doit pas dépasser ${MAX_EQUIPMENT_NAME_LENGTH} caractères.`;
  }
  return null;
}

export function buildEquipmentPayload(rawName: string): EquipmentRequest {
  const error = validateEquipmentName(rawName);
  if (error) {
    throw new ApiBoundaryError(error, 400, "BAD_REQUEST");
  }
  return { name: rawName.trim() };
}

export function parseAdminRoomList(payload: unknown): RoomResponse[] {
  if (!Array.isArray(payload)) {
    throw new ApiBoundaryError("Liste des salles admin invalide reçue du serveur.", 502, "SERVER_ERROR");
  }
  return payload.map(parseRoomDetail);
}

export function parseAdminReservationResponse(payload: unknown): AdminReservationResponse {
  if (!isObjectRecord(payload)) {
    throw new ApiBoundaryError("Réservation admin invalide reçue du serveur.", 502, "SERVER_ERROR");
  }
  const {
    id,
    roomId,
    roomCode,
    roomName,
    roomBuilding,
    userId,
    userFullName,
    userEmail,
    startAt,
    endAt,
    status,
    displayStatus,
    createdAt,
    cancelledAt,
    revokedAt,
    revokedBy,
    revocationReason,
  } = payload;

  if (
    typeof id !== "string" ||
    !id.trim() ||
    typeof roomId !== "string" ||
    !roomId.trim() ||
    typeof roomCode !== "string" ||
    typeof roomName !== "string" ||
    typeof roomBuilding !== "string" ||
    typeof userId !== "string" ||
    !userId.trim() ||
    typeof userFullName !== "string" ||
    typeof userEmail !== "string" ||
    typeof startAt !== "string" ||
    Number.isNaN(Date.parse(startAt)) ||
    typeof endAt !== "string" ||
    Number.isNaN(Date.parse(endAt)) ||
    typeof status !== "string" ||
    !VALID_RESERVATION_STATUSES.has(status as ReservationStatus) ||
    typeof createdAt !== "string" ||
    Number.isNaN(Date.parse(createdAt))
  ) {
    throw new ApiBoundaryError("Contrat AdminReservationResponse inattendu.", 502, "SERVER_ERROR");
  }

  const normalizedDisplayStatus: ReservationDisplayStatus =
    typeof displayStatus === "string" &&
    VALID_DISPLAY_STATUSES.has(displayStatus as ReservationDisplayStatus)
      ? (displayStatus as ReservationDisplayStatus)
      : computeDisplayStatus(status as ReservationStatus, endAt, new Date());

  return {
    id,
    roomId,
    roomCode,
    roomName,
    roomBuilding,
    userId,
    userFullName,
    userEmail,
    startAt,
    endAt,
    status: status as ReservationStatus,
    displayStatus: normalizedDisplayStatus,
    createdAt,
    cancelledAt: parseNullableIso(cancelledAt, "cancelledAt"),
    revokedAt: parseNullableIso(revokedAt, "revokedAt"),
    revokedBy: typeof revokedBy === "string" ? revokedBy : null,
    revocationReason: typeof revocationReason === "string" ? revocationReason : null,
  };
}

export function parseAdminReservationList(payload: unknown): AdminReservationResponse[] {
  if (!Array.isArray(payload)) {
    throw new ApiBoundaryError(
      "Liste des réservations admin invalide reçue du serveur.",
      502,
      "SERVER_ERROR"
    );
  }
  return payload.map(parseAdminReservationResponse);
}

/**
 * Fusionne la réponse `ReservationResponse` de `PATCH /api/admin/reservations/{id}/revoke`
 * dans la liste `AdminReservationResponse[]` en préservant `userFullName` et `userEmail`
 * (qui ne figurent pas dans `ReservationResponse`).
 */
export function mergeRevokedReservationIntoAdminList(
  list: readonly AdminReservationResponse[],
  revoked: ReservationResponse
): AdminReservationResponse[] {
  return list.map((item) =>
    item.id === revoked.id
      ? {
          ...item,
          status: revoked.status,
          displayStatus: revoked.displayStatus,
          cancelledAt: revoked.cancelledAt,
          revokedBy: revoked.revokedBy,
          revokedAt: revoked.revokedAt,
          revocationReason: revoked.revocationReason,
        }
      : item
  );
}

export function parseEquipmentResponse(payload: unknown): EquipmentSummary {
  if (!isObjectRecord(payload)) {
    throw new ApiBoundaryError("Réponse équipement invalide reçue du serveur.", 502, "SERVER_ERROR");
  }
  const { id, name } = payload;
  if (typeof id !== "string" || !id.trim() || typeof name !== "string" || !name.trim()) {
    throw new ApiBoundaryError("Contrat EquipmentResponse inattendu.", 502, "SERVER_ERROR");
  }
  return { id, name };
}

export function validateAdminUserForm(
  input: AdminUserFormInput,
  mode: "create" | "edit"
): AdminUserFormErrors {
  const errors: AdminUserFormErrors = {};
  const email = input.email.trim();
  const fullName = input.fullName.trim();

  if (!email) {
    errors.email = "L'adresse e-mail est obligatoire.";
  } else if (email.length > MAX_USER_EMAIL_LENGTH) {
    errors.email = `L'adresse e-mail ne doit pas dépasser ${MAX_USER_EMAIL_LENGTH} caractères.`;
  } else if (!EMAIL_PATTERN.test(email)) {
    errors.email = "Saisis une adresse e-mail valide (ex. prenom.nom@universite.ma).";
  }

  if (!fullName) {
    errors.fullName = "Le nom complet est obligatoire.";
  } else if (fullName.length > MAX_USER_FULL_NAME_LENGTH) {
    errors.fullName = `Le nom complet ne doit pas dépasser ${MAX_USER_FULL_NAME_LENGTH} caractères.`;
  }

  if (!input.role || !VALID_ROLES.has(input.role)) {
    errors.role = "Sélectionne un rôle valide.";
  }

  // En création le mot de passe est obligatoire ; en modification il est optionnel
  // (laissé vide = conserved). Contrairement aux autres champs, il n'est jamais trimmé.
  const passwordProvided = input.password.length > 0;
  if (mode === "create" && !passwordProvided) {
    errors.password = "Le mot de passe est obligatoire.";
  } else if (passwordProvided) {
    if (input.password.trim().length === 0) {
      errors.password = "Le mot de passe ne peut pas être composé uniquement d'espaces.";
    } else if (input.password.length < MIN_USER_PASSWORD_LENGTH) {
      errors.password = `Le mot de passe doit contenir au moins ${MIN_USER_PASSWORD_LENGTH} caractères.`;
    } else if (new TextEncoder().encode(input.password).length > MAX_USER_PASSWORD_BYTES) {
      errors.password = `Le mot de passe ne doit pas dépasser ${MAX_USER_PASSWORD_BYTES} octets UTF-8 (limite BCrypt).`;
    }
  }

  return errors;
}

export function hasAdminUserFormErrors(errors: AdminUserFormErrors): boolean {
  return Boolean(errors.email || errors.fullName || errors.role || errors.password);
}

/**
 * Construit le corps strict de `POST /api/users` (`UserCreateRequest.java`).
 */
export function buildUserCreatePayload(input: AdminUserFormInput): UserCreateRequest {
  const errors = validateAdminUserForm(input, "create");
  if (hasAdminUserFormErrors(errors)) {
    throw new ApiBoundaryError(
      Object.values(errors).find(Boolean) ?? "Données utilisateur invalides.",
      400,
      "BAD_REQUEST"
    );
  }
  return {
    email: input.email.trim(),
    password: input.password,
    fullName: input.fullName.trim(),
    role: input.role as Role,
    active: Boolean(input.active),
  };
}

/**
 * Construit le corps strict de `PUT /api/users/{id}` (`UserUpdateRequest.java`).
 * Le mot de passe est omis lorsqu'il est laissé vide : le serveur conserve alors le hash existant.
 */
export function buildUserUpdatePayload(input: AdminUserFormInput): UserUpdateRequest {
  const errors = validateAdminUserForm(input, "edit");
  if (hasAdminUserFormErrors(errors)) {
    throw new ApiBoundaryError(
      Object.values(errors).find(Boolean) ?? "Données utilisateur invalides.",
      400,
      "BAD_REQUEST"
    );
  }
  return {
    email: input.email.trim(),
    fullName: input.fullName.trim(),
    role: input.role as Role,
    active: Boolean(input.active),
    ...(input.password.length > 0 ? { password: input.password } : {}),
  };
}

export function parseUserResponse(payload: unknown): UserResponse {
  if (!isObjectRecord(payload)) {
    throw new ApiBoundaryError("Réponse utilisateur invalide reçue du serveur.", 502, "SERVER_ERROR");
  }
  const { id, email, fullName, role, active, createdAt } = payload;
  if (
    typeof id !== "string" ||
    !id.trim() ||
    typeof email !== "string" ||
    !email.trim() ||
    typeof fullName !== "string" ||
    !fullName.trim() ||
    typeof role !== "string" ||
    !VALID_ROLES.has(role as Role) ||
    typeof active !== "boolean" ||
    typeof createdAt !== "string" ||
    Number.isNaN(Date.parse(createdAt))
  ) {
    throw new ApiBoundaryError("Contrat UserResponse inattendu reçu du serveur.", 502, "SERVER_ERROR");
  }
  return { id, email, fullName, role: role as Role, active, createdAt };
}

export function parseUserList(payload: unknown): UserResponse[] {
  if (!Array.isArray(payload)) {
    throw new ApiBoundaryError("Liste utilisateurs invalide.", 502, "SERVER_ERROR");
  }
  return payload.map(parseUserResponse);
}

export function parseAdminUserList(payload: unknown): UserResponse[] {
  return parseUserList(payload);
}

export function filterAdminUsers(
  users: readonly UserResponse[],
  filters: AdminUserSearchFilters
): UserResponse[] {
  const q = filters.search.trim().toLowerCase();
  return users
    .filter((user) => {
      if (filters.role && user.role !== filters.role) {
        return false;
      }
      if (filters.active === "ACTIVE" && !user.active) {
        return false;
      }
      if (filters.active === "INACTIVE" && user.active) {
        return false;
      }
      if (
        q &&
        !user.fullName.toLowerCase().includes(q) &&
        !user.email.toLowerCase().includes(q) &&
        !getRoleLabel(user.role).toLowerCase().includes(q)
      ) {
        return false;
      }
      return true;
    })
    .sort((a, b) => a.fullName.localeCompare(b.fullName, "fr", { sensitivity: "base" }));
}
