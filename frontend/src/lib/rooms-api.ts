import { ApiBoundaryError } from "@/lib/api-boundary";
import type {
  EquipmentSummary,
  RoomAvailabilityResponse,
  RoomAvailabilityStatus,
  RoomCatalogueResponse,
  RoomResponse,
} from "@/types/contracts";

export const MAX_TEXT_FILTER_LENGTH = 120;

export const UUID_PATTERN =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export interface RoomSearchFilters {
  name: string;
  building: string;
  minCapacity: string;
  equipmentId: string;
}

export const EMPTY_ROOM_FILTERS: RoomSearchFilters = {
  name: "",
  building: "",
  minCapacity: "",
  equipmentId: "",
};

export interface RoomFilterValidationErrors {
  name?: string;
  building?: string;
  minCapacity?: string;
  equipmentId?: string;
}

export interface TimezoneOption {
  value: string;
  label: string;
  shortLabel: string;
}

export const EXPLICIT_TIMEZONE_OPTIONS: readonly TimezoneOption[] = [
  { value: "Z", label: "UTC (Z)", shortLabel: "UTC" },
  { value: "+01:00", label: "UTC+01:00 (Casablanca / Paris hiver)", shortLabel: "UTC+01:00" },
  { value: "+02:00", label: "UTC+02:00 (Paris été)", shortLabel: "UTC+02:00" },
] as const;

const VALID_AVAILABILITY_STATUSES = new Set<RoomAvailabilityStatus>([
  "AVAILABLE",
  "OCCUPIED",
  "UNAVAILABLE",
]);

function isObjectRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

/**
 * Valide les critères de recherche de salles selon RoomSearchCriteria.java (SC-24 / SC-85) :
 * - name / building : trim, max 120 caractères ;
 * - minCapacity : entier strictement positif (>= 1) ;
 * - equipmentId : UUID valide lorsque renseigné.
 */
export function validateRoomSearchFilters(raw: RoomSearchFilters): RoomFilterValidationErrors {
  const errors: RoomFilterValidationErrors = {};

  const trimmedName = raw.name.trim();
  if (trimmedName.length > MAX_TEXT_FILTER_LENGTH) {
    errors.name = `Le filtre de nom ne doit pas dépasser ${MAX_TEXT_FILTER_LENGTH} caractères.`;
  }

  const trimmedBuilding = raw.building.trim();
  if (trimmedBuilding.length > MAX_TEXT_FILTER_LENGTH) {
    errors.building = `Le filtre de bâtiment ne doit pas dépasser ${MAX_TEXT_FILTER_LENGTH} caractères.`;
  }

  const trimmedCap = raw.minCapacity.trim();
  if (trimmedCap.length > 0) {
    if (!/^\d+$/.test(trimmedCap)) {
      errors.minCapacity = "La capacité minimale doit être un entier strictement positif.";
    } else {
      const parsed = Number(trimmedCap);
      if (!Number.isSafeInteger(parsed) || parsed < 1) {
        errors.minCapacity = "La capacité minimale doit être supérieure ou égale à 1.";
      }
    }
  }

  const trimmedEquipmentId = raw.equipmentId.trim();
  if (trimmedEquipmentId.length > 0 && !UUID_PATTERN.test(trimmedEquipmentId)) {
    errors.equipmentId = "L'équipement sélectionné a un identifiant invalide.";
  }

  return errors;
}

export function hasFilterErrors(errors: RoomFilterValidationErrors): boolean {
  return Boolean(errors.name || errors.building || errors.minCapacity || errors.equipmentId);
}

export function hasAnyActiveFilter(filters: RoomSearchFilters): boolean {
  return Boolean(
    filters.name.trim() ||
      filters.building.trim() ||
      filters.minCapacity.trim() ||
      filters.equipmentId.trim()
  );
}

/**
 * Construit les paramètres d'URL `GET /api/rooms` avec URLSearchParams,
 * en n'incluant strictement que les filtres renseignés et normalisés.
 */
export function buildRoomSearchQueryParams(filters: Partial<RoomSearchFilters>): URLSearchParams {
  const params = new URLSearchParams();
  const name = filters.name?.trim() ?? "";
  const building = filters.building?.trim() ?? "";
  const minCapacity = filters.minCapacity?.trim() ?? "";
  const equipmentId = filters.equipmentId?.trim() ?? "";

  if (name) {
    params.set("name", name);
  }
  if (building) {
    params.set("building", building);
  }
  if (minCapacity) {
    params.set("minCapacity", String(Number(minCapacity)));
  }
  if (equipmentId) {
    params.set("equipmentId", equipmentId);
  }
  return params;
}

export function parseRoomSearchFromUrlParams(params: URLSearchParams): RoomSearchFilters {
  return {
    name: params.get("name") ?? "",
    building: params.get("building") ?? "",
    minCapacity: params.get("minCapacity") ?? "",
    equipmentId: params.get("equipmentId") ?? "",
  };
}

/**
 * Valide et préserve uniquement une chaîne de filtres `/rooms` pour le lien de retour
 * depuis la fiche d'une salle (aucune injection d'URL externe).
 */
export function buildSafeRoomsReturnHref(rawFromQuery: string | null | undefined): string {
  if (!rawFromQuery || !rawFromQuery.trim()) {
    return "/rooms";
  }
  const parsed = new URLSearchParams(rawFromQuery);
  const filters = parseRoomSearchFromUrlParams(parsed);
  const errors = validateRoomSearchFilters(filters);
  if (hasFilterErrors(errors)) {
    return "/rooms";
  }
  const cleanParams = buildRoomSearchQueryParams(filters);
  const qs = cleanParams.toString();
  return qs ? `/rooms?${qs}` : "/rooms";
}

function parseEquipmentSummary(item: unknown): EquipmentSummary {
  if (!isObjectRecord(item)) {
    throw new ApiBoundaryError("Équipement invalide reçu du serveur.", 502, "SERVER_ERROR");
  }
  const { id, name } = item;
  if (typeof id !== "string" || !id.trim() || typeof name !== "string" || !name.trim()) {
    throw new ApiBoundaryError("Contrat EquipmentSummary inattendu.", 502, "SERVER_ERROR");
  }
  return { id, name };
}

export function parseEquipmentList(payload: unknown): EquipmentSummary[] {
  if (!Array.isArray(payload)) {
    throw new ApiBoundaryError("Liste d'équipements invalide reçue du serveur.", 502, "SERVER_ERROR");
  }
  return payload.map(parseEquipmentSummary);
}

/**
 * Normalise la liste renvoyée par `GET /api/rooms` (`RoomCatalogueResponse[]`),
 * qui expose le champ `equipment`, en préservant strictement l'ordre du serveur.
 */
export function parseRoomCatalogueList(payload: unknown): RoomCatalogueResponse[] {
  if (!Array.isArray(payload)) {
    throw new ApiBoundaryError("Catalogue de salles invalide reçu du serveur.", 502, "SERVER_ERROR");
  }
  return payload.map((item) => {
    if (!isObjectRecord(item)) {
      throw new ApiBoundaryError("Salle invalide dans le catalogue.", 502, "SERVER_ERROR");
    }
    const { id, code, name, building, capacity, equipment } = item;
    if (
      typeof id !== "string" ||
      !id.trim() ||
      typeof code !== "string" ||
      typeof name !== "string" ||
      typeof building !== "string" ||
      typeof capacity !== "number" ||
      !Array.isArray(equipment)
    ) {
      throw new ApiBoundaryError("Contrat RoomCatalogueResponse inattendu.", 502, "SERVER_ERROR");
    }
    return {
      id,
      code,
      name,
      building,
      capacity,
      equipment: equipment.map(parseEquipmentSummary),
    };
  });
}

/**
 * Normalise la fiche renvoyée par `GET /api/rooms/{id}` (`RoomResponse`),
 * qui expose `equipments` et `equipmentIds` (contrairement au DTO liste `equipment`).
 */
export function parseRoomDetail(payload: unknown): RoomResponse {
  if (!isObjectRecord(payload)) {
    throw new ApiBoundaryError("Fiche de salle invalide reçue du serveur.", 502, "SERVER_ERROR");
  }
  const { id, code, name, building, capacity, active, equipmentIds, equipments, equipment } =
    payload;
  const rawEquipments = Array.isArray(equipments)
    ? equipments
    : Array.isArray(equipment)
      ? equipment
      : null;

  if (
    typeof id !== "string" ||
    !id.trim() ||
    typeof code !== "string" ||
    typeof name !== "string" ||
    typeof building !== "string" ||
    typeof capacity !== "number" ||
    typeof active !== "boolean" ||
    rawEquipments === null
  ) {
    throw new ApiBoundaryError("Contrat RoomResponse inattendu.", 502, "SERVER_ERROR");
  }

  const normalizedEquipments = rawEquipments.map(parseEquipmentSummary);
  const normalizedIds = Array.isArray(equipmentIds)
    ? equipmentIds.filter((val): val is string => typeof val === "string")
    : normalizedEquipments.map((eq) => eq.id);

  return {
    id,
    code,
    name,
    building,
    capacity,
    active,
    equipmentIds: normalizedIds,
    equipments: normalizedEquipments,
  };
}

export function parseRoomAvailability(payload: unknown): RoomAvailabilityResponse {
  if (!isObjectRecord(payload)) {
    throw new ApiBoundaryError("Réponse de disponibilité invalide.", 502, "SERVER_ERROR");
  }
  const { roomId, startAt, endAt, available, status } = payload;
  if (
    typeof roomId !== "string" ||
    !roomId.trim() ||
    typeof startAt !== "string" ||
    Number.isNaN(Date.parse(startAt)) ||
    typeof endAt !== "string" ||
    Number.isNaN(Date.parse(endAt)) ||
    typeof available !== "boolean" ||
    typeof status !== "string" ||
    !VALID_AVAILABILITY_STATUSES.has(status as RoomAvailabilityStatus)
  ) {
    throw new ApiBoundaryError("Contrat RoomAvailabilityResponse inattendu.", 502, "SERVER_ERROR");
  }
  return {
    roomId,
    startAt,
    endAt,
    available,
    status: status as RoomAvailabilityStatus,
  };
}

/**
 * Construit un instant ISO 8601 avec fuseau explicite (`Z` ou `±HH:MM`) pour
 * `GET /api/rooms/{id}/availability?startAt=...`. Ne renvoie jamais de date locale sans fuseau.
 */
export function buildAvailabilityStartAtIso(
  dateStr: string,
  timeStr: string,
  timezoneOffset: string
): string | null {
  const cleanDate = dateStr.trim();
  const cleanTime = timeStr.trim();
  const cleanTz = timezoneOffset.trim();

  if (!/^\d{4}-\d{2}-\d{2}$/.test(cleanDate)) {
    return null;
  }
  if (!/^\d{2}:\d{2}(:\d{2})?$/.test(cleanTime)) {
    return null;
  }
  if (cleanTz !== "Z" && !/^[+-]\d{2}:\d{2}$/.test(cleanTz)) {
    return null;
  }

  const timeWithSeconds = cleanTime.length === 5 ? `${cleanTime}:00` : cleanTime;
  const iso = `${cleanDate}T${timeWithSeconds}${cleanTz}`;
  const parsedMs = Date.parse(iso);
  if (Number.isNaN(parsedMs)) {
    return null;
  }

  // Vérifie qu'une date calendaire invalide (ex. 2027-02-31) n'a pas glissé silencieusement.
  const [y, m, d] = cleanDate.split("-").map(Number);
  const check = new Date(Date.UTC(y!, m! - 1, d!));
  if (
    check.getUTCFullYear() !== y ||
    check.getUTCMonth() + 1 !== m ||
    check.getUTCDate() !== d
  ) {
    return null;
  }

  return iso;
}

export function validateAvailabilityStartInput(
  dateStr: string,
  timeStr: string,
  timezoneOffset: string,
  now: Date
): { iso: string | null; error: string | null } {
  const iso = buildAvailabilityStartAtIso(dateStr, timeStr, timezoneOffset);
  if (!iso) {
    return {
      iso: null,
      error: "Saisis une date, une heure et un fuseau horaire valides (ISO 8601).",
    };
  }
  if (Date.parse(iso) < now.getTime()) {
    return {
      iso: null,
      error: "La date de début doit être dans le futur (les créneaux passés sont refusés).",
    };
  }
  return { iso, error: null };
}
