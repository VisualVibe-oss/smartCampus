import { ApiBoundaryError } from "@/lib/api-boundary";
import { computeDisplayStatus, resolveReservationEndAt } from "@/lib/format";
import { UUID_PATTERN } from "@/lib/rooms-api";
import type {
  ReservationCreateRequest,
  ReservationDisplayStatus,
  ReservationResponse,
  ReservationStatus,
} from "@/types/contracts";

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

export type ReservationTemporalCategory =
  | "UPCOMING"
  | "ONGOING"
  | "COMPLETED"
  | "CANCELLED"
  | "REVOKED";

export type ReservationListFilter =
  | "ALL"
  | "CONFIRMED"
  | ReservationTemporalCategory;

export type ReservationSortOrder = "start_desc" | "start_asc" | "created_desc";

export interface PersonalReservationStats {
  total: number;
  activeConfirmed: number;
  upcoming: number;
  ongoing: number;
  completed: number;
  cancelled: number;
  revoked: number;
  nextReservation: ReservationResponse | null;
  recentHistory: ReservationResponse[];
}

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

/**
 * Construit le corps strict de `POST /api/reservations`.
 * Ne contient EXCLUSIVEMENT que `roomId` et `startAt` (aucun champ contrôlé côté serveur :
 * ni `userId`, ni `endAt`, ni `status`, ni `revokedBy`).
 */
export function buildReservationCreatePayload(
  roomId: string,
  startAtIso: string
): ReservationCreateRequest {
  const cleanRoomId = roomId.trim();
  const cleanStartAt = startAtIso.trim();

  if (!UUID_PATTERN.test(cleanRoomId)) {
    throw new ApiBoundaryError("Identifiant de salle invalide.", 400, "BAD_REQUEST");
  }
  if (!cleanStartAt || Number.isNaN(Date.parse(cleanStartAt))) {
    throw new ApiBoundaryError(
      "La date de début doit être un instant ISO 8601 valide avec fuseau horaire.",
      400,
      "BAD_REQUEST"
    );
  }
  if (!/(Z|[+-]\d{2}:\d{2})$/.test(cleanStartAt)) {
    throw new ApiBoundaryError(
      "Le fuseau horaire explicite est obligatoire pour la date de début.",
      400,
      "BAD_REQUEST"
    );
  }

  return {
    roomId: cleanRoomId,
    startAt: cleanStartAt,
  };
}

/**
 * Normalise une réponse `ReservationResponse` renvoyée par :
 * - `GET /api/reservations/me`
 * - `POST /api/reservations`
 * - `PATCH /api/reservations/{id}/cancel`
 */
export function parseReservationResponse(payload: unknown): ReservationResponse {
  if (!isObjectRecord(payload)) {
    throw new ApiBoundaryError("Réponse de réservation invalide reçue du serveur.", 502, "SERVER_ERROR");
  }

  const {
    id,
    roomId,
    roomCode,
    roomName,
    roomBuilding,
    userId,
    startAt,
    endAt,
    status,
    displayStatus,
    createdAt,
    cancelledAt,
    revokedBy,
    revokedAt,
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
    typeof startAt !== "string" ||
    Number.isNaN(Date.parse(startAt)) ||
    typeof endAt !== "string" ||
    Number.isNaN(Date.parse(endAt)) ||
    typeof status !== "string" ||
    !VALID_RESERVATION_STATUSES.has(status as ReservationStatus) ||
    typeof createdAt !== "string" ||
    Number.isNaN(Date.parse(createdAt))
  ) {
    throw new ApiBoundaryError("Contrat ReservationResponse inattendu reçu du serveur.", 502, "SERVER_ERROR");
  }

  const normalizedDisplayStatus: ReservationDisplayStatus =
    typeof displayStatus === "string" &&
    VALID_DISPLAY_STATUSES.has(displayStatus as ReservationDisplayStatus)
      ? (displayStatus as ReservationDisplayStatus)
      : computeDisplayStatus(status as ReservationStatus, endAt, new Date());

  const normalizedRevokedBy =
    revokedBy === null || revokedBy === undefined
      ? null
      : typeof revokedBy === "string"
        ? revokedBy
        : null;

  const normalizedReason =
    revocationReason === null || revocationReason === undefined
      ? null
      : typeof revocationReason === "string"
        ? revocationReason
        : null;

  return {
    id,
    roomId,
    roomCode,
    roomName,
    roomBuilding,
    userId,
    startAt,
    endAt,
    status: status as ReservationStatus,
    displayStatus: normalizedDisplayStatus,
    createdAt,
    cancelledAt: parseNullableIso(cancelledAt, "cancelledAt"),
    revokedBy: normalizedRevokedBy,
    revokedAt: parseNullableIso(revokedAt, "revokedAt"),
    revocationReason: normalizedReason,
  };
}

export function parseReservationList(payload: unknown): ReservationResponse[] {
  if (!Array.isArray(payload)) {
    throw new ApiBoundaryError("Liste de réservations invalide reçue du serveur.", 502, "SERVER_ERROR");
  }
  return payload.map(parseReservationResponse);
}

/**
 * Calcule le statut d'affichage effectif en cohérence avec `ReservationDisplayStatus.from` :
 * `COMPLETED` est dérivé localement dès que `endAt <= now` pour une réservation `CONFIRMED`,
 * tout en respectant un statut `COMPLETED` déjà renvoyé par l'horloge serveur.
 */
export function resolveEffectiveDisplayStatus(
  reservation: Pick<ReservationResponse, "status" | "displayStatus" | "startAt" | "endAt">,
  now: Date
): ReservationDisplayStatus {
  if (reservation.status === "CANCELLED" || reservation.displayStatus === "CANCELLED") {
    return "CANCELLED";
  }
  if (reservation.status === "REVOKED" || reservation.displayStatus === "REVOKED") {
    return "REVOKED";
  }
  if (reservation.displayStatus === "COMPLETED") {
    return "COMPLETED";
  }
  const resolvedEnd = resolveReservationEndAt(reservation.startAt, reservation.endAt);
  return computeDisplayStatus(reservation.status, resolvedEnd, now);
}

/**
 * Classe une réservation dans l'une des 5 catégories temporelles/métier affichées
 * (À venir, En cours, Terminée, Annulée, Révoquée), strictement cohérente avec
 * les dates serveur et `ReservationDisplayStatus`.
 */
export function classifyReservation(
  reservation: Pick<ReservationResponse, "status" | "displayStatus" | "startAt" | "endAt">,
  now: Date
): ReservationTemporalCategory {
  const effective = resolveEffectiveDisplayStatus(reservation, now);
  if (effective === "CANCELLED") {
    return "CANCELLED";
  }
  if (effective === "REVOKED") {
    return "REVOKED";
  }
  if (effective === "COMPLETED") {
    return "COMPLETED";
  }
  const startMs = Date.parse(reservation.startAt);
  if (now.getTime() >= startMs) {
    return "ONGOING";
  }
  return "UPCOMING";
}

export function getTemporalPhaseLabel(category: ReservationTemporalCategory): string {
  switch (category) {
    case "UPCOMING":
      return "À venir";
    case "ONGOING":
      return "En cours";
    case "COMPLETED":
      return "Terminée";
    case "CANCELLED":
      return "Annulée";
    case "REVOKED":
      return "Révoquée";
  }
}

export function sortReservationsChronologically(
  reservations: readonly ReservationResponse[],
  order: ReservationSortOrder
): ReservationResponse[] {
  const copy = [...reservations];
  copy.sort((a, b) => {
    const startDiff = Date.parse(a.startAt) - Date.parse(b.startAt);
    const createdDiff = Date.parse(a.createdAt) - Date.parse(b.createdAt);
    if (order === "start_asc") {
      return startDiff || createdDiff || a.id.localeCompare(b.id);
    }
    if (order === "created_desc") {
      return -createdDiff || -startDiff || a.id.localeCompare(b.id);
    }
    // Par défaut : ordre backend `startAt DESC, createdAt DESC, id ASC`
    return -startDiff || -createdDiff || a.id.localeCompare(b.id);
  });
  return copy;
}

export function filterPersonalReservations(
  reservations: readonly ReservationResponse[],
  options: {
    filter: ReservationListFilter;
    search: string;
    sort: ReservationSortOrder;
    now: Date;
  }
): ReservationResponse[] {
  const normalizedSearch = options.search.trim().toLowerCase();

  const filtered = reservations.filter((reservation) => {
    const category = classifyReservation(reservation, options.now);
    if (options.filter === "CONFIRMED") {
      if (category !== "UPCOMING" && category !== "ONGOING") {
        return false;
      }
    } else if (options.filter !== "ALL" && category !== options.filter) {
      return false;
    }

    if (normalizedSearch) {
      const haystack = `${reservation.roomCode} ${reservation.roomName} ${reservation.roomBuilding}`.toLowerCase();
      if (!haystack.includes(normalizedSearch)) {
        return false;
      }
    }
    return true;
  });

  return sortReservationsChronologically(filtered, options.sort);
}

/**
 * Calcule des statistiques strictement dérivées de la liste réelle renvoyée par
 * `GET /api/reservations/me` (aucune donnée ou métrique inventée).
 */
export function computePersonalReservationStats(
  reservations: readonly ReservationResponse[],
  now: Date
): PersonalReservationStats {
  let upcoming = 0;
  let ongoing = 0;
  let completed = 0;
  let cancelled = 0;
  let revoked = 0;

  const activeList: ReservationResponse[] = [];
  const historyList: ReservationResponse[] = [];

  for (const reservation of reservations) {
    const category = classifyReservation(reservation, now);
    switch (category) {
      case "UPCOMING":
        upcoming += 1;
        activeList.push(reservation);
        break;
      case "ONGOING":
        ongoing += 1;
        activeList.push(reservation);
        break;
      case "COMPLETED":
        completed += 1;
        historyList.push(reservation);
        break;
      case "CANCELLED":
        cancelled += 1;
        historyList.push(reservation);
        break;
      case "REVOKED":
        revoked += 1;
        historyList.push(reservation);
        break;
    }
  }

  activeList.sort(
    (a, b) => Date.parse(a.startAt) - Date.parse(b.startAt) || a.id.localeCompare(b.id)
  );
  historyList.sort(
    (a, b) =>
      Date.parse(b.startAt) - Date.parse(a.startAt) ||
      Date.parse(b.createdAt) - Date.parse(a.createdAt)
  );

  const nextReservation = activeList[0] ?? null;

  // Historique / récentes : privilégie les réservations passées/annulées/révoquées,
  // et complète si besoin avec d'autres réservations actives au-delà de la prochaine.
  const otherActives = activeList.slice(1);
  const recentCombined =
    historyList.length > 0
      ? historyList.slice(0, 4)
      : sortReservationsChronologically(otherActives, "start_asc").slice(0, 4);

  return {
    total: reservations.length,
    activeConfirmed: upcoming + ongoing,
    upcoming,
    ongoing,
    completed,
    cancelled,
    revoked,
    nextReservation,
    recentHistory: recentCombined,
  };
}
