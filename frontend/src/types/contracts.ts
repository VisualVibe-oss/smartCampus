export type Role = "STUDENT" | "STAFF" | "ADMIN";

export type ReservationStatus = "CONFIRMED" | "CANCELLED" | "REVOKED";

export type ReservationDisplayStatus =
  | "CONFIRMED"
  | "COMPLETED"
  | "CANCELLED"
  | "REVOKED";

export type RoomAvailabilityStatus = "AVAILABLE" | "OCCUPIED" | "UNAVAILABLE";

export interface UserResponse {
  id: string;
  email: string;
  fullName: string;
  role: Role;
  active: boolean;
  createdAt: string;
}

export interface UserCreateRequest {
  email: string;
  password: string;
  fullName: string;
  role: Role;
  active?: boolean;
}

export interface UserUpdateRequest {
  email: string;
  password?: string;
  fullName: string;
  role: Role;
  active?: boolean;
}

export interface LoginRequest {
  email: string;
  password: string;
}

export interface LoginResponse {
  token: string;
  tokenType: "Bearer";
  expiresAt: string;
  user: UserResponse;
}

export interface EquipmentSummary {
  id: string;
  name: string;
}

export interface RoomCatalogueResponse {
  id: string;
  code: string;
  name: string;
  building: string;
  capacity: number;
  equipment: EquipmentSummary[];
}

export interface RoomResponse {
  id: string;
  code: string;
  name: string;
  building: string;
  capacity: number;
  active: boolean;
  equipmentIds: string[];
  equipments: EquipmentSummary[];
}

export interface EquipmentRequest {
  name: string;
}

export interface RoomCreateRequest {
  code: string;
  name: string;
  building: string;
  capacity: number;
  active?: boolean;
  equipmentIds: string[];
}

export interface RoomPatchRequest {
  code?: string;
  name?: string;
  building?: string;
  capacity?: number;
  active?: boolean;
  equipmentIds?: string[];
}

/** Corps complet `RoomRequest.java` attendu par `PUT /api/rooms/{id}` (route historique). */
export type RoomUpdateRequest = RoomCreateRequest;

export interface RoomAvailabilityResponse {
  roomId: string;
  startAt: string;
  endAt: string;
  available: boolean;
  status: RoomAvailabilityStatus;
}

export interface ReservationCreateRequest {
  roomId: string;
  startAt: string;
}

export interface ReservationResponse {
  id: string;
  roomId: string;
  roomCode: string;
  roomName: string;
  roomBuilding: string;
  userId: string;
  startAt: string;
  endAt: string;
  status: ReservationStatus;
  displayStatus: ReservationDisplayStatus;
  createdAt: string;
  cancelledAt: string | null;
  revokedBy: string | null;
  revokedAt: string | null;
  revocationReason: string | null;
}

export interface AdminReservationResponse {
  id: string;
  roomId: string;
  roomCode: string;
  roomName: string;
  roomBuilding: string;
  userId: string;
  userFullName: string;
  userEmail: string;
  startAt: string;
  endAt: string;
  status: ReservationStatus;
  displayStatus: ReservationDisplayStatus;
  createdAt: string;
  cancelledAt: string | null;
  revokedAt: string | null;
  revokedBy: string | null;
  revocationReason: string | null;
}

export interface ReservationRevokeRequest {
  reason?: string;
}

export interface ApiErrorResponse {
  timestamp: string;
  status: number;
  error: string;
  message: string;
  path: string;
  details: Record<string, string>;
}

/**
 * Référence des endpoints Spring Boot à raccorder lors des missions SC-68 / SC-75.
 */
export const SPRING_BOOT_ENDPOINTS = {
  csrf: "GET /api/auth/csrf",
  login: "POST /api/auth/login",
  me: "GET /api/auth/me",
  refresh: "POST /api/auth/refresh",
  logout: "POST /api/auth/logout",
  roomsCatalogue: "GET /api/rooms",
  legacyCreateRoom: "POST /api/rooms",
  roomDetail: "GET /api/rooms/{id}",
  legacyUpdateRoom: "PUT /api/rooms/{id}",
  deleteRoom: "DELETE /api/rooms/{id}",
  roomAvailability: "GET /api/rooms/{id}/availability?startAt=<ISO-8601>",
  equipmentList: "GET /api/equipment",
  equipmentDetail: "GET /api/equipment/{id}",
  equipmentCreate: "POST /api/equipment",
  equipmentUpdate: "PUT /api/equipment/{id}",
  equipmentDelete: "DELETE /api/equipment/{id}",
  allReservations: "GET /api/reservations",
  myReservations: "GET /api/reservations/me",
  reservationDetail: "GET /api/reservations/{id}",
  createReservation: "POST /api/reservations",
  cancelReservation: "PATCH /api/reservations/{id}/cancel",
  usersList: "GET /api/users",
  userDetail: "GET /api/users/{id}",
  userCreate: "POST /api/users",
  userUpdate: "PUT /api/users/{id}",
  userDelete: "DELETE /api/users/{id}",
  adminUsers: "GET /api/admin/users",
  adminReservations: "GET /api/admin/reservations",
  adminRevokeReservation: "PATCH /api/admin/reservations/{id}/revoke",
  adminRooms: "GET /api/admin/rooms",
  adminCreateRoom: "POST /api/admin/rooms",
  adminPatchRoom: "PATCH /api/admin/rooms/{id}",
} as const;
