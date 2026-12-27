import type {
  AdminReservationResponse,
  LoginRequest,
  ReservationResponse,
  ReservationRevokeRequest,
  RoomAvailabilityResponse,
  RoomCatalogueResponse,
  RoomPatchRequest,
  RoomResponse,
  UserResponse,
} from "@/types/contracts";

export type ApiBoundaryErrorCode =
  | "UNWIRED_API"
  | "NETWORK_ERROR"
  | "SERVER_ERROR"
  | "UNAUTHORIZED"
  | "SESSION_EXPIRED"
  | "FORBIDDEN"
  | "NOT_FOUND"
  | "CONFLICT"
  | "BAD_REQUEST";

export class ApiBoundaryError extends Error {
  readonly status: number;
  readonly code: ApiBoundaryErrorCode;
  readonly details: Record<string, string>;

  constructor(
    message: string,
    status: number,
    code: ApiBoundaryErrorCode,
    details: Record<string, string> = {}
  ) {
    super(message);
    this.name = "ApiBoundaryError";
    this.status = status;
    this.code = code;
    this.details = details;
  }
}

export interface CsrfTokenResponse {
  headerName: string;
  parameterName: string;
  token: string;
}

export interface AdminAccessCheckResult {
  authorized: true;
  status: number;
  endpoint: string;
  checkedAt: string;
}

export interface SmartCampusApiBoundary {
  readonly mode: "demo" | "api";
  login(request: LoginRequest): Promise<UserResponse>;
  logout(): Promise<void>;
  listPublicRooms(): Promise<RoomCatalogueResponse[]>;
  getRoomDetail(id: string): Promise<RoomResponse>;
  checkRoomAvailability(id: string, startAtIso: string): Promise<RoomAvailabilityResponse>;
  listMyReservations(): Promise<ReservationResponse[]>;
  cancelReservation(id: string): Promise<ReservationResponse>;
  listAdminReservations(): Promise<AdminReservationResponse[]>;
  revokeReservation(
    id: string,
    request?: ReservationRevokeRequest
  ): Promise<AdminReservationResponse>;
  listAdminRooms(): Promise<RoomResponse[]>;
  patchAdminRoom(id: string, request: RoomPatchRequest): Promise<RoomResponse>;
}

/**
 * Vérifie strictement qu'une cible de redirection après connexion reste une route
 * interne relative (bloque toute redirection externe ou ambiguë).
 */
export function getSafeInternalRedirect(rawNext: string | null | undefined): string {
  if (!rawNext) {
    return "/";
  }
  const trimmed = rawNext.trim();
  if (
    !trimmed.startsWith("/") ||
    trimmed.startsWith("//") ||
    trimmed.includes("\\") ||
    trimmed.startsWith("/login") ||
    /[\r\n\0]/.test(trimmed)
  ) {
    return "/";
  }
  return trimmed;
}
