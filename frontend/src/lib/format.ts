import type {
  AdminReservationResponse,
  ReservationDisplayStatus,
  ReservationResponse,
  ReservationStatus,
  Role,
  RoomAvailabilityStatus,
} from "@/types/contracts";

/** RG-01 : une réservation SmartCampus dure exactement 168 heures écoulées (7 × 24 h). */
export const RESERVATION_DURATION_HOURS = 168;
export const RESERVATION_DURATION_MS = RESERVATION_DURATION_HOURS * 60 * 60 * 1000;

const FORMAT_TIMEZONE = "UTC";

const longDateFormatter = new Intl.DateTimeFormat("fr-FR", {
  weekday: "long",
  day: "numeric",
  month: "long",
  year: "numeric",
  timeZone: FORMAT_TIMEZONE,
});

const shortDateFormatter = new Intl.DateTimeFormat("fr-FR", {
  day: "numeric",
  month: "short",
  year: "numeric",
  timeZone: FORMAT_TIMEZONE,
});

const dayMonthFormatter = new Intl.DateTimeFormat("fr-FR", {
  day: "numeric",
  month: "short",
  timeZone: FORMAT_TIMEZONE,
});

const timePartsFormatter = new Intl.DateTimeFormat("fr-FR", {
  hour: "2-digit",
  minute: "2-digit",
  hour12: false,
  timeZone: FORMAT_TIMEZONE,
});

export function addReservationDuration(startIso: string): string {
  const startMs = Date.parse(startIso);
  if (Number.isNaN(startMs)) {
    throw new Error(`Date ISO invalide : ${startIso}`);
  }
  return new Date(startMs + RESERVATION_DURATION_MS).toISOString();
}

export function resolveReservationEndAt(startAt: string, contractEndAt?: string | null): string {
  if (contractEndAt && !Number.isNaN(Date.parse(contractEndAt))) {
    return contractEndAt;
  }
  return addReservationDuration(startAt);
}

export function computeDisplayStatus(
  persistedStatus: ReservationStatus,
  endAtIso: string,
  now: Date
): ReservationDisplayStatus {
  if (persistedStatus === "CANCELLED") {
    return "CANCELLED";
  }
  if (persistedStatus === "REVOKED") {
    return "REVOKED";
  }
  const endMs = Date.parse(endAtIso);
  return now.getTime() >= endMs ? "COMPLETED" : "CONFIRMED";
}

export function canCancelReservation(
  reservation: Pick<ReservationResponse, "userId" | "status" | "endAt">,
  currentUserId: string,
  now: Date
): boolean {
  if (reservation.userId !== currentUserId) {
    return false;
  }
  if (reservation.status !== "CONFIRMED") {
    return false;
  }
  return now.getTime() < Date.parse(reservation.endAt);
}

export function canRevokeReservation(
  reservation: Pick<AdminReservationResponse, "status" | "endAt">,
  currentUserRole: Role,
  now: Date
): boolean {
  if (currentUserRole !== "ADMIN") {
    return false;
  }
  if (reservation.status !== "CONFIRMED") {
    return false;
  }
  return now.getTime() < Date.parse(reservation.endAt);
}

export function formatFrenchLongDate(date: Date): string {
  const formatted = longDateFormatter.format(date);
  return formatted.charAt(0).toUpperCase() + formatted.slice(1);
}

export function formatShortDate(iso: string): string {
  return shortDateFormatter.format(new Date(iso));
}

export function formatTime(iso: string): string {
  const parts = timePartsFormatter.formatToParts(new Date(iso));
  const hour = parts.find((p) => p.type === "hour")?.value ?? "00";
  const minute = parts.find((p) => p.type === "minute")?.value ?? "00";
  return `${hour} h ${minute}`;
}

export function formatDateTime(iso: string): string {
  return `${formatShortDate(iso)} à ${formatTime(iso)}`;
}

function parseTimezoneOffsetMinutes(offset: string): number {
  if (offset === "Z") {
    return 0;
  }
  const match = /^([+-])(\d{2}):(\d{2})$/.exec(offset);
  if (!match) {
    return 0;
  }
  const sign = match[1] === "-" ? -1 : 1;
  return sign * (Number(match[2]) * 60 + Number(match[3]));
}

/**
 * Formate un instant ISO serveur dans le fuseau explicite choisi (`Z`, `+01:00`, `+02:00`),
 * en mentionnant toujours ce fuseau pour éviter toute ambiguïté.
 */
export function formatDateTimeInExplicitZone(iso: string, timezoneOffset: string): string {
  const utcMs = Date.parse(iso);
  if (Number.isNaN(utcMs)) {
    return iso;
  }
  const offsetMinutes = parseTimezoneOffsetMinutes(timezoneOffset);
  const shiftedIso = new Date(utcMs + offsetMinutes * 60 * 1000).toISOString();
  const zoneLabel = timezoneOffset === "Z" ? "UTC" : `UTC${timezoneOffset}`;
  return `${formatShortDate(shiftedIso)} à ${formatTime(shiftedIso)} (${zoneLabel})`;
}

export function formatDateRange(startIso: string, endIso: string): string {
  const start = new Date(startIso);
  const end = new Date(endIso);
  const sameYear = start.getUTCFullYear() === end.getUTCFullYear();
  const sameMonth = sameYear && start.getUTCMonth() === end.getUTCMonth();

  if (sameMonth) {
    return `Du ${start.getUTCDate()} au ${shortDateFormatter.format(end)}`;
  }
  if (sameYear) {
    return `Du ${dayMonthFormatter.format(start)} au ${shortDateFormatter.format(end)}`;
  }
  return `Du ${shortDateFormatter.format(start)} au ${shortDateFormatter.format(end)}`;
}

export function formatUpcomingSentence(startIso: string, now: Date): string {
  const start = new Date(startIso);
  const nowDay = Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate());
  const startDay = Date.UTC(start.getUTCFullYear(), start.getUTCMonth(), start.getUTCDate());
  const diffDays = Math.round((startDay - nowDay) / (24 * 60 * 60 * 1000));
  const hourStr = formatTime(startIso);

  if (start.getTime() <= now.getTime()) {
    return `Ta réservation en cours se poursuit jusqu'au ${formatDateTime(addReservationDuration(startIso))}.`;
  }
  if (diffDays === 0) {
    return `Ta prochaine réservation commence aujourd'hui à ${hourStr}.`;
  }
  if (diffDays === 1) {
    return `Ta prochaine réservation commence demain à ${hourStr}.`;
  }
  return `Ta prochaine réservation commence le ${formatShortDate(startIso)} à ${hourStr}.`;
}

export function getRoleLabel(role: Role): string {
  switch (role) {
    case "STUDENT":
      return "Étudiant";
    case "STAFF":
      return "Personnel";
    case "ADMIN":
      return "Administrateur";
  }
}

export function getDemoRoleSummary(role: Role): string {
  switch (role) {
    case "STUDENT":
      return "Accueil personnel, catalogue des salles et suivi de ses réservations.";
    case "STAFF":
      return "Même espace membre avec identité et rôle Personnel.";
    case "ADMIN":
      return "Espace membre enrichi du menu Administration (réservations et salles).";
  }
}

export interface StatusBadgeMeta {
  label: string;
  tone: "confirmed" | "completed" | "cancelled" | "revoked";
}

export function getReservationStatusMeta(status: ReservationDisplayStatus): StatusBadgeMeta {
  switch (status) {
    case "CONFIRMED":
      return { label: "Confirmée", tone: "confirmed" };
    case "COMPLETED":
      return { label: "Terminée", tone: "completed" };
    case "CANCELLED":
      return { label: "Annulée", tone: "cancelled" };
    case "REVOKED":
      return { label: "Révoquée", tone: "revoked" };
  }
}

export function getAvailabilityMeta(status: RoomAvailabilityStatus): {
  label: string;
  tone: "confirmed" | "revoked" | "cancelled";
  description: string;
} {
  switch (status) {
    case "AVAILABLE":
      return {
        label: "Disponible (libre)",
        tone: "confirmed",
        description:
          "Salle active sans réservation confirmée qui chevauche l'intervalle [début, fin) de 168 heures.",
      };
    case "OCCUPIED":
      return {
        label: "Occupée",
        tone: "revoked",
        description:
          "Au moins une réservation confirmée chevauche déjà cet intervalle [début, fin) de 168 heures.",
      };
    case "UNAVAILABLE":
      return {
        label: "Indisponible (désactivée)",
        tone: "cancelled",
        description:
          "Cette salle est actuellement désactivée par l'administration et ne peut pas être réservée.",
      };
  }
}

export function getInitials(fullName: string): string {
  const words = fullName
    .trim()
    .split(/\s+/)
    .filter(Boolean);
  if (words.length === 0) {
    return "SC";
  }
  if (words.length === 1) {
    return words[0]!.slice(0, 2).toUpperCase();
  }
  return `${words[0]![0] ?? ""}${words[words.length - 1]![0] ?? ""}`.toUpperCase();
}

export function getFirstName(fullName: string): string {
  return fullName.trim().split(/\s+/)[0] ?? fullName;
}
