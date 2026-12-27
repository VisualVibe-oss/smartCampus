"use client";

import React, { createContext, useCallback, useContext, useEffect, useMemo, useState } from "react";
import { ApiBoundaryError, PRODUCTION_UNWIRED_MESSAGE } from "@/lib/api-boundary";
import {
  createDemoDataset,
  resolveDemoProfileByEmail,
  toPublicCatalogueRoom,
  type DemoDataset,
  type DemoProfileKey,
} from "@/lib/demo-data";
import { getReferenceNow } from "@/lib/env";
import {
  addReservationDuration,
  canCancelReservation,
  canRevokeReservation,
  computeDisplayStatus,
} from "@/lib/format";
import { validateRoomEdit } from "@/lib/validation";
import type {
  AdminReservationResponse,
  EquipmentSummary,
  ReservationResponse,
  ReservationRevokeRequest,
  RoomAvailabilityResponse,
  RoomCatalogueResponse,
  RoomPatchRequest,
  RoomResponse,
  UserResponse,
} from "@/types/contracts";

const DEMO_SESSION_KEY = "smartcampus_demo_profile";

export interface SmartCampusContextValue {
  isDemoMode: boolean;
  hydrated: boolean;
  now: Date;
  currentUser: UserResponse | null;
  demoUsers: Record<DemoProfileKey, UserResponse> | null;
  equipments: EquipmentSummary[];
  publicRooms: RoomCatalogueResponse[];
  adminRooms: RoomResponse[];
  myReservations: ReservationResponse[];
  adminReservations: AdminReservationResponse[];
  loginWithCredentials: (email: string, password: string) => Promise<UserResponse>;
  loginAsDemoProfile: (profileKey: DemoProfileKey) => Promise<UserResponse>;
  logout: () => void;
  getRoomById: (id: string) => RoomResponse | undefined;
  checkRoomAvailability: (roomId: string, startAtIso: string) => RoomAvailabilityResponse | null;
  cancelMyReservation: (id: string) => ReservationResponse;
  revokeAdminReservation: (
    id: string,
    request?: ReservationRevokeRequest
  ) => AdminReservationResponse;
  patchAdminRoom: (id: string, patch: RoomPatchRequest) => RoomResponse;
  resetDemoData: () => void;
}

const SmartCampusContext = createContext<SmartCampusContextValue | null>(null);

function isDemoProfileKey(value: string | null): value is DemoProfileKey {
  return value === "student" || value === "staff" || value === "admin";
}

function readStoredDemoProfile(): DemoProfileKey | null {
  if (process.env.NODE_ENV === "production" || typeof window === "undefined") {
    return null;
  }
  try {
    const raw = window.sessionStorage.getItem(DEMO_SESSION_KEY);
    return isDemoProfileKey(raw) ? raw : null;
  } catch {
    return null;
  }
}

function writeStoredDemoProfile(key: DemoProfileKey | null): void {
  if (process.env.NODE_ENV === "production" || typeof window === "undefined") {
    return;
  }
  try {
    if (key === null) {
      window.sessionStorage.removeItem(DEMO_SESSION_KEY);
    } else {
      window.sessionStorage.setItem(DEMO_SESSION_KEY, key);
    }
  } catch {
    // Stockage navigateur indisponible : la session reste en mémoire uniquement.
  }
}

export interface SmartCampusProviderProps {
  children: React.ReactNode;
  initialNow?: Date;
  initialProfileKey?: DemoProfileKey | null;
  disableAuthDelay?: boolean;
}

export function SmartCampusProvider({
  children,
  initialNow,
  initialProfileKey,
  disableAuthDelay = false,
}: SmartCampusProviderProps) {
  const [now] = useState<Date>(() => getReferenceNow(initialNow));
  const [dataset, setDataset] = useState<DemoDataset | null>(() =>
    process.env.NODE_ENV !== "production" ? createDemoDataset(getReferenceNow(initialNow)) : null
  );
  const [activeProfileKey, setActiveProfileKey] = useState<DemoProfileKey | null>(() =>
    process.env.NODE_ENV !== "production" && initialProfileKey !== undefined
      ? initialProfileKey
      : null
  );
  const [hydrated, setHydrated] = useState<boolean>(
    () => process.env.NODE_ENV === "production" || initialProfileKey !== undefined
  );

  useEffect(() => {
    if (process.env.NODE_ENV === "production" || initialProfileKey !== undefined) {
      return;
    }
    const stored = readStoredDemoProfile();
    if (stored) {
      setActiveProfileKey(stored);
    }
    setHydrated(true);
  }, [initialProfileKey]);

  const currentUser = useMemo<UserResponse | null>(() => {
    if (process.env.NODE_ENV === "production" || !dataset || !activeProfileKey) {
      return null;
    }
    return dataset.users[activeProfileKey] ?? null;
  }, [dataset, activeProfileKey]);

  const loginWithCredentials = useCallback(
    async (email: string, password: string): Promise<UserResponse> => {
      if (!disableAuthDelay) {
        await new Promise((resolve) => setTimeout(resolve, 160));
      }
      if (process.env.NODE_ENV === "production" || !dataset) {
        throw new ApiBoundaryError(PRODUCTION_UNWIRED_MESSAGE, 503, "UNWIRED_API");
      }
      if (!password.trim()) {
        throw new ApiBoundaryError(
          "Adresse e-mail ou mot de passe incorrect.",
          401,
          "UNAUTHORIZED"
        );
      }
      const matchedKey = resolveDemoProfileByEmail(email, dataset.users);
      if (!matchedKey) {
        throw new ApiBoundaryError(
          "Adresse e-mail ou mot de passe incorrect.",
          401,
          "UNAUTHORIZED"
        );
      }
      const user = dataset.users[matchedKey];
      setActiveProfileKey(matchedKey);
      writeStoredDemoProfile(matchedKey);
      return user;
    },
    [dataset, disableAuthDelay]
  );

  const loginAsDemoProfile = useCallback(
    async (profileKey: DemoProfileKey): Promise<UserResponse> => {
      if (process.env.NODE_ENV === "production" || !dataset) {
        throw new ApiBoundaryError(PRODUCTION_UNWIRED_MESSAGE, 503, "UNWIRED_API");
      }
      if (!disableAuthDelay) {
        await new Promise((resolve) => setTimeout(resolve, 100));
      }
      const user = dataset.users[profileKey];
      setActiveProfileKey(profileKey);
      writeStoredDemoProfile(profileKey);
      return user;
    },
    [dataset, disableAuthDelay]
  );

  const logout = useCallback(() => {
    setActiveProfileKey(null);
    writeStoredDemoProfile(null);
  }, []);

  const resetDemoData = useCallback(() => {
    if (process.env.NODE_ENV === "production") {
      return;
    }
    setDataset(createDemoDataset(now));
  }, [now]);

  const getRoomById = useCallback(
    (id: string): RoomResponse | undefined => {
      if (process.env.NODE_ENV === "production" || !dataset) {
        return undefined;
      }
      return dataset.rooms.find((room) => room.id === id);
    },
    [dataset]
  );

  const checkRoomAvailability = useCallback(
    (roomId: string, startAtIso: string): RoomAvailabilityResponse | null => {
      if (process.env.NODE_ENV === "production" || !dataset) {
        return null;
      }
      const room = dataset.rooms.find((item) => item.id === roomId);
      if (!room) {
        return null;
      }
      const startMs = Date.parse(startAtIso);
      if (Number.isNaN(startMs)) {
        return null;
      }
      const normalizedStart = new Date(startMs).toISOString();
      const endAt = addReservationDuration(normalizedStart);
      const endMs = Date.parse(endAt);

      if (!room.active) {
        return {
          roomId: room.id,
          startAt: normalizedStart,
          endAt,
          available: false,
          status: "UNAVAILABLE",
        };
      }

      const hasOverlap = dataset.reservations.some((res) => {
        if (res.roomId !== room.id || res.status !== "CONFIRMED") {
          return false;
        }
        const resStart = Date.parse(res.startAt);
        const resEnd = Date.parse(res.endAt);
        return resStart < endMs && resEnd > startMs;
      });

      return {
        roomId: room.id,
        startAt: normalizedStart,
        endAt,
        available: !hasOverlap,
        status: hasOverlap ? "OCCUPIED" : "AVAILABLE",
      };
    },
    [dataset]
  );

  const cancelMyReservation = useCallback(
    (id: string): ReservationResponse => {
      if (process.env.NODE_ENV === "production" || !dataset || !currentUser) {
        throw new ApiBoundaryError("Authentification requise.", 401, "UNAUTHORIZED");
      }
      const target = dataset.reservations.find((res) => res.id === id);
      if (!target) {
        throw new ApiBoundaryError("Réservation introuvable.", 404, "NOT_FOUND");
      }
      if (!canCancelReservation(target, currentUser.id, now)) {
        throw new ApiBoundaryError(
          "Cette réservation ne peut pas être annulée dans son état courant.",
          409,
          "CONFLICT"
        );
      }

      const updated: AdminReservationResponse = {
        ...target,
        status: "CANCELLED",
        displayStatus: "CANCELLED",
        cancelledAt: now.toISOString(),
      };

      setDataset((prev) =>
        prev
          ? {
              ...prev,
              reservations: prev.reservations.map((res) => (res.id === id ? updated : res)),
            }
          : prev
      );

      return updated;
    },
    [dataset, currentUser, now]
  );

  const revokeAdminReservation = useCallback(
    (id: string, request?: ReservationRevokeRequest): AdminReservationResponse => {
      if (process.env.NODE_ENV === "production" || !dataset || !currentUser) {
        throw new ApiBoundaryError("Authentification requise.", 401, "UNAUTHORIZED");
      }
      if (currentUser.role !== "ADMIN") {
        throw new ApiBoundaryError(
          "Accès refusé : seul un administrateur peut révoquer une réservation.",
          403,
          "FORBIDDEN"
        );
      }
      const target = dataset.reservations.find((res) => res.id === id);
      if (!target) {
        throw new ApiBoundaryError("Réservation introuvable.", 404, "NOT_FOUND");
      }
      if (!canRevokeReservation(target, currentUser.role, now)) {
        throw new ApiBoundaryError(
          "Cette réservation ne peut pas être révoquée dans son état courant.",
          409,
          "CONFLICT"
        );
      }

      const normalizedReason =
        request?.reason && request.reason.trim().length > 0 ? request.reason.trim() : null;

      const updated: AdminReservationResponse = {
        ...target,
        status: "REVOKED",
        displayStatus: "REVOKED",
        revokedBy: currentUser.id,
        revokedAt: now.toISOString(),
        revocationReason: normalizedReason,
      };

      setDataset((prev) =>
        prev
          ? {
              ...prev,
              reservations: prev.reservations.map((res) => (res.id === id ? updated : res)),
            }
          : prev
      );

      return updated;
    },
    [dataset, currentUser, now]
  );

  const patchAdminRoom = useCallback(
    (id: string, patch: RoomPatchRequest): RoomResponse => {
      if (process.env.NODE_ENV === "production" || !dataset || !currentUser) {
        throw new ApiBoundaryError("Authentification requise.", 401, "UNAUTHORIZED");
      }
      if (currentUser.role !== "ADMIN") {
        throw new ApiBoundaryError(
          "Accès refusé : seul un administrateur peut modifier une salle.",
          403,
          "FORBIDDEN"
        );
      }
      const target = dataset.rooms.find((room) => room.id === id);
      if (!target) {
        throw new ApiBoundaryError("Salle introuvable.", 404, "NOT_FOUND");
      }

      const nextCode = patch.code !== undefined ? patch.code.trim() : target.code;
      const nextName = patch.name !== undefined ? patch.name.trim() : target.name;
      const nextBuilding = patch.building !== undefined ? patch.building.trim() : target.building;
      const nextCapacity = patch.capacity !== undefined ? patch.capacity : target.capacity;
      const nextActive = patch.active !== undefined ? patch.active : target.active;

      const validationErrors = validateRoomEdit(
        {
          code: nextCode,
          name: nextName,
          building: nextBuilding,
          capacity: nextCapacity,
        },
        dataset.rooms,
        id
      );

      const firstError = Object.values(validationErrors).find(Boolean);
      if (firstError) {
        throw new ApiBoundaryError(firstError, 400, "BAD_REQUEST");
      }

      let nextEquipmentIds = target.equipmentIds;
      let nextEquipments = target.equipments;
      if (patch.equipmentIds !== undefined) {
        const selected = dataset.equipments.filter((eq) => patch.equipmentIds!.includes(eq.id));
        nextEquipmentIds = selected.map((eq) => eq.id);
        nextEquipments = selected;
      }

      const updatedRoom: RoomResponse = {
        ...target,
        code: nextCode,
        name: nextName,
        building: nextBuilding,
        capacity: nextCapacity,
        active: nextActive,
        equipmentIds: nextEquipmentIds,
        equipments: nextEquipments,
      };

      setDataset((prev) => {
        if (!prev) {
          return prev;
        }
        const nextRooms = prev.rooms
          .map((room) => (room.id === id ? updatedRoom : room))
          .sort(
            (a, b) =>
              a.building.localeCompare(b.building, "fr", { sensitivity: "base" }) ||
              a.code.localeCompare(b.code, "fr", { sensitivity: "base" })
          );
        const nextReservations = prev.reservations.map((res) =>
          res.roomId === id
            ? {
                ...res,
                roomCode: updatedRoom.code,
                roomName: updatedRoom.name,
                roomBuilding: updatedRoom.building,
              }
            : res
        );
        return {
          ...prev,
          rooms: nextRooms,
          reservations: nextReservations,
        };
      });

      return updatedRoom;
    },
    [dataset, currentUser]
  );

  const publicRooms = useMemo<RoomCatalogueResponse[]>(() => {
    if (process.env.NODE_ENV === "production" || !dataset) {
      return [];
    }
    return dataset.rooms.filter((room) => room.active).map(toPublicCatalogueRoom);
  }, [dataset]);

  const adminRooms = useMemo<RoomResponse[]>(() => {
    if (process.env.NODE_ENV === "production" || !dataset || currentUser?.role !== "ADMIN") {
      return [];
    }
    return dataset.rooms;
  }, [dataset, currentUser]);

  const myReservations = useMemo<ReservationResponse[]>(() => {
    if (process.env.NODE_ENV === "production" || !dataset || !currentUser) {
      return [];
    }
    return dataset.reservations
      .filter((res) => res.userId === currentUser.id)
      .map((res) => ({
        id: res.id,
        roomId: res.roomId,
        roomCode: res.roomCode,
        roomName: res.roomName,
        roomBuilding: res.roomBuilding,
        userId: res.userId,
        startAt: res.startAt,
        endAt: res.endAt,
        status: res.status,
        displayStatus: computeDisplayStatus(res.status, res.endAt, now),
        createdAt: res.createdAt,
        cancelledAt: res.cancelledAt,
        revokedBy: res.revokedBy,
        revokedAt: res.revokedAt,
        revocationReason: res.revocationReason,
      }));
  }, [dataset, currentUser, now]);

  const adminReservations = useMemo<AdminReservationResponse[]>(() => {
    if (process.env.NODE_ENV === "production" || !dataset || currentUser?.role !== "ADMIN") {
      return [];
    }
    return dataset.reservations.map((res) => ({
      ...res,
      displayStatus: computeDisplayStatus(res.status, res.endAt, now),
    }));
  }, [dataset, currentUser, now]);

  const value = useMemo<SmartCampusContextValue>(
    () => ({
      isDemoMode: process.env.NODE_ENV !== "production",
      hydrated,
      now,
      currentUser,
      demoUsers: process.env.NODE_ENV !== "production" && dataset ? dataset.users : null,
      equipments: process.env.NODE_ENV !== "production" && dataset ? dataset.equipments : [],
      publicRooms,
      adminRooms,
      myReservations,
      adminReservations,
      loginWithCredentials,
      loginAsDemoProfile,
      logout,
      getRoomById,
      checkRoomAvailability,
      cancelMyReservation,
      revokeAdminReservation,
      patchAdminRoom,
      resetDemoData,
    }),
    [
      hydrated,
      now,
      currentUser,
      dataset,
      publicRooms,
      adminRooms,
      myReservations,
      adminReservations,
      loginWithCredentials,
      loginAsDemoProfile,
      logout,
      getRoomById,
      checkRoomAvailability,
      cancelMyReservation,
      revokeAdminReservation,
      patchAdminRoom,
      resetDemoData,
    ]
  );

  return <SmartCampusContext.Provider value={value}>{children}</SmartCampusContext.Provider>;
}

export function useSmartCampus(): SmartCampusContextValue {
  const ctx = useContext(SmartCampusContext);
  if (!ctx) {
    throw new Error("useSmartCampus doit être utilisé à l'intérieur de SmartCampusProvider.");
  }
  return ctx;
}
