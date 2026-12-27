import { IS_DEMO_MODE } from "@/lib/env";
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

export class ApiBoundaryError extends Error {
  readonly status: number;
  readonly code: "UNWIRED_API" | "UNAUTHORIZED" | "FORBIDDEN" | "NOT_FOUND" | "CONFLICT" | "BAD_REQUEST";

  constructor(
    message: string,
    status: number,
    code: ApiBoundaryError["code"]
  ) {
    super(message);
    this.name = "ApiBoundaryError";
    this.status = status;
    this.code = code;
  }
}

export interface SmartCampusApiBoundary {
  readonly mode: "demo" | "production-unwired";
  login(request: LoginRequest): Promise<UserResponse>;
  logout(): Promise<void>;
  listPublicRooms(): Promise<RoomCatalogueResponse[]>;
  getRoomDetail(id: string): Promise<RoomResponse>;
  checkRoomAvailability(id: string, startAtIso: string): Promise<RoomAvailabilityResponse>;
  listMyReservations(): Promise<ReservationResponse[]>;
  cancelReservation(id: string): Promise<ReservationResponse>;
  listAdminReservations(): Promise<AdminReservationResponse[]>;
  revokeReservation(id: string, request?: ReservationRevokeRequest): Promise<AdminReservationResponse>;
  listAdminRooms(): Promise<RoomResponse[]>;
  patchAdminRoom(id: string, request: RoomPatchRequest): Promise<RoomResponse>;
}

export const PRODUCTION_UNWIRED_MESSAGE =
  "Le service d'authentification Spring Boot n'est pas encore raccordé à cette interface (SC-68). Aucune session n'a été créée.";

/**
 * En build de production (IS_DEMO_MODE === false), toute tentative de connexion
 * ou d'accès protégé sans raccordement API réel est explicitement refusée sans
 * jamais fabriquer de session fictive.
 */
export function assertDemoModeAllowed(): void {
  if (!IS_DEMO_MODE) {
    throw new ApiBoundaryError(PRODUCTION_UNWIRED_MESSAGE, 503, "UNWIRED_API");
  }
}
