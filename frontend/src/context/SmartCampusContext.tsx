"use client";

import React, {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { ApiBoundaryError, type AdminAccessCheckResult } from "@/lib/api-boundary";
import { SmartCampusAuthClient } from "@/lib/auth-client";
import {
  createDemoDataset,
  resolveDemoProfileByEmail,
  toPublicCatalogueRoom,
  type DemoDataset,
  type DemoProfileKey,
} from "@/lib/demo-data";
import {
  AUTH_PROTOCOL_MODE,
  getApiBaseUrl,
  getReferenceNow,
  type AppMode,
  type AuthProtocolMode,
} from "@/lib/env";
import {
  addReservationDuration,
  canCancelReservation,
  canRevokeReservation,
  computeDisplayStatus,
} from "@/lib/format";
import type {
  AdminReservationSearchFilters,
  AdminRoomSearchFilters,
  AdminUserFormInput,
} from "@/lib/admin-api";
import type { RoomSearchFilters } from "@/lib/rooms-api";
import { validateRoomEdit } from "@/lib/validation";
import type {
  AdminReservationResponse,
  EquipmentSummary,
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

const DEMO_SESSION_KEY = "smartcampus_demo_profile";

export interface SmartCampusContextValue {
  appMode: AppMode;
  authProtocol: AuthProtocolMode;
  isDemoMode: boolean;
  hydrated: boolean;
  now: Date;
  currentUser: UserResponse | null;
  sessionExpired: boolean;
  sessionExpiresAt: string | null;
  demoUsers: Record<DemoProfileKey, UserResponse> | null;
  equipments: EquipmentSummary[];
  knownApiBuildings: string[];
  publicRooms: RoomCatalogueResponse[];
  adminRooms: RoomResponse[];
  myReservations: ReservationResponse[];
  myReservationsLoaded: boolean;
  myReservationsLoading: boolean;
  myReservationsError: { kind: "error" | "forbidden"; message: string } | null;
  adminReservations: AdminReservationResponse[];
  loginWithCredentials: (email: string, password: string) => Promise<UserResponse>;
  loginAsDemoProfile: (profileKey: DemoProfileKey) => Promise<UserResponse>;
  refreshCurrentUser: () => Promise<UserResponse>;
  verifyAdminAccess: () => Promise<AdminAccessCheckResult>;
  fetchApiRooms: (
    filters?: Partial<RoomSearchFilters>,
    signal?: AbortSignal
  ) => Promise<RoomCatalogueResponse[]>;
  fetchApiEquipments: (signal?: AbortSignal) => Promise<EquipmentSummary[]>;
  fetchApiEquipmentById: (id: string, signal?: AbortSignal) => Promise<EquipmentSummary>;
  fetchApiRoomDetail: (id: string, signal?: AbortSignal) => Promise<RoomResponse>;
  fetchApiRoomAvailability: (
    id: string,
    startAtIso: string,
    signal?: AbortSignal
  ) => Promise<RoomAvailabilityResponse>;
  fetchApiAllReservations: (signal?: AbortSignal) => Promise<ReservationResponse[]>;
  fetchApiMyReservations: (
    signal?: AbortSignal,
    options?: { silentOnError?: boolean }
  ) => Promise<ReservationResponse[]>;
  fetchApiReservationById: (id: string, signal?: AbortSignal) => Promise<ReservationResponse>;
  createApiReservation: (
    roomId: string,
    startAtIso: string,
    signal?: AbortSignal
  ) => Promise<ReservationResponse>;
  cancelApiReservation: (id: string, signal?: AbortSignal) => Promise<ReservationResponse>;
  fetchApiAdminRooms: (
    filters?: Partial<AdminRoomSearchFilters>,
    signal?: AbortSignal
  ) => Promise<RoomResponse[]>;
  createApiAdminRoom: (
    request: RoomCreateRequest,
    signal?: AbortSignal
  ) => Promise<RoomResponse>;
  patchApiAdminRoom: (
    id: string,
    patch: RoomPatchRequest,
    signal?: AbortSignal
  ) => Promise<RoomResponse>;
  /** Routes historiques/dupliquées `POST /api/rooms`, `PUT /api/rooms/{id}`, `DELETE /api/rooms/{id}`. */
  createApiRoom: (request: RoomCreateRequest, signal?: AbortSignal) => Promise<RoomResponse>;
  updateApiRoom: (
    id: string,
    request: RoomUpdateRequest,
    signal?: AbortSignal
  ) => Promise<RoomResponse>;
  deleteApiRoom: (id: string, signal?: AbortSignal) => Promise<void>;
  fetchApiAdminReservations: (
    filters?: Partial<AdminReservationSearchFilters>,
    signal?: AbortSignal
  ) => Promise<AdminReservationResponse[]>;
  revokeApiAdminReservation: (
    id: string,
    request?: ReservationRevokeRequest,
    signal?: AbortSignal
  ) => Promise<ReservationResponse>;
  fetchApiAdminUsers: (signal?: AbortSignal) => Promise<UserResponse[]>;
  fetchApiUsers: (signal?: AbortSignal) => Promise<UserResponse[]>;
  fetchApiUserById: (id: string, signal?: AbortSignal) => Promise<UserResponse>;
  createApiUser: (input: AdminUserFormInput, signal?: AbortSignal) => Promise<UserResponse>;
  updateApiUser: (
    id: string,
    input: AdminUserFormInput,
    signal?: AbortSignal
  ) => Promise<UserResponse>;
  deleteApiUser: (id: string, signal?: AbortSignal) => Promise<void>;
  createApiEquipment: (name: string, signal?: AbortSignal) => Promise<EquipmentSummary>;
  updateApiEquipment: (
    id: string,
    name: string,
    signal?: AbortSignal
  ) => Promise<EquipmentSummary>;
  deleteApiEquipment: (id: string, signal?: AbortSignal) => Promise<void>;
  logout: () => Promise<void>;
  clearSessionExpiredNotice: () => void;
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
    // Stockage navigateur indisponible : la session de démo reste en mémoire uniquement.
  }
}

export interface SmartCampusProviderProps {
  children: React.ReactNode;
  mode?: AppMode;
  authProtocol?: AuthProtocolMode;
  authClient?: SmartCampusAuthClient;
  initialNow?: Date;
  initialProfileKey?: DemoProfileKey | null;
  initialApiUser?: UserResponse | null;
  disableAuthDelay?: boolean;
  /** Bascule la création/édition administrative des salles vers les routes historiques `/api/rooms`. */
  legacyRoomApi?: boolean;
}

export function SmartCampusProvider({
  children,
  mode,
  authProtocol,
  authClient,
  initialNow,
  initialProfileKey,
  initialApiUser = null,
  disableAuthDelay = false,
  legacyRoomApi = false,
}: SmartCampusProviderProps) {
  const isDemoActive =
    process.env.NODE_ENV !== "production" &&
    (mode === "demo" || (mode === undefined && process.env.NEXT_PUBLIC_DEMO_MODE === "true"));

  const resolvedAppMode: AppMode = isDemoActive ? "demo" : "api";
  const resolvedProtocol: AuthProtocolMode = authProtocol ?? AUTH_PROTOCOL_MODE;

  const clientRef = useRef<SmartCampusAuthClient | null>(null);
  if (!clientRef.current) {
    clientRef.current =
      authClient ??
      new SmartCampusAuthClient({
        baseUrl: getApiBaseUrl(),
        protocol: resolvedProtocol,
      });
  }

  const [now] = useState<Date>(() => getReferenceNow(initialNow));
  const [dataset, setDataset] = useState<DemoDataset | null>(() =>
    process.env.NODE_ENV !== "production" && isDemoActive
      ? createDemoDataset(getReferenceNow(initialNow))
      : null
  );
  const [activeProfileKey, setActiveProfileKey] = useState<DemoProfileKey | null>(() =>
    process.env.NODE_ENV !== "production" && isDemoActive && initialProfileKey !== undefined
      ? initialProfileKey
      : null
  );
  const [apiUser, setApiUser] = useState<UserResponse | null>(() =>
    isDemoActive ? null : initialApiUser
  );
  const [sessionExpiresAt, setSessionExpiresAt] = useState<string | null>(null);
  const [sessionExpired, setSessionExpired] = useState<boolean>(false);

  // Cache de session (en mémoire uniquement, purgé sur déconnexion / expiration)
  const [apiEquipments, setApiEquipments] = useState<EquipmentSummary[]>([]);
  const [knownApiBuildings, setKnownApiBuildings] = useState<string[]>([]);
  const [apiMyReservations, setApiMyReservations] = useState<ReservationResponse[]>([]);
  const [apiMyReservationsLoaded, setApiMyReservationsLoaded] = useState<boolean>(false);
  const [apiMyReservationsLoading, setApiMyReservationsLoading] = useState<boolean>(false);
  const [apiMyReservationsError, setApiMyReservationsError] = useState<{
    kind: "error" | "forbidden";
    message: string;
  } | null>(null);

  // Compteur monotone empêchant toute réponse tardive de restaurer une ancienne session.
  const uiSessionGenRef = useRef<number>(0);
  const equipmentsVersionRef = useRef<number>(0);
  const myReservationsSeqRef = useRef<number>(0);
  const myReservationsAbortRef = useRef<AbortController | null>(null);

  const [hydrated, setHydrated] = useState<boolean>(() => {
    if (process.env.NODE_ENV === "production" || !isDemoActive) {
      return true;
    }
    return initialProfileKey !== undefined;
  });

  useEffect(() => {
    if (process.env.NODE_ENV === "production" || !isDemoActive || initialProfileKey !== undefined) {
      return;
    }
    const stored = readStoredDemoProfile();
    if (stored) {
      setActiveProfileKey(stored);
    }
    setHydrated(true);
  }, [isDemoActive, initialProfileKey]);

  const currentUser = useMemo<UserResponse | null>(() => {
    if (process.env.NODE_ENV !== "production" && isDemoActive) {
      if (!dataset || !activeProfileKey) {
        return null;
      }
      return dataset.users[activeProfileKey] ?? null;
    }
    return apiUser;
  }, [isDemoActive, dataset, activeProfileKey, apiUser]);

  const clearSessionExpiredNotice = useCallback(() => {
    setSessionExpired(false);
  }, []);

  const clearSessionPrivateCaches = useCallback(() => {
    equipmentsVersionRef.current += 1;
    myReservationsSeqRef.current += 1;
    myReservationsAbortRef.current?.abort();
    myReservationsAbortRef.current = null;
    setApiEquipments([]);
    setKnownApiBuildings([]);
    setApiMyReservations([]);
    setApiMyReservationsLoaded(false);
    setApiMyReservationsLoading(false);
    setApiMyReservationsError(null);
  }, []);

  const invalidateApiSessionState = useCallback(
    (markExpired: boolean) => {
      uiSessionGenRef.current += 1;
      clientRef.current?.clearSession();
      setApiUser(null);
      setSessionExpiresAt(null);
      clearSessionPrivateCaches();
      if (markExpired) {
        setSessionExpired(true);
      }
    },
    [clearSessionPrivateCaches]
  );

  const handleApiReadError = useCallback(
    (error: unknown, genAtStart: number): never => {
      if (
        error instanceof ApiBoundaryError &&
        (error.status === 401 || error.code === "SESSION_EXPIRED")
      ) {
        if (uiSessionGenRef.current === genAtStart) {
          invalidateApiSessionState(true);
        }
      }
      throw error;
    },
    [invalidateApiSessionState]
  );

  const loginWithCredentials = useCallback(
    async (email: string, password: string): Promise<UserResponse> => {
      setSessionExpired(false);

      if (process.env.NODE_ENV !== "production" && isDemoActive && dataset) {
        if (!disableAuthDelay) {
          await new Promise((resolve) => setTimeout(resolve, 160));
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
      }

      const client = clientRef.current!;
      const genBefore = uiSessionGenRef.current;
      const loginResponse = await client.login({ email, password });

      if (uiSessionGenRef.current !== genBefore) {
        client.clearSession();
        throw new ApiBoundaryError("Session annulée pendant la connexion.", 401, "UNAUTHORIZED");
      }

      uiSessionGenRef.current += 1;
      clearSessionPrivateCaches();
      setApiUser(loginResponse.user);
      setSessionExpiresAt(loginResponse.expiresAt);
      setSessionExpired(false);
      return loginResponse.user;
    },
    [isDemoActive, dataset, disableAuthDelay, clearSessionPrivateCaches]
  );

  const loginAsDemoProfile = useCallback(
    async (profileKey: DemoProfileKey): Promise<UserResponse> => {
      if (process.env.NODE_ENV === "production" || !isDemoActive || !dataset) {
        throw new ApiBoundaryError(
          "Le mode démonstration n'est pas actif dans cette configuration.",
          403,
          "FORBIDDEN"
        );
      }
      if (!disableAuthDelay) {
        await new Promise((resolve) => setTimeout(resolve, 100));
      }
      const user = dataset.users[profileKey];
      setActiveProfileKey(profileKey);
      writeStoredDemoProfile(profileKey);
      return user;
    },
    [isDemoActive, dataset, disableAuthDelay]
  );

  const refreshCurrentUser = useCallback(async (): Promise<UserResponse> => {
    if (process.env.NODE_ENV !== "production" && isDemoActive) {
      if (!currentUser) {
        throw new ApiBoundaryError("Authentification requise.", 401, "UNAUTHORIZED");
      }
      return currentUser;
    }

    const client = clientRef.current!;
    const genAtStart = uiSessionGenRef.current;
    try {
      const freshUser = await client.fetchCurrentUser();
      if (uiSessionGenRef.current !== genAtStart) {
        throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
      }
      setApiUser(freshUser);
      setSessionExpiresAt(client.getExpiresAtIso());
      return freshUser;
    } catch (error) {
      return handleApiReadError(error, genAtStart);
    }
  }, [isDemoActive, currentUser, handleApiReadError]);

  const verifyAdminAccess = useCallback(async (): Promise<AdminAccessCheckResult> => {
    if (process.env.NODE_ENV !== "production" && isDemoActive) {
      if (!currentUser) {
        throw new ApiBoundaryError("Authentification requise.", 401, "UNAUTHORIZED");
      }
      if (currentUser.role !== "ADMIN") {
        throw new ApiBoundaryError(
          "Accès refusé : seul un administrateur peut accéder à cette ressource.",
          403,
          "FORBIDDEN"
        );
      }
      return {
        authorized: true,
        status: 200,
        endpoint: "/api/admin/rooms",
        checkedAt: now.toISOString(),
      };
    }

    const client = clientRef.current!;
    const genAtStart = uiSessionGenRef.current;
    try {
      const result = await client.verifyAdminReadAccess();
      if (uiSessionGenRef.current !== genAtStart) {
        throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
      }
      return result;
    } catch (error) {
      return handleApiReadError(error, genAtStart);
    }
  }, [isDemoActive, currentUser, now, handleApiReadError]);

  const fetchApiRooms = useCallback(
    async (
      filters?: Partial<RoomSearchFilters>,
      signal?: AbortSignal
    ): Promise<RoomCatalogueResponse[]> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const rooms = await client.fetchCatalogueRooms(filters, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        // Enrichit la liste connue des bâtiments actifs sans écraser ceux hors filtre courant
        setKnownApiBuildings((prev) => {
          const merged = new Set(prev);
          let changed = false;
          for (const room of rooms) {
            if (!merged.has(room.building)) {
              merged.add(room.building);
              changed = true;
            }
          }
          if (!changed) {
            return prev;
          }
          return Array.from(merged).sort((a, b) => a.localeCompare(b, "fr"));
        });
        return rooms;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const fetchApiEquipments = useCallback(
    async (signal?: AbortSignal): Promise<EquipmentSummary[]> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      const versionAtStart = ++equipmentsVersionRef.current;
      try {
        const list = await client.fetchEquipments(signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        if (!signal?.aborted && equipmentsVersionRef.current === versionAtStart) {
          setApiEquipments(list);
        }
        return list;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const fetchApiEquipmentById = useCallback(
    async (id: string, signal?: AbortSignal): Promise<EquipmentSummary> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const equipment = await client.fetchEquipmentById(id, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        return equipment;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const fetchApiRoomDetail = useCallback(
    async (id: string, signal?: AbortSignal): Promise<RoomResponse> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const detail = await client.fetchRoomDetail(id, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        return detail;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const fetchApiRoomAvailability = useCallback(
    async (
      id: string,
      startAtIso: string,
      signal?: AbortSignal
    ): Promise<RoomAvailabilityResponse> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const result = await client.fetchRoomAvailability(id, startAtIso, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        return result;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const fetchApiAllReservations = useCallback(
    async (signal?: AbortSignal): Promise<ReservationResponse[]> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const list = await client.fetchAllReservations(signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        return list;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const fetchApiMyReservations = useCallback(
    async (
      externalSignal?: AbortSignal,
      options?: { silentOnError?: boolean }
    ): Promise<ReservationResponse[]> => {
      const silentOnError = options?.silentOnError === true;
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      myReservationsAbortRef.current?.abort();
      const controller = new AbortController();
      myReservationsAbortRef.current = controller;
      const mySeq = ++myReservationsSeqRef.current;

      const onExternalAbort = () => controller.abort();
      if (externalSignal) {
        if (externalSignal.aborted) {
          controller.abort();
        } else {
          externalSignal.addEventListener("abort", onExternalAbort, { once: true });
        }
      }

      if (!silentOnError) {
        setApiMyReservationsLoading(true);
        setApiMyReservationsError(null);
      }

      try {
        const list = await client.fetchMyReservations(controller.signal);
        if (uiSessionGenRef.current !== genAtStart || myReservationsSeqRef.current !== mySeq) {
          throw new ApiBoundaryError("Requête obsolète.", 401, "UNAUTHORIZED");
        }
        myReservationsAbortRef.current = null;
        const ownedList = apiUser ? list.filter((item) => item.userId === apiUser.id) : list;
        setApiMyReservations(ownedList);
        setApiMyReservationsLoaded(true);
        setApiMyReservationsError(null);
        return ownedList;
      } catch (error) {
        const isAbort =
          (error instanceof DOMException && error.name === "AbortError") ||
          (error instanceof Error && error.name === "AbortError");
        if (isAbort || myReservationsSeqRef.current !== mySeq || uiSessionGenRef.current !== genAtStart) {
          throw error;
        }
        myReservationsAbortRef.current = null;
        if (error instanceof ApiBoundaryError) {
          if (error.status === 401 || error.code === "SESSION_EXPIRED") {
            return handleApiReadError(error, genAtStart);
          }
          if (!silentOnError) {
            if (error.status === 403 || error.code === "FORBIDDEN") {
              setApiMyReservationsError({ kind: "forbidden", message: error.message });
            } else {
              setApiMyReservationsError({ kind: "error", message: error.message });
            }
          }
          throw error;
        }
        if (!silentOnError) {
          const message = "Impossible de charger tes réservations pour le moment.";
          setApiMyReservationsError({ kind: "error", message });
        }
        throw error;
      } finally {
        externalSignal?.removeEventListener("abort", onExternalAbort);
        if (
          myReservationsSeqRef.current === mySeq &&
          uiSessionGenRef.current === genAtStart
        ) {
          setApiMyReservationsLoading(false);
        }
      }
    },
    [apiUser, handleApiReadError]
  );

  const fetchApiReservationById = useCallback(
    async (id: string, signal?: AbortSignal): Promise<ReservationResponse> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const reservation = await client.fetchReservationById(id, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        return reservation;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const createApiReservation = useCallback(
    async (
      roomId: string,
      startAtIso: string,
      signal?: AbortSignal
    ): Promise<ReservationResponse> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const created = await client.createReservation(
          { roomId, startAt: startAtIso },
          signal
        );
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        setApiMyReservations((prev) => {
          const withoutDup = prev.filter((item) => item.id !== created.id);
          return [created, ...withoutDup];
        });
        setApiMyReservationsLoaded(true);
        setApiMyReservationsError(null);
        void fetchApiMyReservations(undefined, { silentOnError: true }).catch(() => {
          // La réservation créée est déjà intégrée localement ; une erreur réseau transitoire de rafraîchissement n'efface pas l'état confirmé.
        });
        return created;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [fetchApiMyReservations, handleApiReadError]
  );

  const cancelApiReservation = useCallback(
    async (id: string, signal?: AbortSignal): Promise<ReservationResponse> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const updated = await client.cancelReservation(id, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        setApiMyReservations((prev) => {
          const exists = prev.some((item) => item.id === updated.id);
          return exists
            ? prev.map((item) => (item.id === updated.id ? updated : item))
            : [updated, ...prev];
        });
        setApiMyReservationsLoaded(true);
        void fetchApiMyReservations(undefined, { silentOnError: true }).catch(() => {
          // La réservation annulée est déjà mise à jour avec la réponse serveur ; une erreur réseau de rafraîchissement n'efface pas l'écran.
        });
        return updated;
      } catch (error) {
        if (
          error instanceof ApiBoundaryError &&
          error.status === 409 &&
          uiSessionGenRef.current === genAtStart
        ) {
          // Modification concurrente (révocation / annulation / expiration) : resynchronise la liste depuis le serveur.
          void fetchApiMyReservations(undefined, { silentOnError: true }).catch(() => {
            // Non bloquant : l'erreur 409 reste remontée au composant appelant.
          });
        }
        return handleApiReadError(error, genAtStart);
      }
    },
    [fetchApiMyReservations, handleApiReadError]
  );

  const fetchApiAdminRooms = useCallback(
    async (
      filters?: Partial<AdminRoomSearchFilters>,
      signal?: AbortSignal
    ): Promise<RoomResponse[]> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const rooms = await client.fetchAdminRooms(filters, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        setKnownApiBuildings((prev) => {
          const merged = new Set(prev);
          let changed = false;
          for (const room of rooms) {
            if (room.active && !merged.has(room.building)) {
              merged.add(room.building);
              changed = true;
            }
          }
          return changed ? Array.from(merged).sort((a, b) => a.localeCompare(b, "fr")) : prev;
        });
        return rooms;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const createApiAdminRoom = useCallback(
    async (request: RoomCreateRequest, signal?: AbortSignal): Promise<RoomResponse> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const created = legacyRoomApi
          ? await client.createRoom(request, signal)
          : await client.createAdminRoom(request, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        if (created.active) {
          setKnownApiBuildings((prev) =>
            prev.includes(created.building)
              ? prev
              : [...prev, created.building].sort((a, b) => a.localeCompare(b, "fr"))
          );
        }
        return created;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError, legacyRoomApi]
  );

  const patchApiAdminRoom = useCallback(
    async (
      id: string,
      patch: RoomPatchRequest,
      signal?: AbortSignal
    ): Promise<RoomResponse> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        let updated: RoomResponse;
        if (legacyRoomApi) {
          // PUT /api/rooms/{id} remplace la salle entièrement : on relit l'état courant avant de merger le patch.
          const current = await client.fetchRoomDetail(id, signal);
          const fullRequest: RoomUpdateRequest = {
            code: patch.code ?? current.code,
            name: patch.name ?? current.name,
            building: patch.building ?? current.building,
            capacity: patch.capacity ?? current.capacity,
            active: patch.active ?? current.active,
            equipmentIds: patch.equipmentIds ?? current.equipmentIds,
          };
          updated = await client.updateRoom(id, fullRequest, signal);
        } else {
          updated = await client.patchAdminRoom(id, patch, signal);
        }
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        if (updated.active) {
          setKnownApiBuildings((prev) =>
            prev.includes(updated.building)
              ? prev
              : [...prev, updated.building].sort((a, b) => a.localeCompare(b, "fr"))
          );
        }
        return updated;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError, legacyRoomApi]
  );

  const createApiRoom = useCallback(
    async (request: RoomCreateRequest, signal?: AbortSignal): Promise<RoomResponse> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const created = await client.createRoom(request, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        if (created.active) {
          setKnownApiBuildings((prev) =>
            prev.includes(created.building)
              ? prev
              : [...prev, created.building].sort((a, b) => a.localeCompare(b, "fr"))
          );
        }
        return created;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const updateApiRoom = useCallback(
    async (
      id: string,
      request: RoomUpdateRequest,
      signal?: AbortSignal
    ): Promise<RoomResponse> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const updated = await client.updateRoom(id, request, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        if (updated.active) {
          setKnownApiBuildings((prev) =>
            prev.includes(updated.building)
              ? prev
              : [...prev, updated.building].sort((a, b) => a.localeCompare(b, "fr"))
          );
        }
        return updated;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const deleteApiRoom = useCallback(
    async (id: string, signal?: AbortSignal): Promise<void> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        await client.deleteRoom(id, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const fetchApiAdminReservations = useCallback(
    async (
      filters?: Partial<AdminReservationSearchFilters>,
      signal?: AbortSignal
    ): Promise<AdminReservationResponse[]> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const list = await client.fetchAdminReservations(filters, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        return list;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const revokeApiAdminReservation = useCallback(
    async (
      id: string,
      request?: ReservationRevokeRequest,
      signal?: AbortSignal
    ): Promise<ReservationResponse> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const revoked = await client.revokeAdminReservation(id, request, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        // Si l'administrateur révoque une de ses propres réservations, met aussi à jour son cache personnel
        setApiMyReservations((prev) =>
          prev.some((item) => item.id === revoked.id)
            ? prev.map((item) => (item.id === revoked.id ? revoked : item))
            : prev
        );
        return revoked;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const fetchApiAdminUsers = useCallback(
    async (signal?: AbortSignal): Promise<UserResponse[]> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const users = await client.fetchAdminUsers(signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        return users;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const fetchApiUsers = useCallback(
    async (signal?: AbortSignal): Promise<UserResponse[]> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const users = await client.fetchUsers(signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        return users;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const fetchApiUserById = useCallback(
    async (id: string, signal?: AbortSignal): Promise<UserResponse> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const user = await client.fetchUserById(id, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        return user;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const createApiUser = useCallback(
    async (input: AdminUserFormInput, signal?: AbortSignal): Promise<UserResponse> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const created = await client.createUser(input, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        return created;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const updateApiUser = useCallback(
    async (id: string, input: AdminUserFormInput, signal?: AbortSignal): Promise<UserResponse> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const updated = await client.updateUser(id, input, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        // Si l'administrateur modifie son propre compte, synchronise l'identité affichée
        if (apiUser && updated.id === apiUser.id) {
          setApiUser(updated);
        }
        return updated;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [apiUser, handleApiReadError]
  );

  const deleteApiUser = useCallback(
    async (id: string, signal?: AbortSignal): Promise<void> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        await client.deleteUser(id, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const createApiEquipment = useCallback(
    async (name: string, signal?: AbortSignal): Promise<EquipmentSummary> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const created = await client.createEquipment(name, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        equipmentsVersionRef.current += 1;
        setApiEquipments((prev) =>
          [...prev.filter((eq) => eq.id !== created.id), created].sort((a, b) =>
            a.name.localeCompare(b.name, "fr", { sensitivity: "base" })
          )
        );
        return created;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const updateApiEquipment = useCallback(
    async (id: string, name: string, signal?: AbortSignal): Promise<EquipmentSummary> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        const updated = await client.updateEquipment(id, name, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        equipmentsVersionRef.current += 1;
        setApiEquipments((prev) =>
          prev
            .map((eq) => (eq.id === updated.id ? updated : eq))
            .sort((a, b) => a.name.localeCompare(b.name, "fr", { sensitivity: "base" }))
        );
        return updated;
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const deleteApiEquipment = useCallback(
    async (id: string, signal?: AbortSignal): Promise<void> => {
      const client = clientRef.current!;
      const genAtStart = uiSessionGenRef.current;
      try {
        await client.deleteEquipment(id, signal);
        if (uiSessionGenRef.current !== genAtStart) {
          throw new ApiBoundaryError("Session fermée.", 401, "UNAUTHORIZED");
        }
        equipmentsVersionRef.current += 1;
        setApiEquipments((prev) => prev.filter((eq) => eq.id !== id));
      } catch (error) {
        return handleApiReadError(error, genAtStart);
      }
    },
    [handleApiReadError]
  );

  const logout = useCallback(async (): Promise<void> => {
    uiSessionGenRef.current += 1;
    setSessionExpired(false);
    clearSessionPrivateCaches();

    if (process.env.NODE_ENV !== "production" && isDemoActive) {
      setActiveProfileKey(null);
      writeStoredDemoProfile(null);
      return;
    }

    setApiUser(null);
    setSessionExpiresAt(null);
    await clientRef.current?.logout();
  }, [isDemoActive, clearSessionPrivateCaches]);

  const resetDemoData = useCallback(() => {
    if (process.env.NODE_ENV === "production" || !isDemoActive) {
      return;
    }
    setDataset(createDemoDataset(now));
  }, [isDemoActive, now]);

  const getRoomById = useCallback(
    (id: string): RoomResponse | undefined => {
      if (process.env.NODE_ENV === "production" || !isDemoActive || !dataset) {
        return undefined;
      }
      return dataset.rooms.find((room) => room.id === id);
    },
    [isDemoActive, dataset]
  );

  const checkRoomAvailability = useCallback(
    (roomId: string, startAtIso: string): RoomAvailabilityResponse | null => {
      if (process.env.NODE_ENV === "production" || !isDemoActive || !dataset) {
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
    [isDemoActive, dataset]
  );

  const cancelMyReservation = useCallback(
    (id: string): ReservationResponse => {
      if (process.env.NODE_ENV === "production" || !isDemoActive || !dataset || !currentUser) {
        throw new ApiBoundaryError("Action indisponible dans ce mode.", 501, "UNWIRED_API");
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
    [isDemoActive, dataset, currentUser, now]
  );

  const revokeAdminReservation = useCallback(
    (id: string, request?: ReservationRevokeRequest): AdminReservationResponse => {
      if (process.env.NODE_ENV === "production" || !isDemoActive || !dataset || !currentUser) {
        throw new ApiBoundaryError("Action indisponible dans ce mode.", 501, "UNWIRED_API");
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
    [isDemoActive, dataset, currentUser, now]
  );

  const patchAdminRoom = useCallback(
    (id: string, patch: RoomPatchRequest): RoomResponse => {
      if (process.env.NODE_ENV === "production" || !isDemoActive || !dataset || !currentUser) {
        throw new ApiBoundaryError("Action indisponible dans ce mode.", 501, "UNWIRED_API");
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
    [isDemoActive, dataset, currentUser]
  );

  const publicRooms = useMemo<RoomCatalogueResponse[]>(() => {
    if (process.env.NODE_ENV === "production" || !isDemoActive || !dataset) {
      return [];
    }
    return dataset.rooms.filter((room) => room.active).map(toPublicCatalogueRoom);
  }, [isDemoActive, dataset]);

  const adminRooms = useMemo<RoomResponse[]>(() => {
    if (
      process.env.NODE_ENV === "production" ||
      !isDemoActive ||
      !dataset ||
      currentUser?.role !== "ADMIN"
    ) {
      return [];
    }
    return dataset.rooms;
  }, [isDemoActive, dataset, currentUser]);

  const myReservations = useMemo<ReservationResponse[]>(() => {
    if (process.env.NODE_ENV !== "production" && isDemoActive) {
      if (!dataset || !currentUser) {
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
    }
    return currentUser ? apiMyReservations : [];
  }, [isDemoActive, dataset, currentUser, now, apiMyReservations]);

  const adminReservations = useMemo<AdminReservationResponse[]>(() => {
    if (
      process.env.NODE_ENV === "production" ||
      !isDemoActive ||
      !dataset ||
      currentUser?.role !== "ADMIN"
    ) {
      return [];
    }
    return dataset.reservations.map((res) => ({
      ...res,
      displayStatus: computeDisplayStatus(res.status, res.endAt, now),
    }));
  }, [isDemoActive, dataset, currentUser, now]);

  const equipments = useMemo<EquipmentSummary[]>(() => {
    if (process.env.NODE_ENV !== "production" && isDemoActive && dataset) {
      return dataset.equipments;
    }
    return apiEquipments;
  }, [isDemoActive, dataset, apiEquipments]);

  const value = useMemo<SmartCampusContextValue>(
    () => ({
      appMode: resolvedAppMode,
      authProtocol: resolvedProtocol,
      isDemoMode: isDemoActive,
      hydrated,
      now,
      currentUser,
      sessionExpired,
      sessionExpiresAt,
      demoUsers:
        process.env.NODE_ENV !== "production" && isDemoActive && dataset ? dataset.users : null,
      equipments,
      knownApiBuildings,
      publicRooms,
      adminRooms,
      myReservations,
      myReservationsLoaded: isDemoActive ? true : apiMyReservationsLoaded,
      myReservationsLoading: isDemoActive ? false : apiMyReservationsLoading,
      myReservationsError: isDemoActive ? null : apiMyReservationsError,
      adminReservations,
      loginWithCredentials,
      loginAsDemoProfile,
      refreshCurrentUser,
      verifyAdminAccess,
      fetchApiRooms,
      fetchApiEquipments,
      fetchApiEquipmentById,
      fetchApiRoomDetail,
      fetchApiRoomAvailability,
      fetchApiAllReservations,
      fetchApiMyReservations,
      fetchApiReservationById,
      createApiReservation,
      cancelApiReservation,
      fetchApiAdminRooms,
      createApiAdminRoom,
      patchApiAdminRoom,
      createApiRoom,
      updateApiRoom,
      deleteApiRoom,
      fetchApiAdminReservations,
      revokeApiAdminReservation,
      fetchApiAdminUsers,
      fetchApiUsers,
      fetchApiUserById,
      createApiUser,
      updateApiUser,
      deleteApiUser,
      createApiEquipment,
      updateApiEquipment,
      deleteApiEquipment,
      logout,
      clearSessionExpiredNotice,
      getRoomById,
      checkRoomAvailability,
      cancelMyReservation,
      revokeAdminReservation,
      patchAdminRoom,
      resetDemoData,
    }),
    [
      resolvedAppMode,
      resolvedProtocol,
      isDemoActive,
      hydrated,
      now,
      currentUser,
      sessionExpired,
      sessionExpiresAt,
      dataset,
      equipments,
      knownApiBuildings,
      publicRooms,
      adminRooms,
      myReservations,
      apiMyReservationsLoaded,
      apiMyReservationsLoading,
      apiMyReservationsError,
      adminReservations,
      loginWithCredentials,
      loginAsDemoProfile,
      refreshCurrentUser,
      verifyAdminAccess,
      fetchApiRooms,
      fetchApiEquipments,
      fetchApiEquipmentById,
      fetchApiRoomDetail,
      fetchApiRoomAvailability,
      fetchApiAllReservations,
      fetchApiMyReservations,
      fetchApiReservationById,
      createApiReservation,
      cancelApiReservation,
      fetchApiAdminRooms,
      createApiAdminRoom,
      patchApiAdminRoom,
      createApiRoom,
      updateApiRoom,
      deleteApiRoom,
      fetchApiAdminReservations,
      revokeApiAdminReservation,
      fetchApiAdminUsers,
      fetchApiUsers,
      fetchApiUserById,
      createApiUser,
      updateApiUser,
      deleteApiUser,
      createApiEquipment,
      updateApiEquipment,
      deleteApiEquipment,
      logout,
      clearSessionExpiredNotice,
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
