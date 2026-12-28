"use client";

import React, { useCallback, useEffect, useId, useMemo, useRef, useState } from "react";
import {
  AlertCircle,
  Ban,
  CalendarDays,
  CheckCircle2,
  ChevronDown,
  ChevronUp,
  DoorOpen,
  Pencil,
  Plus,
  Power,
  RefreshCw,
  RotateCcw,
  Search,
  ShieldCheck,
  SlidersHorizontal,
  Trash2,
  Users,
  Wrench,
} from "lucide-react";
import { ModalDialog } from "@/components/ModalDialog";
import { EmptyState, ErrorState } from "@/components/StateView";
import {
  ReservationStatusBadge,
  RoomActiveBadge,
  UserActiveBadge,
} from "@/components/StatusBadge";
import { useSmartCampus } from "@/context/SmartCampusContext";
import {
  buildRoomCreatePayload,
  buildRoomPatchPayload,
  EMPTY_ADMIN_RESERVATION_FILTERS,
  EMPTY_ADMIN_ROOM_FILTERS,
  EMPTY_ADMIN_USER_FILTERS,
  EMPTY_ADMIN_USER_FORM,
  filterAdminUsers,
  hasAdminReservationFilterErrors,
  hasAdminRoomFormErrors,
  hasAdminUserFormErrors,
  MAX_EQUIPMENT_NAME_LENGTH,
  MAX_REVOKE_REASON_LENGTH,
  MAX_ROOM_BUILDING_LENGTH,
  MAX_ROOM_CODE_LENGTH,
  MAX_ROOM_NAME_LENGTH,
  MAX_USER_EMAIL_LENGTH,
  MAX_USER_FULL_NAME_LENGTH,
  MAX_USER_PASSWORD_BYTES,
  mergeRevokedReservationIntoAdminList,
  MIN_USER_PASSWORD_LENGTH,
  validateAdminReservationSearchFilters,
  validateAdminRoomForm,
  validateAdminRoomSearchFilters,
  validateAdminUserForm,
  validateEquipmentName,
  validateRevokeReason,
  type AdminReservationFilterErrors,
  type AdminReservationSearchFilters,
  type AdminRoomFilterErrors,
  type AdminRoomFormErrors,
  type AdminRoomFormInput,
  type AdminRoomSearchFilters,
  type AdminUserFormErrors,
  type AdminUserFormInput,
  type AdminUserSearchFilters,
} from "@/lib/admin-api";
import { ApiBoundaryError, type AdminAccessCheckResult } from "@/lib/api-boundary";
import {
  canRevokeReservation,
  formatDateTime,
  formatShortDate,
  formatTime,
  getRoleLabel,
  resolveReservationEndAt,
} from "@/lib/format";
import { resolveEffectiveDisplayStatus } from "@/lib/reservations-api";
import { EXPLICIT_TIMEZONE_OPTIONS } from "@/lib/rooms-api";
import type {
  AdminReservationResponse,
  EquipmentSummary,
  ReservationDisplayStatus,
  ReservationStatus,
  Role,
  RoomResponse,
  UserResponse,
} from "@/types/contracts";

type ApiAdminTab = "rooms" | "reservations" | "equipments" | "users";

const TAB_ORDER: readonly ApiAdminTab[] = ["rooms", "reservations", "equipments", "users"];

function isAbortError(error: unknown): boolean {
  return (
    (error instanceof DOMException && error.name === "AbortError") ||
    (error instanceof Error && error.name === "AbortError")
  );
}

const EMPTY_ROOM_FORM: AdminRoomFormInput = {
  code: "",
  name: "",
  building: "",
  capacity: "",
  active: true,
  equipmentIds: [],
};

const ROLE_OPTIONS: readonly Role[] = ["STUDENT", "STAFF", "ADMIN"];

interface AdminApiWorkspaceProps {
  guardResult: AdminAccessCheckResult;
}

export function AdminApiWorkspace(_props: AdminApiWorkspaceProps) {
  void _props;
  const {
    currentUser,
    now,
    equipments,
    fetchApiEquipments,
    fetchApiEquipmentById,
    fetchApiAdminRooms,
    createApiAdminRoom,
    patchApiAdminRoom,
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
  } = useSmartCampus();

  const [activeTab, setActiveTab] = useState<ApiAdminTab>("rooms");
  const [feedback, setFeedback] = useState<{
    tab: ApiAdminTab;
    type: "success" | "error";
    text: string;
  } | null>(null);

  // Sur mobile (< 768 px), replie les filtres par défaut pour exposer rapidement les résultats
  const [isMobileViewport, setIsMobileViewport] = useState<boolean>(false);
  const [mobileRoomFiltersOpen, setMobileRoomFiltersOpen] = useState<boolean>(false);
  const [mobileResFiltersOpen, setMobileResFiltersOpen] = useState<boolean>(false);
  const [mobileUserFiltersOpen, setMobileUserFiltersOpen] = useState<boolean>(false);
  const [advancedResFiltersOpen, setAdvancedResFiltersOpen] = useState<boolean>(false);

  useEffect(() => {
    if (typeof window === "undefined" || typeof window.matchMedia !== "function") {
      return;
    }
    const mq = window.matchMedia("(max-width: 767px)");
    const sync = () => setIsMobileViewport(mq.matches);
    sync();
    mq.addEventListener("change", sync);
    return () => mq.removeEventListener("change", sync);
  }, []);

  const tabButtonRefs = useRef<Record<ApiAdminTab, HTMLButtonElement | null>>({
    rooms: null,
    reservations: null,
    equipments: null,
    users: null,
  });

  const selectTab = useCallback((nextTab: ApiAdminTab) => {
    setActiveTab(nextTab);
    setFeedback(null);
  }, []);

  // ===== État Salles =====
  const [roomFilters, setRoomFilters] = useState<AdminRoomSearchFilters>(EMPTY_ADMIN_ROOM_FILTERS);
  const [appliedRoomFilters, setAppliedRoomFilters] = useState<AdminRoomSearchFilters>(
    EMPTY_ADMIN_ROOM_FILTERS
  );
  const [roomFilterErrors, setRoomFilterErrors] = useState<AdminRoomFilterErrors>({});
  const [rooms, setRooms] = useState<RoomResponse[]>([]);
  const [allRooms, setAllRooms] = useState<RoomResponse[]>([]);
  const [roomsLoaded, setRoomsLoaded] = useState(false);
  const [roomsLoading, setRoomsLoading] = useState(true);
  const [roomsError, setRoomsError] = useState<string | null>(null);

  // Modales Salles
  const [roomModalMode, setRoomModalMode] = useState<"create" | "edit" | null>(null);
  const [editRoomTarget, setEditRoomTarget] = useState<RoomResponse | null>(null);
  const [roomForm, setRoomForm] = useState<AdminRoomFormInput>(EMPTY_ROOM_FORM);
  const [roomFormErrors, setRoomFormErrors] = useState<AdminRoomFormErrors>({});
  const [roomFormServerError, setRoomFormServerError] = useState<string | null>(null);
  const [roomSaving, setRoomSaving] = useState(false);
  const [toggleRoomTarget, setToggleRoomTarget] = useState<RoomResponse | null>(null);
  const [toggleRoomSubmitting, setToggleRoomSubmitting] = useState(false);
  const [deleteRoomTarget, setDeleteRoomTarget] = useState<RoomResponse | null>(null);
  const [deleteRoomError, setDeleteRoomError] = useState<string | null>(null);
  const [deleteRoomSubmitting, setDeleteRoomSubmitting] = useState(false);

  // ===== État Réservations =====
  const [resFilters, setResFilters] = useState<AdminReservationSearchFilters>(
    EMPTY_ADMIN_RESERVATION_FILTERS
  );
  const [appliedResFilters, setAppliedResFilters] = useState<AdminReservationSearchFilters>(
    EMPTY_ADMIN_RESERVATION_FILTERS
  );
  const [resFilterErrors, setResFilterErrors] = useState<AdminReservationFilterErrors>({});
  const [reservations, setReservations] = useState<AdminReservationResponse[]>([]);
  const [reservationsLoaded, setReservationsLoaded] = useState(false);
  const [reservationsLoading, setReservationsLoading] = useState(true);
  const [reservationsError, setReservationsError] = useState<string | null>(null);
  const [adminUsers, setAdminUsers] = useState<UserResponse[]>([]);

  // Modale Révocation
  const [revokeTarget, setRevokeTarget] = useState<AdminReservationResponse | null>(null);
  const [revokeReason, setRevokeReason] = useState("");
  const [revokeReasonError, setRevokeReasonError] = useState<string | null>(null);
  const [revokeServerError, setRevokeServerError] = useState<string | null>(null);
  const [revoking, setRevoking] = useState(false);

  // ===== État Équipements =====
  const [equipmentSearch, setEquipmentSearch] = useState("");
  const [equipmentsLoaded, setEquipmentsLoaded] = useState(false);
  const [equipmentsLoading, setEquipmentsLoading] = useState(true);
  const [equipmentsError, setEquipmentsError] = useState<string | null>(null);

  // Modales Équipements
  const [eqModalMode, setEqModalMode] = useState<"create" | "rename" | null>(null);
  const [eqEditTarget, setEqEditTarget] = useState<EquipmentSummary | null>(null);
  const [eqNameInput, setEqNameInput] = useState("");
  const [eqNameError, setEqNameError] = useState<string | null>(null);
  const [eqServerError, setEqServerError] = useState<string | null>(null);
  const [eqSaving, setEqSaving] = useState(false);
  const eqDetailAbortRef = useRef<AbortController | null>(null);
  const eqFormDirtyRef = useRef(false);
  const [eqDeleteTarget, setEqDeleteTarget] = useState<EquipmentSummary | null>(null);
  const [eqDeleteError, setEqDeleteError] = useState<string | null>(null);
  const [eqDeleting, setEqDeleting] = useState(false);

  // ===== État Utilisateurs =====
  const [userFilters, setUserFilters] = useState<AdminUserSearchFilters>(EMPTY_ADMIN_USER_FILTERS);
  const [users, setUsers] = useState<UserResponse[]>([]);
  const [usersLoaded, setUsersLoaded] = useState(false);
  const [usersLoading, setUsersLoading] = useState(true);
  const [usersError, setUsersError] = useState<string | null>(null);

  // Modales Utilisateurs
  const [userModalMode, setUserModalMode] = useState<"create" | "edit" | null>(null);
  const [editUserTarget, setEditUserTarget] = useState<UserResponse | null>(null);
  const [userForm, setUserForm] = useState<AdminUserFormInput>(EMPTY_ADMIN_USER_FORM);
  const [userFormErrors, setUserFormErrors] = useState<AdminUserFormErrors>({});
  const [userFormServerError, setUserFormServerError] = useState<string | null>(null);
  const [userSaving, setUserSaving] = useState(false);
  const [userDeleteTarget, setUserDeleteTarget] = useState<UserResponse | null>(null);
  const [userDeleteError, setUserDeleteError] = useState<string | null>(null);
  const [userDeleting, setUserDeleting] = useState(false);

  // Refs de concurrence & anti-double soumission
  const roomsSeqRef = useRef(0);
  const roomsAbortRef = useRef<AbortController | null>(null);
  const allRoomsSeqRef = useRef(0);
  const allRoomsAbortRef = useRef<AbortController | null>(null);
  const reservationsSeqRef = useRef(0);
  const reservationsAbortRef = useRef<AbortController | null>(null);
  const equipmentsSeqRef = useRef(0);
  const equipmentsAbortRef = useRef<AbortController | null>(null);
  const holderUsersAbortRef = useRef<AbortController | null>(null);
  const usersSeqRef = useRef(0);
  const usersAbortRef = useRef<AbortController | null>(null);
  const userDetailAbortRef = useRef<AbortController | null>(null);
  const userFormDirtyRef = useRef(false);

  const roomSaveInFlightRef = useRef(false);
  const toggleRoomInFlightRef = useRef(false);
  const deleteRoomInFlightRef = useRef(false);
  const revokeInFlightRef = useRef(false);
  const eqSaveInFlightRef = useRef(false);
  const eqDeleteInFlightRef = useRef(false);
  const userSaveInFlightRef = useRef(false);
  const userDeleteInFlightRef = useRef(false);
  const equipmentsSyncedRef = useRef(false);

  const roomFiltersRef = useRef(appliedRoomFilters);
  roomFiltersRef.current = appliedRoomFilters;
  const resFiltersRef = useRef(appliedResFilters);
  resFiltersRef.current = appliedResFilters;

  // IDs accessibles
  const roomNameFilterId = useId();
  const roomBuildingFilterId = useId();
  const roomActiveFilterId = useId();
  const resRoomFilterId = useId();
  const resUserFilterId = useId();
  const resStatusFilterId = useId();
  const resDisplayFilterId = useId();
  const resFromDateId = useId();
  const resFromTimeId = useId();
  const resToDateId = useId();
  const resToTimeId = useId();
  const resTzId = useId();
  const eqSearchId = useId();
  const revokeReasonId = useId();
  const eqNameInputId = useId();
  const formCodeId = useId();
  const formNameId = useId();
  const formBuildingId = useId();
  const formCapacityId = useId();
  const formActiveId = useId();
  const userSearchId = useId();
  const userRoleFilterId = useId();
  const userActiveFilterId = useId();
  const formUserEmailId = useId();
  const formUserFullNameId = useId();
  const formUserRoleId = useId();
  const formUserPasswordId = useId();
  const formUserActiveId = useId();

  const loadAllRoomsReference = useCallback(async () => {
    allRoomsAbortRef.current?.abort();
    const controller = new AbortController();
    allRoomsAbortRef.current = controller;
    const mySeq = ++allRoomsSeqRef.current;
    try {
      const list = await fetchApiAdminRooms(undefined, controller.signal);
      if (allRoomsSeqRef.current !== mySeq) {
        return;
      }
      allRoomsAbortRef.current = null;
      setAllRooms(list);
    } catch {
      // Non bloquant : la liste filtrée principale gère l'affichage d'erreur
    }
  }, [fetchApiAdminRooms]);

  const loadRooms = useCallback(
    async (
      targetFilters: AdminRoomSearchFilters,
      options: { silentOnError?: boolean } = {}
    ) => {
      const silent = options.silentOnError === true;
      const errors = validateAdminRoomSearchFilters(targetFilters);
      setRoomFilterErrors(errors);
      if (errors.name || errors.building) {
        roomsSeqRef.current += 1;
        roomsAbortRef.current?.abort();
        roomsAbortRef.current = null;
        setRoomsLoading(false);
        return;
      }

      roomsAbortRef.current?.abort();
      const controller = new AbortController();
      roomsAbortRef.current = controller;
      const mySeq = ++roomsSeqRef.current;

      if (!silent) {
        setRoomsLoading(true);
        setRoomsError(null);
      }

      try {
        const list = await fetchApiAdminRooms(targetFilters, controller.signal);
        if (roomsSeqRef.current !== mySeq) {
          return;
        }
        roomsAbortRef.current = null;
        setRooms(list);
        setAppliedRoomFilters(targetFilters);
        setRoomsLoaded(true);
        setRoomsError(null);
        if (
          targetFilters.active === "ALL" &&
          !targetFilters.name.trim() &&
          !targetFilters.building.trim()
        ) {
          setAllRooms(list);
        }
      } catch (error) {
        if (isAbortError(error) || roomsSeqRef.current !== mySeq) {
          return;
        }
        roomsAbortRef.current = null;
        if (error instanceof ApiBoundaryError && (error.status === 401 || error.code === "SESSION_EXPIRED")) {
          return;
        }
        if (!silent) {
          setRoomsError(
            error instanceof ApiBoundaryError
              ? error.message
              : "Impossible de charger les salles d'administration."
          );
        }
      } finally {
        if (roomsSeqRef.current === mySeq) {
          setRoomsLoading(false);
        }
      }
    },
    [fetchApiAdminRooms]
  );

  const loadReservations = useCallback(
    async (
      targetFilters: AdminReservationSearchFilters,
      options: { silentOnError?: boolean } = {}
    ) => {
      const silent = options.silentOnError === true;
      const { errors } = validateAdminReservationSearchFilters(targetFilters);
      setResFilterErrors(errors);
      if (hasAdminReservationFilterErrors(errors)) {
        reservationsSeqRef.current += 1;
        reservationsAbortRef.current?.abort();
        reservationsAbortRef.current = null;
        setReservationsLoading(false);
        return;
      }

      reservationsAbortRef.current?.abort();
      const controller = new AbortController();
      reservationsAbortRef.current = controller;
      const mySeq = ++reservationsSeqRef.current;

      if (!silent) {
        setReservationsLoading(true);
        setReservationsError(null);
      }

      try {
        const list = await fetchApiAdminReservations(targetFilters, controller.signal);
        if (reservationsSeqRef.current !== mySeq) {
          return;
        }
        reservationsAbortRef.current = null;
        setReservations(list);
        setAppliedResFilters(targetFilters);
        setReservationsLoaded(true);
        setReservationsError(null);
      } catch (error) {
        if (isAbortError(error) || reservationsSeqRef.current !== mySeq) {
          return;
        }
        reservationsAbortRef.current = null;
        if (error instanceof ApiBoundaryError && (error.status === 401 || error.code === "SESSION_EXPIRED")) {
          return;
        }
        if (!silent) {
          setReservationsError(
            error instanceof ApiBoundaryError
              ? error.message
              : "Impossible de charger les réservations d'administration."
          );
        }
      } finally {
        if (reservationsSeqRef.current === mySeq) {
          setReservationsLoading(false);
        }
      }
    },
    [fetchApiAdminReservations]
  );

  const invalidateInFlightEquipmentLoad = useCallback(() => {
    equipmentsSeqRef.current += 1;
    equipmentsAbortRef.current?.abort();
    equipmentsAbortRef.current = null;
    setEquipmentsLoading(false);
    setEquipmentsError(null);
  }, []);

  const loadEquipments = useCallback(
    async (options: { silentOnError?: boolean } = {}) => {
      const silent = options.silentOnError === true;
      equipmentsAbortRef.current?.abort();
      const controller = new AbortController();
      equipmentsAbortRef.current = controller;
      const mySeq = ++equipmentsSeqRef.current;

      if (!silent) {
        setEquipmentsLoading(true);
        setEquipmentsError(null);
      }

      try {
        await fetchApiEquipments(controller.signal);
        if (equipmentsSeqRef.current !== mySeq) {
          return;
        }
        equipmentsAbortRef.current = null;
        equipmentsSyncedRef.current = true;
        setEquipmentsLoaded(true);
        setEquipmentsError(null);
      } catch (error) {
        if (isAbortError(error) || equipmentsSeqRef.current !== mySeq) {
          return;
        }
        equipmentsAbortRef.current = null;
        if (error instanceof ApiBoundaryError && (error.status === 401 || error.code === "SESSION_EXPIRED")) {
          return;
        }
        if (!silent) {
          setEquipmentsError(
            error instanceof ApiBoundaryError
              ? error.message
              : "Impossible de charger les équipements."
          );
        }
      } finally {
        if (equipmentsSeqRef.current === mySeq) {
          setEquipmentsLoading(false);
        }
      }
    },
    [fetchApiEquipments]
  );

  const refreshHolderUsers = useCallback(async () => {
    holderUsersAbortRef.current?.abort();
    const controller = new AbortController();
    holderUsersAbortRef.current = controller;
    try {
      const list = await fetchApiAdminUsers(controller.signal);
      if (!controller.signal.aborted) {
        setAdminUsers(list);
      }
    } catch {
      // Non bloquant : le sélecteur titulaire reste alimenté par les réservations chargées
    }
  }, [fetchApiAdminUsers]);

  const loadUsers = useCallback(
    async (options: { silentOnError?: boolean } = {}) => {
      const silent = options.silentOnError === true;
      usersAbortRef.current?.abort();
      const controller = new AbortController();
      usersAbortRef.current = controller;
      const mySeq = ++usersSeqRef.current;

      if (!silent) {
        setUsersLoading(true);
        setUsersError(null);
      }

      try {
        const list = await fetchApiUsers(controller.signal);
        if (usersSeqRef.current !== mySeq) {
          return;
        }
        usersAbortRef.current = null;
        setUsers(list);
        setUsersLoaded(true);
        setUsersError(null);
      } catch (error) {
        if (isAbortError(error) || usersSeqRef.current !== mySeq) {
          return;
        }
        usersAbortRef.current = null;
        if (error instanceof ApiBoundaryError && (error.status === 401 || error.code === "SESSION_EXPIRED")) {
          return;
        }
        if (!silent) {
          setUsersError(
            error instanceof ApiBoundaryError
              ? error.message
              : "Impossible de charger les utilisateurs."
          );
        }
      } finally {
        if (usersSeqRef.current === mySeq) {
          setUsersLoading(false);
        }
      }
    },
    [fetchApiUsers]
  );

  // Chargement initial + purge complète lors d'un changement de compte ou démontage
  useEffect(() => {
    if (!currentUser) {
      return;
    }

    void loadRooms(EMPTY_ADMIN_ROOM_FILTERS);
    void loadReservations(EMPTY_ADMIN_RESERVATION_FILTERS);
    void loadEquipments();
    void loadUsers();
    void refreshHolderUsers();

    return () => {
      roomsSeqRef.current += 1;
      allRoomsSeqRef.current += 1;
      reservationsSeqRef.current += 1;
      equipmentsSeqRef.current += 1;
      usersSeqRef.current += 1;
      roomsAbortRef.current?.abort();
      allRoomsAbortRef.current?.abort();
      reservationsAbortRef.current?.abort();
      equipmentsAbortRef.current?.abort();
      holderUsersAbortRef.current?.abort();
      eqDetailAbortRef.current?.abort();
      usersAbortRef.current?.abort();
      userDetailAbortRef.current?.abort();
      setRooms([]);
      setAllRooms([]);
      setDeleteRoomTarget(null);
      setReservations([]);
      setAdminUsers([]);
      setUsers([]);
      setRoomsLoaded(false);
      setReservationsLoaded(false);
      setAppliedRoomFilters(EMPTY_ADMIN_ROOM_FILTERS);
      setAppliedResFilters(EMPTY_ADMIN_RESERVATION_FILTERS);
      equipmentsSyncedRef.current = false;
      setEquipmentsLoaded(false);
      setUsersLoaded(false);
    };
  }, [
    currentUser?.id,
    currentUser,
    loadRooms,
    loadReservations,
    loadEquipments,
    loadUsers,
    refreshHolderUsers,
  ]);

  // Liste consolidée des titulaires pour le filtre userId (GET /api/admin/users + réservations chargées)
  const holderOptions = useMemo(() => {
    const map = new Map<string, { id: string; label: string }>();
    for (const user of adminUsers) {
      map.set(user.id, { id: user.id, label: `${user.fullName} (${user.email})` });
    }
    for (const res of reservations) {
      if (!map.has(res.userId)) {
        map.set(res.userId, { id: res.userId, label: `${res.userFullName} (${res.userEmail})` });
      }
    }
    return Array.from(map.values()).sort((a, b) => a.label.localeCompare(b.label, "fr"));
  }, [adminUsers, reservations]);

  const sortedEquipments = useMemo(
    () =>
      [...equipments].sort((a, b) =>
        a.name.localeCompare(b.name, "fr", { sensitivity: "base" })
      ),
    [equipments]
  );

  const filteredEquipments = useMemo(() => {
    const q = equipmentSearch.trim().toLowerCase();
    if (!q) {
      return sortedEquipments;
    }
    return sortedEquipments.filter((eq) => eq.name.toLowerCase().includes(q));
  }, [sortedEquipments, equipmentSearch]);

  const filteredUsers = useMemo(() => filterAdminUsers(users, userFilters), [users, userFilters]);

  const activeUserFilterCount =
    (userFilters.search.trim() ? 1 : 0) +
    (userFilters.role ? 1 : 0) +
    (userFilters.active !== "ALL" ? 1 : 0);
  const hasUserFiltersActive = activeUserFilterCount > 0;

  const countRoomFilters = (f: AdminRoomSearchFilters) =>
    (f.active !== "ALL" ? 1 : 0) + (f.name.trim() ? 1 : 0) + (f.building.trim() ? 1 : 0);

  const countAdvancedResFilters = (f: AdminReservationSearchFilters) =>
    (f.userId ? 1 : 0) +
    (f.status ? 1 : 0) +
    (f.fromDate || f.fromTime ? 1 : 0) +
    (f.toDate || f.toTime ? 1 : 0);

  const countResFilters = (f: AdminReservationSearchFilters) =>
    (f.roomId ? 1 : 0) + (f.displayStatus ? 1 : 0) + countAdvancedResFilters(f);

  const activeRoomFilterCount = countRoomFilters(roomFilters);
  const appliedRoomFilterCount = countRoomFilters(appliedRoomFilters);
  const hasUnappliedRoomChanges =
    roomFilters.active !== appliedRoomFilters.active ||
    roomFilters.name.trim() !== appliedRoomFilters.name.trim() ||
    roomFilters.building.trim() !== appliedRoomFilters.building.trim();
  const hasRoomFiltersActive =
    activeRoomFilterCount > 0 ||
    appliedRoomFilterCount > 0 ||
    Boolean(roomFilterErrors.name || roomFilterErrors.building);

  const activeAdvancedResFilterCount = countAdvancedResFilters(resFilters);
  const activeResFilterCount = countResFilters(resFilters);
  const appliedResFilterCount = countResFilters(appliedResFilters);
  const hasUnappliedResChanges =
    resFilters.roomId !== appliedResFilters.roomId ||
    resFilters.userId !== appliedResFilters.userId ||
    resFilters.status !== appliedResFilters.status ||
    resFilters.displayStatus !== appliedResFilters.displayStatus ||
    resFilters.fromDate !== appliedResFilters.fromDate ||
    resFilters.fromTime !== appliedResFilters.fromTime ||
    resFilters.toDate !== appliedResFilters.toDate ||
    resFilters.toTime !== appliedResFilters.toTime ||
    resFilters.timezoneOffset !== appliedResFilters.timezoneOffset;
  const hasResFiltersActive =
    activeResFilterCount > 0 ||
    appliedResFilterCount > 0 ||
    hasAdminReservationFilterErrors(resFilterErrors);

  const resolveRoomLabel = useCallback(
    (roomId: string) => {
      if (!roomId) {
        return "Toutes les salles";
      }
      const found = allRooms.find((r) => r.id === roomId);
      if (!found) {
        return "Salle sélectionnée";
      }
      return `${found.code} · ${found.name} (${found.building})${found.active ? "" : " — désactivée"}`;
    },
    [allRooms]
  );

  const resolveHolderLabel = useCallback(
    (userId: string) => {
      if (!userId) {
        return "Tous les titulaires";
      }
      const found = holderOptions.find((h) => h.id === userId);
      return found?.label ?? "Titulaire sélectionné";
    },
    [holderOptions]
  );

  const selectedRoomLabel = useMemo(
    () => resolveRoomLabel(resFilters.roomId),
    [resolveRoomLabel, resFilters.roomId]
  );

  const selectedHolderLabel = useMemo(
    () => resolveHolderLabel(resFilters.userId),
    [resolveHolderLabel, resFilters.userId]
  );

  const buildRoomFilterPills = useCallback((f: AdminRoomSearchFilters) => {
    const items: string[] = [];
    if (f.name.trim()) {
      items.push(`Nom : ${f.name.trim()}`);
    }
    if (f.building.trim()) {
      items.push(`Bâtiment : ${f.building.trim()}`);
    }
    if (f.active === "ACTIVE") {
      items.push("Actives uniquement");
    } else if (f.active === "INACTIVE") {
      items.push("Désactivées uniquement");
    }
    return items;
  }, []);

  const buildResFilterPills = useCallback(
    (f: AdminReservationSearchFilters) => {
      const items: string[] = [];
      if (f.roomId) {
        items.push(`Salle : ${resolveRoomLabel(f.roomId)}`);
      }
      if (f.displayStatus) {
        const displayLabels: Record<ReservationDisplayStatus, string> = {
          CONFIRMED: "Confirmée (active)",
          COMPLETED: "Terminée",
          CANCELLED: "Annulée",
          REVOKED: "Révoquée",
        };
        items.push(`Statut : ${displayLabels[f.displayStatus]}`);
      }
      if (f.userId) {
        items.push(`Titulaire : ${resolveHolderLabel(f.userId)}`);
      }
      if (f.status) {
        const recordedLabels: Record<ReservationStatus, string> = {
          CONFIRMED: "Confirmée (inclut terminées)",
          CANCELLED: "Annulée",
          REVOKED: "Révoquée",
        };
        items.push(`Statut enregistré : ${recordedLabels[f.status]}`);
      }
      if (f.fromDate || f.fromTime) {
        items.push(`Début : ${f.fromDate || "—"} ${f.fromTime || "00:00"}`);
      }
      if (f.toDate || f.toTime) {
        items.push(`Fin : ${f.toDate || "—"} ${f.toTime || "00:00"}`);
      }
      return items;
    },
    [resolveRoomLabel, resolveHolderLabel]
  );

  const appliedRoomFilterPills = useMemo(
    () => buildRoomFilterPills(appliedRoomFilters),
    [buildRoomFilterPills, appliedRoomFilters]
  );
  const draftRoomFilterPills = useMemo(
    () => buildRoomFilterPills(roomFilters),
    [buildRoomFilterPills, roomFilters]
  );
  const appliedResFilterPills = useMemo(
    () => buildResFilterPills(appliedResFilters),
    [buildResFilterPills, appliedResFilters]
  );
  const draftResFilterPills = useMemo(
    () => buildResFilterPills(resFilters),
    [buildResFilterPills, resFilters]
  );

  // ===== Handlers Onglet Salles =====
  const handleSubmitRoomFilters = (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    void loadRooms(roomFilters);
  };

  const handleResetRoomFilters = () => {
    setRoomFilters(EMPTY_ADMIN_ROOM_FILTERS);
    setRoomFilterErrors({});
    void loadRooms(EMPTY_ADMIN_ROOM_FILTERS);
  };

  const openCreateRoomModal = () => {
    setEditRoomTarget(null);
    setRoomForm(EMPTY_ROOM_FORM);
    setRoomFormErrors({});
    setRoomFormServerError(null);
    setRoomModalMode("create");
  };

  const openEditRoomModal = (room: RoomResponse) => {
    setEditRoomTarget(room);
    setRoomForm({
      code: room.code,
      name: room.name,
      building: room.building,
      capacity: String(room.capacity),
      active: room.active,
      equipmentIds: [...room.equipmentIds],
    });
    setRoomFormErrors({});
    setRoomFormServerError(null);
    setRoomModalMode("edit");
  };

  const toggleFormEquipment = (equipmentId: string) => {
    setRoomForm((prev) => ({
      ...prev,
      equipmentIds: prev.equipmentIds.includes(equipmentId)
        ? prev.equipmentIds.filter((id) => id !== equipmentId)
        : [...prev.equipmentIds, equipmentId],
    }));
  };

  const handleSubmitRoomModal = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (roomSaveInFlightRef.current || roomSaving) {
      return;
    }

    const errors = validateAdminRoomForm(roomForm);
    setRoomFormErrors(errors);
    setRoomFormServerError(null);
    if (hasAdminRoomFormErrors(errors)) {
      return;
    }

    if (roomModalMode === "edit" && editRoomTarget) {
      const patch = buildRoomPatchPayload(editRoomTarget, roomForm);
      if (!patch) {
        setRoomFormServerError("Aucune modification détectée sur cette salle.");
        return;
      }

      roomSaveInFlightRef.current = true;
      setRoomSaving(true);
      try {
        const updated = await patchApiAdminRoom(editRoomTarget.id, patch);
        setRoomModalMode(null);
        setEditRoomTarget(null);
        setFeedback({
          tab: "rooms",
          type: "success",
          text: `La salle ${updated.code} (${updated.name}) a été mise à jour.`,
        });
        void loadRooms(roomFiltersRef.current, { silentOnError: true });
        void loadAllRoomsReference();
      } catch (error) {
        if (error instanceof ApiBoundaryError && (error.status === 401 || error.code === "SESSION_EXPIRED")) {
          return;
        }
        setRoomFormServerError(
          error instanceof ApiBoundaryError
            ? error.message
            : "Impossible de modifier cette salle."
        );
      } finally {
        roomSaveInFlightRef.current = false;
        setRoomSaving(false);
      }
      return;
    }

    if (roomModalMode === "create") {
      roomSaveInFlightRef.current = true;
      setRoomSaving(true);
      try {
        const payload = buildRoomCreatePayload(roomForm);
        const created = await createApiAdminRoom(payload);
        setRoomModalMode(null);
        setFeedback({
          tab: "rooms",
          type: "success",
          text: `La salle ${created.code} (${created.name}) a été créée.`,
        });
        void loadRooms(roomFiltersRef.current, { silentOnError: true });
        void loadAllRoomsReference();
      } catch (error) {
        if (error instanceof ApiBoundaryError && (error.status === 401 || error.code === "SESSION_EXPIRED")) {
          return;
        }
        setRoomFormServerError(
          error instanceof ApiBoundaryError
            ? error.message
            : "Impossible de créer cette salle."
        );
      } finally {
        roomSaveInFlightRef.current = false;
        setRoomSaving(false);
      }
    }
  };

  const handleConfirmToggleRoom = async () => {
    if (!toggleRoomTarget || toggleRoomInFlightRef.current || toggleRoomSubmitting) {
      return;
    }
    const target = toggleRoomTarget;
    const nextActive = !target.active;

    toggleRoomInFlightRef.current = true;
    setToggleRoomSubmitting(true);
    setFeedback(null);

    try {
      const updated = await patchApiAdminRoom(target.id, { active: nextActive });
      setToggleRoomTarget(null);
      setFeedback({
        tab: "rooms",
        type: "success",
        text: nextActive
          ? `La salle ${updated.code} a été réactivée et réapparaît dans le catalogue public.`
          : `La salle ${updated.code} a été désactivée : aucune nouvelle réservation ne sera acceptée, les réservations confirmées existantes sont conservées.`,
      });
      void loadRooms(roomFiltersRef.current, { silentOnError: true });
      void loadAllRoomsReference();
    } catch (error) {
      setToggleRoomTarget(null);
      if (error instanceof ApiBoundaryError && (error.status === 401 || error.code === "SESSION_EXPIRED")) {
        return;
      }
      setFeedback({
        tab: "rooms",
        type: "error",
        text:
          error instanceof ApiBoundaryError
            ? error.message
            : "Impossible de modifier le statut d'activation de cette salle.",
      });
    } finally {
      toggleRoomInFlightRef.current = false;
      setToggleRoomSubmitting(false);
    }
  };

  const handleConfirmDeleteRoom = async () => {
    if (!deleteRoomTarget || deleteRoomInFlightRef.current || deleteRoomSubmitting) {
      return;
    }
    const target = deleteRoomTarget;
    deleteRoomInFlightRef.current = true;
    setDeleteRoomSubmitting(true);
    setDeleteRoomError(null);

    try {
      await deleteApiRoom(target.id);
      setDeleteRoomTarget(null);
      setFeedback({
        tab: "rooms",
        type: "success",
        text: `La salle ${target.code} (${target.name}) a été supprimée.`,
      });
      void loadRooms(roomFiltersRef.current, { silentOnError: true });
      void loadAllRoomsReference();
      void loadReservations(resFiltersRef.current, { silentOnError: true });
    } catch (error) {
      if (
        error instanceof ApiBoundaryError &&
        (error.status === 401 || error.code === "SESSION_EXPIRED")
      ) {
        return;
      }
      if (error instanceof ApiBoundaryError && error.status === 409) {
        // Salle encore référencée par une réservation : resynchronise la liste des réservations
        void loadReservations(resFiltersRef.current, { silentOnError: true });
      }
      setDeleteRoomError(
        error instanceof ApiBoundaryError
          ? error.message
          : "Impossible de supprimer cette salle."
      );
    } finally {
      deleteRoomInFlightRef.current = false;
      setDeleteRoomSubmitting(false);
    }
  };

  // ===== Handlers Onglet Réservations =====
  const handleSubmitResFilters = (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    void loadReservations(resFilters);
  };

  const handleResetResFilters = () => {
    setResFilters(EMPTY_ADMIN_RESERVATION_FILTERS);
    setResFilterErrors({});
    void loadReservations(EMPTY_ADMIN_RESERVATION_FILTERS);
  };

  const handleConfirmRevoke = async () => {
    if (!revokeTarget || revokeInFlightRef.current || revoking) {
      return;
    }
    const reasonError = validateRevokeReason(revokeReason);
    setRevokeReasonError(reasonError);
    setRevokeServerError(null);
    if (reasonError) {
      return;
    }

    const target = revokeTarget;
    revokeInFlightRef.current = true;
    setRevoking(true);

    try {
      const revoked = await revokeApiAdminReservation(target.id, {
        reason: revokeReason.trim() || undefined,
      });
      // Fusion immédiate en préservant userFullName et userEmail du DTO admin
      setReservations((prev) => mergeRevokedReservationIntoAdminList(prev, revoked));
      setRevokeTarget(null);
      setRevokeReason("");
      setFeedback({
        tab: "reservations",
        type: "success",
        text: `Réservation révoquée pour ${target.userFullName}. Le créneau de la salle ${target.roomCode} a été libéré.`,
      });
      // Resynchronisation silencieuse en conservant les filtres actifs
      void loadReservations(resFiltersRef.current, { silentOnError: true });
    } catch (error) {
      if (error instanceof ApiBoundaryError && (error.status === 401 || error.code === "SESSION_EXPIRED")) {
        return;
      }
      if (error instanceof ApiBoundaryError && error.status === 409) {
        setRevokeTarget(null);
        setRevokeReason("");
        setFeedback({ tab: "reservations", type: "error", text: error.message });
        void loadReservations(resFiltersRef.current, { silentOnError: true });
      } else {
        setRevokeServerError(
          error instanceof ApiBoundaryError
            ? error.message
            : "Impossible de révoquer cette réservation."
        );
      }
    } finally {
      revokeInFlightRef.current = false;
      setRevoking(false);
    }
  };

  // ===== Handlers Onglet Équipements =====
  const openCreateEquipmentModal = () => {
    eqDetailAbortRef.current?.abort();
    eqFormDirtyRef.current = false;
    setEqEditTarget(null);
    setEqNameInput("");
    setEqNameError(null);
    setEqServerError(null);
    setEqModalMode("create");
  };

  const openRenameEquipmentModal = (eq: EquipmentSummary) => {
    eqDetailAbortRef.current?.abort();
    const controller = new AbortController();
    eqDetailAbortRef.current = controller;
    eqFormDirtyRef.current = false;
    setEqEditTarget(eq);
    setEqNameInput(eq.name);
    setEqNameError(null);
    setEqServerError(null);
    setEqModalMode("rename");

    // Rafraîchit la fiche avant renommage pour éviter d'écraser une modification concurrente
    void fetchApiEquipmentById(eq.id, controller.signal)
      .then((fresh) => {
        if (controller.signal.aborted || eqFormDirtyRef.current) {
          return;
        }
        setEqEditTarget(fresh);
        setEqNameInput(fresh.name);
      })
      .catch(() => {
        // Non bloquant : les données de la liste restent utilisables pour le renommage
      });
  };

  const handleSubmitEquipmentModal = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (eqSaveInFlightRef.current || eqSaving) {
      return;
    }
    const nameError = validateEquipmentName(eqNameInput);
    setEqNameError(nameError);
    setEqServerError(null);
    if (nameError) {
      return;
    }

    eqSaveInFlightRef.current = true;
    setEqSaving(true);
    try {
      if (eqModalMode === "rename" && eqEditTarget) {
        const updated = await updateApiEquipment(eqEditTarget.id, eqNameInput);
        invalidateInFlightEquipmentLoad();
        setEqModalMode(null);
        setEqEditTarget(null);
        setFeedback({
          tab: "equipments",
          type: "success",
          text: `L'équipement a été renommé en « ${updated.name} ».`,
        });
        void loadRooms(roomFiltersRef.current, { silentOnError: true });
        void loadAllRoomsReference();
      } else if (eqModalMode === "create") {
        const created = await createApiEquipment(eqNameInput);
        invalidateInFlightEquipmentLoad();
        if (!equipmentsSyncedRef.current) {
          setEquipmentsLoaded(true);
          void loadEquipments({ silentOnError: true });
        }
        setEqModalMode(null);
        setFeedback({
          tab: "equipments",
          type: "success",
          text: `L'équipement « ${created.name} » a été créé.`,
        });
      }
    } catch (error) {
      if (error instanceof ApiBoundaryError && (error.status === 401 || error.code === "SESSION_EXPIRED")) {
        return;
      }
      setEqServerError(
        error instanceof ApiBoundaryError
          ? error.message
          : "Impossible d'enregistrer cet équipement."
      );
    } finally {
      eqSaveInFlightRef.current = false;
      setEqSaving(false);
    }
  };

  const handleConfirmDeleteEquipment = async () => {
    if (!eqDeleteTarget || eqDeleteInFlightRef.current || eqDeleting) {
      return;
    }
    const target = eqDeleteTarget;
    eqDeleteInFlightRef.current = true;
    setEqDeleting(true);
    setEqDeleteError(null);

    try {
      await deleteApiEquipment(target.id);
      invalidateInFlightEquipmentLoad();
      setEqDeleteTarget(null);
      setFeedback({
        tab: "equipments",
        type: "success",
        text: `L'équipement « ${target.name} » a été supprimé.`,
      });
      void loadRooms(roomFiltersRef.current, { silentOnError: true });
      void loadAllRoomsReference();
    } catch (error) {
      if (error instanceof ApiBoundaryError && (error.status === 401 || error.code === "SESSION_EXPIRED")) {
        return;
      }
      setEqDeleteError(
        error instanceof ApiBoundaryError
          ? error.message
          : "Impossible de supprimer cet équipement."
      );
    } finally {
      eqDeleteInFlightRef.current = false;
      setEqDeleting(false);
    }
  };

  // ===== Handlers Onglet Utilisateurs =====
  const refreshUserRelatedData = useCallback(() => {
    void loadUsers({ silentOnError: true });
    void refreshHolderUsers();
    void loadReservations(resFiltersRef.current, { silentOnError: true });
  }, [loadUsers, refreshHolderUsers, loadReservations]);

  const openCreateUserModal = () => {
    setEditUserTarget(null);
    setUserForm(EMPTY_ADMIN_USER_FORM);
    setUserFormErrors({});
    setUserFormServerError(null);
    userFormDirtyRef.current = false;
    setUserModalMode("create");
  };

  const openEditUserModal = (user: UserResponse) => {
    userDetailAbortRef.current?.abort();
    const controller = new AbortController();
    userDetailAbortRef.current = controller;
    userFormDirtyRef.current = false;
    setEditUserTarget(user);
    setUserForm({
      email: user.email,
      fullName: user.fullName,
      role: user.role,
      password: "",
      active: user.active,
    });
    setUserFormErrors({});
    setUserFormServerError(null);
    setUserModalMode("edit");

    // Rafraîchit la fiche avant édition pour éviter d'écraser des changements concurrents
    void fetchApiUserById(user.id, controller.signal)
      .then((fresh) => {
        if (controller.signal.aborted || userFormDirtyRef.current) {
          return;
        }
        setEditUserTarget(fresh);
        setUserForm({
          email: fresh.email,
          fullName: fresh.fullName,
          role: fresh.role,
          password: "",
          active: fresh.active,
        });
      })
      .catch(() => {
        // Non bloquant : les données de la liste restent utilisables pour la modification
      });
  };

  const updateUserFormField = <K extends keyof AdminUserFormInput>(
    field: K,
    value: AdminUserFormInput[K]
  ) => {
    userFormDirtyRef.current = true;
    setUserForm((prev) => ({ ...prev, [field]: value }));
    setUserFormErrors((prev) => ({ ...prev, [field]: undefined }));
    setUserFormServerError(null);
  };

  const handleSubmitUserModal = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (userSaveInFlightRef.current || userSaving) {
      return;
    }

    const mode = userModalMode;
    const errors = validateAdminUserForm(userForm, mode ?? "edit");
    setUserFormErrors(errors);
    setUserFormServerError(null);
    if (hasAdminUserFormErrors(errors)) {
      return;
    }

    userSaveInFlightRef.current = true;
    setUserSaving(true);
    try {
      if (mode === "edit" && editUserTarget) {
        // Sécurité : un administrateur ne peut pas désactiver son propre compte
        const effectiveForm: AdminUserFormInput = {
          ...userForm,
          active: editUserTarget.id === currentUser?.id ? true : userForm.active,
        };
        const updated = await updateApiUser(editUserTarget.id, effectiveForm);
        setUserModalMode(null);
        setEditUserTarget(null);
        setFeedback({
          tab: "users",
          type: "success",
          text: `Le compte de ${updated.fullName} (${updated.email}) a été mis à jour.`,
        });
        refreshUserRelatedData();
      } else if (mode === "create") {
        const created = await createApiUser(userForm);
        setUserModalMode(null);
        setFeedback({
          tab: "users",
          type: "success",
          text: `Le compte de ${created.fullName} (${created.email}) a été créé.`,
        });
        refreshUserRelatedData();
      }
    } catch (error) {
      if (error instanceof ApiBoundaryError && (error.status === 401 || error.code === "SESSION_EXPIRED")) {
        return;
      }
      setUserFormServerError(
        error instanceof ApiBoundaryError
          ? error.message
          : "Impossible d'enregistrer cet utilisateur."
      );
    } finally {
      userSaveInFlightRef.current = false;
      setUserSaving(false);
    }
  };

  const handleConfirmDeleteUser = async () => {
    if (!userDeleteTarget || userDeleteInFlightRef.current || userDeleting) {
      return;
    }
    if (userDeleteTarget.id === currentUser?.id) {
      setUserDeleteError("Tu ne peux pas supprimer ton propre compte administrateur.");
      return;
    }
    const target = userDeleteTarget;
    userDeleteInFlightRef.current = true;
    setUserDeleting(true);
    setUserDeleteError(null);

    try {
      await deleteApiUser(target.id);
      setUserDeleteTarget(null);
      setFeedback({
        tab: "users",
        type: "success",
        text: `Le compte de ${target.fullName} (${target.email}) a été supprimé.`,
      });
      refreshUserRelatedData();
    } catch (error) {
      if (error instanceof ApiBoundaryError && (error.status === 401 || error.code === "SESSION_EXPIRED")) {
        return;
      }
      if (error instanceof ApiBoundaryError && error.status === 409) {
        setUserDeleteTarget(null);
        setFeedback({ tab: "users", type: "error", text: error.message });
        refreshUserRelatedData();
      } else {
        setUserDeleteError(
          error instanceof ApiBoundaryError
            ? error.message
            : "Impossible de supprimer cet utilisateur."
        );
      }
    } finally {
      userDeleteInFlightRef.current = false;
      setUserDeleting(false);
    }
  };

  const handleTabKeyDown = (event: React.KeyboardEvent<HTMLButtonElement>, current: ApiAdminTab) => {
    const idx = TAB_ORDER.indexOf(current);
    let nextTab: ApiAdminTab | null = null;
    if (event.key === "ArrowRight") {
      nextTab = TAB_ORDER[(idx + 1) % TAB_ORDER.length]!;
    } else if (event.key === "ArrowLeft") {
      nextTab = TAB_ORDER[(idx - 1 + TAB_ORDER.length) % TAB_ORDER.length]!;
    } else if (event.key === "Home") {
      nextTab = TAB_ORDER[0]!;
    } else if (event.key === "End") {
      nextTab = TAB_ORDER[TAB_ORDER.length - 1]!;
    }
    if (nextTab) {
      event.preventDefault();
      selectTab(nextTab);
      tabButtonRefs.current[nextTab]?.focus();
    }
  };

  const showRoomFilters = !isMobileViewport || mobileRoomFiltersOpen;
  const showResFilters = !isMobileViewport || mobileResFiltersOpen;
  const showUserFilters = !isMobileViewport || mobileUserFiltersOpen;
  const visibleFeedback = feedback && feedback.tab === activeTab ? feedback : null;

  return (
    <>
      <div className="page-header">
        <div className="card-header-row">
          <div>
            <h1 className="page-title">Gestion du campus</h1>
            <p className="page-subtitle">
              Administre les salles, supervise les réservations, gère les équipements et les comptes
              utilisateurs du campus.
            </p>
          </div>
          <span className="badge badge-confirmed" data-testid="admin-server-verified">
            <ShieldCheck size={14} aria-hidden="true" />
            <span>Espace administrateur</span>
          </span>
        </div>
      </div>

      {visibleFeedback ? (
        <div
          className={`alert ${visibleFeedback.type === "success" ? "alert-success" : "alert-error"}`}
          role={visibleFeedback.type === "error" ? "alert" : "status"}
          aria-live="polite"
          data-testid="admin-feedback"
        >
          {visibleFeedback.type === "success" ? (
            <CheckCircle2 size={18} aria-hidden="true" style={{ flexShrink: 0, marginTop: 1 }} />
          ) : (
            <AlertCircle size={18} aria-hidden="true" style={{ flexShrink: 0, marginTop: 1 }} />
          )}
          <span>{visibleFeedback.text}</span>
        </div>
      ) : null}

      <div className="admin-tabs-bar" role="tablist" aria-label="Sections d'administration">
        <button
          ref={(el) => {
            tabButtonRefs.current.rooms = el;
          }}
          type="button"
          id="tab-admin-rooms"
          role="tab"
          tabIndex={activeTab === "rooms" ? 0 : -1}
          aria-selected={activeTab === "rooms"}
          aria-controls="panel-admin-rooms"
          className="tab-btn"
          data-testid="admin-tab-rooms"
          onClick={() => selectTab("rooms")}
          onKeyDown={(event) => handleTabKeyDown(event, "rooms")}
        >
          <DoorOpen size={16} aria-hidden="true" />
          <span>Salles</span>
        </button>

        <button
          ref={(el) => {
            tabButtonRefs.current.reservations = el;
          }}
          type="button"
          id="tab-admin-reservations"
          role="tab"
          tabIndex={activeTab === "reservations" ? 0 : -1}
          aria-selected={activeTab === "reservations"}
          aria-controls="panel-admin-reservations"
          className="tab-btn"
          data-testid="admin-tab-reservations"
          onClick={() => selectTab("reservations")}
          onKeyDown={(event) => handleTabKeyDown(event, "reservations")}
        >
          <CalendarDays size={16} aria-hidden="true" />
          <span>Réservations</span>
        </button>

        <button
          ref={(el) => {
            tabButtonRefs.current.equipments = el;
          }}
          type="button"
          id="tab-admin-equipments"
          role="tab"
          tabIndex={activeTab === "equipments" ? 0 : -1}
          aria-selected={activeTab === "equipments"}
          aria-controls="panel-admin-equipments"
          className="tab-btn"
          data-testid="admin-tab-equipments"
          onClick={() => selectTab("equipments")}
          onKeyDown={(event) => handleTabKeyDown(event, "equipments")}
        >
          <Wrench size={16} aria-hidden="true" />
          <span>Équipements</span>
        </button>

        <button
          ref={(el) => {
            tabButtonRefs.current.users = el;
          }}
          type="button"
          id="tab-admin-users"
          role="tab"
          tabIndex={activeTab === "users" ? 0 : -1}
          aria-selected={activeTab === "users"}
          aria-controls="panel-admin-users"
          className="tab-btn"
          data-testid="admin-tab-users"
          onClick={() => selectTab("users")}
          onKeyDown={(event) => handleTabKeyDown(event, "users")}
        >
          <Users size={16} aria-hidden="true" />
          <span>Utilisateurs</span>
        </button>
      </div>

      {/* ==================== ONGLET 1 : SALLES ==================== */}
      {activeTab === "rooms" ? (
        <section
          id="panel-admin-rooms"
          role="tabpanel"
          aria-labelledby="tab-admin-rooms"
          className="card"
        >
          <div className="mobile-filter-bar">
            <button
              type="button"
              className="btn btn-secondary btn-sm"
              aria-expanded={showRoomFilters}
              aria-controls="admin-rooms-filters-panel"
              data-testid="admin-rooms-filters-toggle"
              onClick={() => setMobileRoomFiltersOpen((prev) => !prev)}
            >
              <SlidersHorizontal size={14} aria-hidden="true" />
              <span>
                {appliedRoomFilterCount > 0
                  ? `Filtres (${appliedRoomFilterCount} actif${appliedRoomFilterCount > 1 ? "s" : ""})`
                  : hasUnappliedRoomChanges
                    ? "Filtres (modifiés)"
                    : "Filtres"}
              </span>
              {showRoomFilters ? (
                <ChevronUp size={14} aria-hidden="true" />
              ) : (
                <ChevronDown size={14} aria-hidden="true" />
              )}
            </button>
            {isMobileViewport ? (
              <button
                type="button"
                className="btn btn-primary btn-sm"
                onClick={openCreateRoomModal}
                data-testid="admin-add-room-btn"
              >
                <Plus size={14} aria-hidden="true" />
                <span>Ajouter une salle</span>
              </button>
            ) : null}
          </div>

          <form onSubmit={handleSubmitRoomFilters} noValidate>
            {showRoomFilters ? (
              <div
                id="admin-rooms-filters-panel"
                className="filter-grid"
                style={{ gridTemplateColumns: "repeat(auto-fit, minmax(190px, 1fr))" }}
              >
                <div className="field">
                  <label htmlFor={roomNameFilterId} className="field-label">
                    Nom de salle
                  </label>
                  <div className="input-wrap">
                    <span className="input-icon" aria-hidden="true">
                      <Search size={16} />
                    </span>
                    <input
                      id={roomNameFilterId}
                      type="search"
                      className="input has-left-icon"
                      placeholder="Ex. Lavoisier"
                      value={roomFilters.name}
                      aria-invalid={Boolean(roomFilterErrors.name)}
                      onChange={(event) =>
                        setRoomFilters((prev) => ({ ...prev, name: event.target.value }))
                      }
                    />
                  </div>
                  {roomFilterErrors.name ? (
                    <p className="field-error" role="alert">
                      {roomFilterErrors.name}
                    </p>
                  ) : null}
                </div>

                <div className="field">
                  <label htmlFor={roomBuildingFilterId} className="field-label">
                    Bâtiment
                  </label>
                  <input
                    id={roomBuildingFilterId}
                    type="search"
                    className="input"
                    placeholder="Ex. Sciences"
                    value={roomFilters.building}
                    aria-invalid={Boolean(roomFilterErrors.building)}
                    onChange={(event) =>
                      setRoomFilters((prev) => ({ ...prev, building: event.target.value }))
                    }
                  />
                  {roomFilterErrors.building ? (
                    <p className="field-error" role="alert">
                      {roomFilterErrors.building}
                    </p>
                  ) : null}
                </div>

                <div className="field">
                  <label htmlFor={roomActiveFilterId} className="field-label">
                    État d&apos;activation
                  </label>
                  <select
                    id={roomActiveFilterId}
                    className="select"
                    value={roomFilters.active}
                    onChange={(event) => {
                      const nextActive = event.target.value as AdminRoomSearchFilters["active"];
                      const nextFilters = { ...roomFilters, active: nextActive };
                      setRoomFilters(nextFilters);
                      void loadRooms(nextFilters);
                    }}
                  >
                    <option value="ALL">Toutes les salles</option>
                    <option value="ACTIVE">Actives uniquement</option>
                    <option value="INACTIVE">Désactivées uniquement</option>
                  </select>
                </div>
              </div>
            ) : null}

            {!showRoomFilters && (appliedRoomFilterPills.length > 0 || hasUnappliedRoomChanges) ? (
              <div
                className="collapsed-filters-summary"
                data-testid="admin-rooms-collapsed-summary"
              >
                {appliedRoomFilterPills.length > 0 ? (
                  <>
                    <span className="collapsed-filters-label">Filtres appliqués :</span>
                    {appliedRoomFilterPills.map((label) => (
                      <span key={`applied-room-${label}`} className="filter-summary-pill">
                        {label}
                      </span>
                    ))}
                  </>
                ) : null}
                {hasUnappliedRoomChanges ? (
                  <>
                    <span className="collapsed-filters-label">
                      {appliedRoomFilterPills.length === 0
                        ? "Aucun filtre appliqué · Critères saisis non appliqués :"
                        : "Critères saisis non appliqués :"}
                    </span>
                    {draftRoomFilterPills.map((label) => (
                      <span key={`draft-room-${label}`} className="filter-summary-pill-draft">
                        {label}
                      </span>
                    ))}
                  </>
                ) : null}
              </div>
            ) : null}

            {!showRoomFilters && (roomFilterErrors.name || roomFilterErrors.building) ? (
              <div style={{ padding: "10px 16px 0" }}>
                <div className="alert alert-error" role="alert" data-testid="admin-rooms-filter-error">
                  <AlertCircle size={17} aria-hidden="true" style={{ flexShrink: 0, marginTop: 1 }} />
                  <span>{roomFilterErrors.name ?? roomFilterErrors.building}</span>
                </div>
              </div>
            ) : null}

            <div className="table-footer" style={{ borderTop: showRoomFilters ? "1px solid var(--sc-border)" : "none", borderBottom: "1px solid var(--sc-border)" }}>
              <span role="status" aria-live="polite" data-testid="admin-rooms-count">
                {roomsLoading
                  ? "Chargement des salles…"
                  : `${rooms.length} salle${rooms.length > 1 ? "s" : ""} affichée${rooms.length > 1 ? "s" : ""}`}
              </span>
              <div style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
                {showRoomFilters ? (
                  <button type="submit" className="btn btn-secondary btn-sm" disabled={roomsLoading}>
                    <Search size={14} aria-hidden="true" />
                    <span>Filtrer</span>
                  </button>
                ) : null}
                {hasRoomFiltersActive ? (
                  <button
                    type="button"
                    className="btn btn-ghost btn-sm"
                    onClick={handleResetRoomFilters}
                  >
                    <RotateCcw size={14} aria-hidden="true" />
                    <span>Réinitialiser</span>
                  </button>
                ) : null}
                <button
                  type="button"
                  className="btn btn-secondary btn-sm"
                  disabled={roomsLoading}
                  onClick={() => void loadRooms(appliedRoomFilters)}
                  data-testid="admin-refresh-rooms-btn"
                >
                  <RefreshCw size={14} aria-hidden="true" />
                  <span>Actualiser</span>
                </button>
                {!isMobileViewport ? (
                  <button
                    type="button"
                    className="btn btn-primary btn-sm"
                    onClick={openCreateRoomModal}
                    data-testid="admin-add-room-btn"
                  >
                    <Plus size={14} aria-hidden="true" />
                    <span>Ajouter une salle</span>
                  </button>
                ) : null}
              </div>
            </div>
          </form>

          {roomsError ? (
            <ErrorState
              title="Impossible de charger les salles"
              description={roomsError}
              onRetry={() => void loadRooms(roomFilters)}
            />
          ) : roomsLoading && !roomsLoaded ? (
            <div className="card-pad" role="status" aria-busy="true">
              <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
                <div className="skeleton-line" style={{ width: "45%" }} />
                <div className="skeleton-line" style={{ width: "100%", height: 40 }} />
                <div className="skeleton-line" style={{ width: "100%", height: 40 }} />
              </div>
            </div>
          ) : rooms.length === 0 ? (
            <EmptyState
              title="Aucune salle trouvée"
              description={
                hasRoomFiltersActive
                  ? "Aucune salle ne correspond aux filtres en cours."
                  : "Aucune salle n'est encore enregistrée."
              }
              actionLabel={hasRoomFiltersActive ? "Réinitialiser les filtres" : "Ajouter une salle"}
              onAction={hasRoomFiltersActive ? handleResetRoomFilters : openCreateRoomModal}
            />
          ) : (
            <>
              <div className="data-table-wrap">
                <table className="data-table admin-rooms-table">
                  <thead>
                    <tr>
                      <th scope="col">Salle</th>
                      <th scope="col">Bâtiment</th>
                      <th scope="col">Capacité</th>
                      <th scope="col">Équipements</th>
                      <th scope="col">Statut</th>
                      <th scope="col">Actions</th>
                    </tr>
                  </thead>
                  <tbody>
                    {rooms.map((room) => (
                      <tr key={room.id} data-testid={`admin-room-row-${room.code}`}>
                        <td>
                          <p className="cell-primary">{room.code}</p>
                          <p className="cell-secondary">{room.name}</p>
                        </td>
                        <td>{room.building}</td>
                        <td className="cell-nowrap">{room.capacity} places</td>
                        <td>
                          <div className="chips-list">
                            {room.equipments.length > 0 ? (
                              room.equipments.map((eq) => (
                                <span key={eq.id} className="chip">
                                  {eq.name}
                                </span>
                              ))
                            ) : (
                              <span className="cell-secondary">Aucun</span>
                            )}
                          </div>
                        </td>
                        <td>
                          <RoomActiveBadge active={room.active} />
                        </td>
                        <td>
                          <div style={{ display: "flex", alignItems: "center", gap: 6, flexWrap: "wrap" }}>
                            <button
                              type="button"
                              className="btn btn-secondary btn-sm"
                              onClick={() => openEditRoomModal(room)}
                            >
                              <Pencil size={14} aria-hidden="true" />
                              <span>Modifier</span>
                            </button>
                            {room.active ? (
                              <button
                                type="button"
                                className="btn btn-danger-outline btn-sm"
                                onClick={() => setToggleRoomTarget(room)}
                              >
                                <Power size={14} aria-hidden="true" />
                                <span>Désactiver</span>
                              </button>
                            ) : (
                              <button
                                type="button"
                                className="btn btn-secondary btn-sm"
                                onClick={() => setToggleRoomTarget(room)}
                              >
                                <Power size={14} aria-hidden="true" />
                                <span>Réactiver</span>
                              </button>
                            )}
                            <button
                              type="button"
                              className="btn btn-danger-outline btn-sm"
                              onClick={() => {
                                setDeleteRoomTarget(room);
                                setDeleteRoomError(null);
                              }}
                              data-testid="admin-delete-room-btn"
                            >
                              <Trash2 size={14} aria-hidden="true" />
                              <span>Supprimer</span>
                            </button>
                          </div>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>

              <div className="mobile-cards-list">
                {rooms.map((room) => (
                  <article
                    key={room.id}
                    className="mobile-record-card"
                    data-testid={`admin-room-card-${room.code}`}
                  >
                    <div className="mobile-record-head">
                      <div style={{ minWidth: 0 }}>
                        <p className="cell-primary">
                          {room.code} · {room.name}
                        </p>
                        <p className="cell-secondary">
                          Bâtiment {room.building} · {room.capacity} places
                        </p>
                      </div>
                      <RoomActiveBadge active={room.active} />
                    </div>
                    <div className="chips-list">
                      {room.equipments.length > 0 ? (
                        room.equipments.map((eq) => (
                          <span key={eq.id} className="chip">
                            {eq.name}
                          </span>
                        ))
                      ) : (
                        <span className="cell-secondary">Aucun équipement</span>
                      )}
                    </div>
                    <div className="mobile-record-actions">
                      <button
                        type="button"
                        className="btn btn-secondary btn-sm"
                        onClick={() => openEditRoomModal(room)}
                      >
                        <Pencil size={14} aria-hidden="true" />
                        <span>Modifier</span>
                      </button>
                      {room.active ? (
                        <button
                          type="button"
                          className="btn btn-danger-outline btn-sm"
                          onClick={() => setToggleRoomTarget(room)}
                        >
                          <Power size={14} aria-hidden="true" />
                          <span>Désactiver</span>
                        </button>
                      ) : (
                        <button
                          type="button"
                          className="btn btn-secondary btn-sm"
                          onClick={() => setToggleRoomTarget(room)}
                        >
                          <Power size={14} aria-hidden="true" />
                          <span>Réactiver</span>
                        </button>
                      )}
                      <button
                        type="button"
                        className="btn btn-danger-outline btn-sm"
                        onClick={() => {
                          setDeleteRoomTarget(room);
                          setDeleteRoomError(null);
                        }}
                        data-testid="admin-delete-room-card-btn"
                      >
                        <Trash2 size={14} aria-hidden="true" />
                        <span>Supprimer</span>
                      </button>
                    </div>
                  </article>
                ))}
              </div>
            </>
          )}
        </section>
      ) : null}

      {/* ==================== ONGLET 2 : RÉSERVATIONS ==================== */}
      {activeTab === "reservations" ? (
        <section
          id="panel-admin-reservations"
          role="tabpanel"
          aria-labelledby="tab-admin-reservations"
          className="card"
        >
          <div className="mobile-filter-bar">
            <button
              type="button"
              className="btn btn-secondary btn-sm"
              aria-expanded={showResFilters}
              aria-controls="admin-res-filters-panel"
              data-testid="admin-res-filters-toggle"
              onClick={() => setMobileResFiltersOpen((prev) => !prev)}
            >
              <SlidersHorizontal size={14} aria-hidden="true" />
              <span>
                {appliedResFilterCount > 0
                  ? `Filtres (${appliedResFilterCount} actif${appliedResFilterCount > 1 ? "s" : ""})`
                  : hasUnappliedResChanges
                    ? "Filtres (modifiés)"
                    : "Filtres"}
              </span>
              {showResFilters ? (
                <ChevronUp size={14} aria-hidden="true" />
              ) : (
                <ChevronDown size={14} aria-hidden="true" />
              )}
            </button>
            {isMobileViewport ? (
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                disabled={reservationsLoading}
                onClick={() => void loadReservations(appliedResFilters)}
                data-testid="admin-refresh-reservations-btn"
              >
                <RefreshCw size={14} aria-hidden="true" />
                <span>Actualiser</span>
              </button>
            ) : null}
          </div>

          <form onSubmit={handleSubmitResFilters} noValidate>
            {showResFilters ? (
              <div id="admin-res-filters-panel">
                <div className="admin-primary-filters">
                  <div className="field">
                    <label htmlFor={resRoomFilterId} className="field-label">
                      Salle
                    </label>
                    <select
                      id={resRoomFilterId}
                      className="select"
                      value={resFilters.roomId}
                      title={selectedRoomLabel}
                      onChange={(event) =>
                        setResFilters((prev) => ({ ...prev, roomId: event.target.value }))
                      }
                    >
                      <option value="">Toutes les salles</option>
                      {allRooms.map((room) => (
                        <option key={room.id} value={room.id}>
                          {room.code} · {room.name} ({room.building})
                          {room.active ? "" : " — désactivée"}
                        </option>
                      ))}
                    </select>
                  </div>

                  <div className="field">
                    <label htmlFor={resDisplayFilterId} className="field-label">
                      Statut
                    </label>
                    <select
                      id={resDisplayFilterId}
                      className="select"
                      value={resFilters.displayStatus}
                      onChange={(event) =>
                        setResFilters((prev) => ({
                          ...prev,
                          displayStatus: event.target.value as "" | ReservationDisplayStatus,
                        }))
                      }
                    >
                      <option value="">Tous les statuts</option>
                      <option value="CONFIRMED">Confirmée (active)</option>
                      <option value="COMPLETED">Terminée</option>
                      <option value="CANCELLED">Annulée</option>
                      <option value="REVOKED">Révoquée</option>
                    </select>
                  </div>
                </div>

                <div style={{ padding: "0 20px 14px", display: "flex", alignItems: "center", gap: 10, flexWrap: "wrap" }}>
                  <button
                    type="button"
                    className="btn btn-ghost btn-sm"
                    aria-expanded={advancedResFiltersOpen}
                    aria-controls="admin-res-advanced-filters"
                    data-testid="admin-res-advanced-toggle"
                    onClick={() => setAdvancedResFiltersOpen((prev) => !prev)}
                  >
                    <SlidersHorizontal size={14} aria-hidden="true" />
                    <span>
                      {activeAdvancedResFilterCount > 0
                        ? `Filtres avancés (${activeAdvancedResFilterCount})`
                        : "Filtres avancés"}
                    </span>
                    {advancedResFiltersOpen ? (
                      <ChevronUp size={14} aria-hidden="true" />
                    ) : (
                      <ChevronDown size={14} aria-hidden="true" />
                    )}
                  </button>
                  {resFilters.roomId ? (
                    <span className="field-hint" data-testid="admin-selected-room-hint">
                      Salle sélectionnée : <strong>{selectedRoomLabel}</strong>
                    </span>
                  ) : null}
                </div>

                {advancedResFiltersOpen ? (
                  <div id="admin-res-advanced-filters" className="admin-advanced-panel">
                    <div className="admin-advanced-grid">
                      <div className="field">
                        <label htmlFor={resUserFilterId} className="field-label">
                          Titulaire
                        </label>
                        <select
                          id={resUserFilterId}
                          className="select"
                          value={resFilters.userId}
                          title={selectedHolderLabel}
                          onChange={(event) =>
                            setResFilters((prev) => ({ ...prev, userId: event.target.value }))
                          }
                        >
                          <option value="">Tous les titulaires</option>
                          {holderOptions.map((holder) => (
                            <option key={holder.id} value={holder.id}>
                              {holder.label}
                            </option>
                          ))}
                        </select>
                        {resFilters.userId ? (
                          <span className="field-hint" data-testid="admin-selected-holder-hint">
                            Titulaire sélectionné : <strong>{selectedHolderLabel}</strong>
                          </span>
                        ) : null}
                      </div>

                      <div className="field">
                        <label htmlFor={resStatusFilterId} className="field-label">
                          Statut enregistré
                        </label>
                        <select
                          id={resStatusFilterId}
                          className="select"
                          value={resFilters.status}
                          onChange={(event) =>
                            setResFilters((prev) => ({
                              ...prev,
                              status: event.target.value as "" | ReservationStatus,
                            }))
                          }
                        >
                          <option value="">Tous les statuts enregistrés</option>
                          <option value="CONFIRMED">Confirmée (inclut terminées)</option>
                          <option value="CANCELLED">Annulée</option>
                          <option value="REVOKED">Révoquée</option>
                        </select>
                        <p className="field-hint">
                          Les réservations terminées peuvent rester enregistrées comme confirmées ;
                          utilise « Statut » ci-dessus pour filtrer selon l&apos;état affiché.
                        </p>
                      </div>
                    </div>

                    <fieldset className="period-fieldset">
                      <legend className="period-legend">Période</legend>
                      <div className="period-grid">
                        <div className="field">
                          <label htmlFor={resFromDateId} className="field-label">
                            Date de début
                          </label>
                          <input
                            id={resFromDateId}
                            type="date"
                            className="input"
                            value={resFilters.fromDate}
                            aria-invalid={Boolean(resFilterErrors.from || resFilterErrors.range)}
                            onChange={(event) =>
                              setResFilters((prev) => ({ ...prev, fromDate: event.target.value }))
                            }
                          />
                        </div>

                        <div className="field">
                          <label htmlFor={resFromTimeId} className="field-label">
                            Heure de début
                          </label>
                          <input
                            id={resFromTimeId}
                            type="time"
                            className="input"
                            value={resFilters.fromTime}
                            onChange={(event) =>
                              setResFilters((prev) => ({ ...prev, fromTime: event.target.value }))
                            }
                          />
                        </div>

                        <div className="field">
                          <label htmlFor={resToDateId} className="field-label">
                            Date de fin
                          </label>
                          <input
                            id={resToDateId}
                            type="date"
                            className="input"
                            value={resFilters.toDate}
                            aria-invalid={Boolean(resFilterErrors.to || resFilterErrors.range)}
                            onChange={(event) =>
                              setResFilters((prev) => ({ ...prev, toDate: event.target.value }))
                            }
                          />
                        </div>

                        <div className="field">
                          <label htmlFor={resToTimeId} className="field-label">
                            Heure de fin
                          </label>
                          <input
                            id={resToTimeId}
                            type="time"
                            className="input"
                            value={resFilters.toTime}
                            onChange={(event) =>
                              setResFilters((prev) => ({ ...prev, toTime: event.target.value }))
                            }
                          />
                        </div>

                        <div className="field">
                          <label htmlFor={resTzId} className="field-label">
                            Fuseau horaire
                          </label>
                          <select
                            id={resTzId}
                            className="select"
                            value={resFilters.timezoneOffset}
                            onChange={(event) =>
                              setResFilters((prev) => ({
                                ...prev,
                                timezoneOffset: event.target.value,
                              }))
                            }
                          >
                            {EXPLICIT_TIMEZONE_OPTIONS.map((opt) => (
                              <option key={opt.value} value={opt.value}>
                                {opt.label}
                              </option>
                            ))}
                          </select>
                        </div>
                      </div>
                      <p className="field-hint">
                        La recherche inclut les réservations qui chevauchent la période choisie et
                        exclut la borne de fin.
                      </p>
                    </fieldset>
                  </div>
                ) : null}
              </div>
            ) : null}

            {!showResFilters && (appliedResFilterPills.length > 0 || hasUnappliedResChanges) ? (
              <div
                className="collapsed-filters-summary"
                data-testid="admin-res-collapsed-summary"
              >
                {appliedResFilterPills.length > 0 ? (
                  <>
                    <span className="collapsed-filters-label">Filtres appliqués :</span>
                    {appliedResFilterPills.map((label) => (
                      <span key={`applied-res-${label}`} className="filter-summary-pill">
                        {label}
                      </span>
                    ))}
                  </>
                ) : null}
                {hasUnappliedResChanges ? (
                  <>
                    <span className="collapsed-filters-label">
                      {appliedResFilterPills.length === 0
                        ? "Aucun filtre appliqué · Critères saisis non appliqués :"
                        : "Critères saisis non appliqués :"}
                    </span>
                    {draftResFilterPills.map((label) => (
                      <span key={`draft-res-${label}`} className="filter-summary-pill-draft">
                        {label}
                      </span>
                    ))}
                  </>
                ) : null}
              </div>
            ) : null}

            {hasAdminReservationFilterErrors(resFilterErrors) ? (
              <div style={{ padding: showResFilters ? "0 20px 14px" : "10px 16px 4px" }}>
                <div className="alert alert-error" role="alert" data-testid="admin-res-filter-error">
                  <AlertCircle size={17} aria-hidden="true" style={{ flexShrink: 0, marginTop: 1 }} />
                  <span>
                    {resFilterErrors.range ??
                      resFilterErrors.from ??
                      resFilterErrors.to ??
                      resFilterErrors.roomId ??
                      resFilterErrors.userId}
                  </span>
                </div>
              </div>
            ) : null}

            <div className="table-footer" style={{ borderTop: showResFilters ? "1px solid var(--sc-border)" : "none", borderBottom: "1px solid var(--sc-border)" }}>
              <span role="status" aria-live="polite" data-testid="admin-reservations-count">
                {reservationsLoading
                  ? "Chargement des réservations…"
                  : `${reservations.length} réservation${reservations.length > 1 ? "s" : ""} affichée${
                      reservations.length > 1 ? "s" : ""
                    }`}
              </span>
              <div style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
                {showResFilters ? (
                  <button
                    type="submit"
                    className="btn btn-primary btn-sm"
                    disabled={reservationsLoading}
                    data-testid="admin-res-filter-submit"
                  >
                    <Search size={14} aria-hidden="true" />
                    <span>Filtrer</span>
                  </button>
                ) : null}
                {hasResFiltersActive ? (
                  <button
                    type="button"
                    className="btn btn-ghost btn-sm"
                    onClick={handleResetResFilters}
                  >
                    <RotateCcw size={14} aria-hidden="true" />
                    <span>Réinitialiser</span>
                  </button>
                ) : null}
                {!isMobileViewport ? (
                  <button
                    type="button"
                    className="btn btn-secondary btn-sm"
                    disabled={reservationsLoading}
                    onClick={() => void loadReservations(appliedResFilters)}
                    data-testid="admin-refresh-reservations-btn"
                  >
                    <RefreshCw size={14} aria-hidden="true" />
                    <span>Actualiser</span>
                  </button>
                ) : null}
              </div>
            </div>
          </form>

          {reservationsError ? (
            <ErrorState
              title="Impossible de charger les réservations"
              description={reservationsError}
              onRetry={() => void loadReservations(resFilters)}
            />
          ) : reservationsLoading && !reservationsLoaded ? (
            <div className="card-pad" role="status" aria-busy="true">
              <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
                <div className="skeleton-line" style={{ width: "45%" }} />
                <div className="skeleton-line" style={{ width: "100%", height: 40 }} />
                <div className="skeleton-line" style={{ width: "100%", height: 40 }} />
              </div>
            </div>
          ) : reservations.length === 0 ? (
            <EmptyState
              title="Aucune réservation trouvée"
              description={
                hasResFiltersActive
                  ? "Aucune réservation ne correspond aux filtres sélectionnés."
                  : "Aucune réservation n'est encore enregistrée sur le campus."
              }
              actionLabel={hasResFiltersActive ? "Réinitialiser les filtres" : undefined}
              onAction={hasResFiltersActive ? handleResetResFilters : undefined}
            />
          ) : (
            <>
              <div className="data-table-wrap">
                <table className="data-table">
                  <thead>
                    <tr>
                      <th scope="col">Titulaire</th>
                      <th scope="col">Salle</th>
                      <th scope="col">Début</th>
                      <th scope="col">Fin (168 h)</th>
                      <th scope="col">Statut</th>
                      <th scope="col">Action</th>
                    </tr>
                  </thead>
                  <tbody>
                    {reservations.map((reservation) => {
                      const resolvedEnd = resolveReservationEndAt(
                        reservation.startAt,
                        reservation.endAt
                      );
                      const effectiveStatus = resolveEffectiveDisplayStatus(reservation, now);
                      const revocable =
                        currentUser !== null &&
                        effectiveStatus === "CONFIRMED" &&
                        canRevokeReservation(reservation, currentUser.role, now);

                      return (
                        <tr key={reservation.id} data-testid={`admin-res-row-${reservation.id}`}>
                          <td>
                            <p className="cell-primary">{reservation.userFullName}</p>
                            <p className="cell-secondary">{reservation.userEmail}</p>
                          </td>
                          <td>
                            <p className="cell-primary">{reservation.roomCode}</p>
                            <p className="cell-secondary">
                              {reservation.roomName} · {reservation.roomBuilding}
                            </p>
                          </td>
                          <td className="cell-nowrap">
                            <p className="cell-primary">{formatShortDate(reservation.startAt)}</p>
                            <p className="cell-secondary">
                              <span className="time-nowrap">{formatTime(reservation.startAt)}</span>
                            </p>
                          </td>
                          <td className="cell-nowrap">
                            <p className="cell-primary">{formatShortDate(resolvedEnd)}</p>
                            <p className="cell-secondary">
                              <span className="time-nowrap">{formatTime(resolvedEnd)}</span>
                            </p>
                          </td>
                          <td>
                            <ReservationStatusBadge status={effectiveStatus} />
                            {effectiveStatus === "REVOKED" && reservation.revocationReason ? (
                              <p
                                className="cell-secondary"
                                style={{ color: "var(--sc-danger-fg)", marginTop: 4 }}
                              >
                                Motif : {reservation.revocationReason}
                              </p>
                            ) : null}
                          </td>
                          <td>
                            {revocable ? (
                              <button
                                type="button"
                                className="btn btn-danger-outline btn-sm"
                                onClick={() => {
                                  setRevokeTarget(reservation);
                                  setRevokeReason("");
                                  setRevokeReasonError(null);
                                  setRevokeServerError(null);
                                }}
                              >
                                <Ban size={14} aria-hidden="true" />
                                <span>Révoquer</span>
                              </button>
                            ) : (
                              <span
                                style={{ color: "var(--sc-text-secondary)" }}
                                aria-label="Aucune action disponible"
                              >
                                —
                              </span>
                            )}
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>

              <div className="mobile-cards-list">
                {reservations.map((reservation) => {
                  const resolvedEnd = resolveReservationEndAt(
                    reservation.startAt,
                    reservation.endAt
                  );
                  const effectiveStatus = resolveEffectiveDisplayStatus(reservation, now);
                  const revocable =
                    currentUser !== null &&
                    effectiveStatus === "CONFIRMED" &&
                    canRevokeReservation(reservation, currentUser.role, now);

                  return (
                    <article
                      key={reservation.id}
                      className="mobile-record-card"
                      data-testid={`admin-res-card-${reservation.id}`}
                    >
                      <div className="mobile-record-head">
                        <div style={{ minWidth: 0 }}>
                          <p className="cell-primary">{reservation.userFullName}</p>
                          <p className="cell-secondary">{reservation.userEmail}</p>
                        </div>
                        <ReservationStatusBadge status={effectiveStatus} />
                      </div>
                      <div>
                        <p className="timeline-label">Salle</p>
                        <p className="cell-primary">
                          {reservation.roomCode} · {reservation.roomName}
                        </p>
                        <p className="cell-secondary">Bâtiment {reservation.roomBuilding}</p>
                      </div>
                      <div className="mobile-record-meta">
                        <div>
                          <p className="timeline-label">Début</p>
                          <p className="cell-primary">{formatShortDate(reservation.startAt)}</p>
                          <p className="cell-secondary">
                            <span className="time-nowrap">{formatTime(reservation.startAt)}</span>
                          </p>
                        </div>
                        <div>
                          <p className="timeline-label">Fin (168 h)</p>
                          <p className="cell-primary">{formatShortDate(resolvedEnd)}</p>
                          <p className="cell-secondary">
                            <span className="time-nowrap">{formatTime(resolvedEnd)}</span>
                          </p>
                        </div>
                      </div>
                      {effectiveStatus === "REVOKED" && reservation.revocationReason ? (
                        <p className="cell-secondary" style={{ color: "var(--sc-danger-fg)" }}>
                          Motif : {reservation.revocationReason}
                        </p>
                      ) : null}
                      {revocable ? (
                        <div className="mobile-record-actions">
                          <button
                            type="button"
                            className="btn btn-danger-outline btn-sm"
                            onClick={() => {
                              setRevokeTarget(reservation);
                              setRevokeReason("");
                              setRevokeReasonError(null);
                              setRevokeServerError(null);
                            }}
                          >
                            <Ban size={14} aria-hidden="true" />
                            <span>Révoquer</span>
                          </button>
                        </div>
                      ) : null}
                    </article>
                  );
                })}
              </div>
            </>
          )}
        </section>
      ) : null}

      {/* ==================== ONGLET 3 : ÉQUIPEMENTS ==================== */}
      {activeTab === "equipments" ? (
        <section
          id="panel-admin-equipments"
          role="tabpanel"
          aria-labelledby="tab-admin-equipments"
          className="card"
        >
          <div className="toolbar">
            <div className="toolbar-search">
              <label htmlFor={eqSearchId} className="sr-only">
                Rechercher un équipement
              </label>
              <div className="input-wrap">
                <span className="input-icon" aria-hidden="true">
                  <Search size={16} />
                </span>
                <input
                  id={eqSearchId}
                  type="search"
                  className="input has-left-icon"
                  placeholder="Rechercher un équipement…"
                  value={equipmentSearch}
                  onChange={(event) => setEquipmentSearch(event.target.value)}
                />
              </div>
            </div>

            <div className="toolbar-filters">
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                disabled={equipmentsLoading}
                onClick={() => void loadEquipments()}
                data-testid="admin-refresh-equipments-btn"
              >
                <RefreshCw size={14} aria-hidden="true" />
                <span>Actualiser</span>
              </button>
              <button
                type="button"
                className="btn btn-primary btn-sm"
                onClick={openCreateEquipmentModal}
                data-testid="admin-add-equipment-btn"
              >
                <Plus size={14} aria-hidden="true" />
                <span>Ajouter un équipement</span>
              </button>
            </div>
          </div>

          {equipmentsError ? (
            <ErrorState
              title="Impossible de charger les équipements"
              description={equipmentsError}
              onRetry={() => void loadEquipments()}
            />
          ) : equipmentsLoading && !equipmentsLoaded ? (
            <div className="card-pad" role="status" aria-busy="true">
              <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
                <div className="skeleton-line" style={{ width: "45%" }} />
                <div className="skeleton-line" style={{ width: "100%", height: 36 }} />
              </div>
            </div>
          ) : filteredEquipments.length === 0 ? (
            <EmptyState
              title="Aucun équipement trouvé"
              description={
                equipmentSearch.trim()
                  ? "Aucun équipement ne correspond à ta recherche."
                  : "Aucun équipement n'est encore référencé."
              }
              actionLabel={
                equipmentSearch.trim() ? "Effacer la recherche" : "Ajouter un équipement"
              }
              onAction={
                equipmentSearch.trim()
                  ? () => setEquipmentSearch("")
                  : openCreateEquipmentModal
              }
            />
          ) : (
            <>
              <div className="data-table-wrap">
                <table className="data-table">
                  <thead>
                    <tr>
                      <th scope="col">Nom de l&apos;équipement</th>
                      <th scope="col">Actions</th>
                    </tr>
                  </thead>
                  <tbody>
                    {filteredEquipments.map((eq) => (
                      <tr key={eq.id} data-testid={`admin-eq-row-${eq.id}`}>
                        <td>
                          <p className="cell-primary">{eq.name}</p>
                        </td>
                        <td>
                          <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
                            <button
                              type="button"
                              className="btn btn-secondary btn-sm"
                              onClick={() => openRenameEquipmentModal(eq)}
                            >
                              <Pencil size={14} aria-hidden="true" />
                              <span>Renommer</span>
                            </button>
                            <button
                              type="button"
                              className="btn btn-danger-outline btn-sm"
                              onClick={() => {
                                setEqDeleteTarget(eq);
                                setEqDeleteError(null);
                              }}
                            >
                              <Trash2 size={14} aria-hidden="true" />
                              <span>Supprimer</span>
                            </button>
                          </div>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>

              <div className="mobile-cards-list">
                {filteredEquipments.map((eq) => (
                  <article
                    key={eq.id}
                    className="mobile-record-card"
                    data-testid={`admin-eq-card-${eq.id}`}
                  >
                    <p className="cell-primary">{eq.name}</p>
                    <div className="mobile-record-actions">
                      <button
                        type="button"
                        className="btn btn-secondary btn-sm"
                        onClick={() => openRenameEquipmentModal(eq)}
                      >
                        <Pencil size={14} aria-hidden="true" />
                        <span>Renommer</span>
                      </button>
                      <button
                        type="button"
                        className="btn btn-danger-outline btn-sm"
                        onClick={() => {
                          setEqDeleteTarget(eq);
                          setEqDeleteError(null);
                        }}
                      >
                        <Trash2 size={14} aria-hidden="true" />
                        <span>Supprimer</span>
                      </button>
                    </div>
                  </article>
                ))}
              </div>

              <div className="table-footer">
                <span data-testid="admin-equipments-count">
                  {filteredEquipments.length} équipement
                  {filteredEquipments.length > 1 ? "s" : ""} affiché
                  {filteredEquipments.length > 1 ? "s" : ""}
                </span>
                <span>Synchronisé avec le catalogue et les fiches salles</span>
              </div>
            </>
          )}
        </section>
      ) : null}

      {/* ==================== ONGLET 4 : UTILISATEURS ==================== */}
      {activeTab === "users" ? (
        <section
          id="panel-admin-users"
          role="tabpanel"
          aria-labelledby="tab-admin-users"
          className="card"
        >
          <div className="mobile-filter-bar">
            <button
              type="button"
              className="btn btn-secondary btn-sm"
              aria-expanded={showUserFilters}
              aria-controls="admin-users-filters-panel"
              data-testid="admin-users-filters-toggle"
              onClick={() => setMobileUserFiltersOpen((prev) => !prev)}
            >
              <SlidersHorizontal size={14} aria-hidden="true" />
              <span>
                {activeUserFilterCount > 0
                  ? `Filtres (${activeUserFilterCount} actif${activeUserFilterCount > 1 ? "s" : ""})`
                  : "Filtres"}
              </span>
              {showUserFilters ? (
                <ChevronUp size={14} aria-hidden="true" />
              ) : (
                <ChevronDown size={14} aria-hidden="true" />
              )}
            </button>
            {isMobileViewport ? (
              <button
                type="button"
                className="btn btn-primary btn-sm"
                onClick={openCreateUserModal}
                data-testid="admin-add-user-btn"
              >
                <Plus size={14} aria-hidden="true" />
                <span>Ajouter un utilisateur</span>
              </button>
            ) : null}
          </div>

          {showUserFilters ? (
            <div
              id="admin-users-filters-panel"
              className="filter-grid"
              style={{ gridTemplateColumns: "repeat(auto-fit, minmax(190px, 1fr))" }}
            >
              <div className="field">
                <label htmlFor={userSearchId} className="field-label">
                  Rechercher un compte
                </label>
                <div className="input-wrap">
                  <span className="input-icon" aria-hidden="true">
                    <Search size={16} />
                  </span>
                  <input
                    id={userSearchId}
                    type="search"
                    className="input has-left-icon"
                    placeholder="Nom, e-mail ou rôle…"
                    value={userFilters.search}
                    onChange={(event) =>
                      setUserFilters((prev) => ({ ...prev, search: event.target.value }))
                    }
                  />
                </div>
              </div>

              <div className="field">
                <label htmlFor={userRoleFilterId} className="field-label">
                  Rôle
                </label>
                <select
                  id={userRoleFilterId}
                  className="select"
                  value={userFilters.role}
                  onChange={(event) =>
                    setUserFilters((prev) => ({
                      ...prev,
                      role: event.target.value as "" | Role,
                    }))
                  }
                >
                  <option value="">Tous les rôles</option>
                  {ROLE_OPTIONS.map((role) => (
                    <option key={role} value={role}>
                      {getRoleLabel(role)}
                    </option>
                  ))}
                </select>
              </div>

              <div className="field">
                <label htmlFor={userActiveFilterId} className="field-label">
                  État du compte
                </label>
                <select
                  id={userActiveFilterId}
                  className="select"
                  value={userFilters.active}
                  onChange={(event) =>
                    setUserFilters((prev) => ({
                      ...prev,
                      active: event.target.value as AdminUserSearchFilters["active"],
                    }))
                  }
                >
                  <option value="ALL">Tous les comptes</option>
                  <option value="ACTIVE">Actifs uniquement</option>
                  <option value="INACTIVE">Désactivés uniquement</option>
                </select>
              </div>
            </div>
          ) : null}

          <div
            className="table-footer"
            style={{
              borderTop: showUserFilters ? "1px solid var(--sc-border)" : "none",
              borderBottom: "1px solid var(--sc-border)",
            }}
          >
            <span role="status" aria-live="polite" data-testid="admin-users-count">
              {usersLoading
                ? "Chargement des utilisateurs…"
                : `${filteredUsers.length} utilisateur${filteredUsers.length > 1 ? "s" : ""} affiché${
                    filteredUsers.length > 1 ? "s" : ""
                  }`}
            </span>
            <div style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
              {hasUserFiltersActive ? (
                <button
                  type="button"
                  className="btn btn-ghost btn-sm"
                  onClick={() => setUserFilters(EMPTY_ADMIN_USER_FILTERS)}
                >
                  <RotateCcw size={14} aria-hidden="true" />
                  <span>Réinitialiser</span>
                </button>
              ) : null}
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                disabled={usersLoading}
                onClick={() => void loadUsers()}
                data-testid="admin-refresh-users-btn"
              >
                <RefreshCw size={14} aria-hidden="true" />
                <span>Actualiser</span>
              </button>
              {!isMobileViewport ? (
                <button
                  type="button"
                  className="btn btn-primary btn-sm"
                  onClick={openCreateUserModal}
                  data-testid="admin-add-user-btn"
                >
                  <Plus size={14} aria-hidden="true" />
                  <span>Ajouter un utilisateur</span>
                </button>
              ) : null}
            </div>
          </div>

          {usersError ? (
            <ErrorState
              title="Impossible de charger les utilisateurs"
              description={usersError}
              onRetry={() => void loadUsers()}
            />
          ) : usersLoading && !usersLoaded ? (
            <div className="card-pad" role="status" aria-busy="true">
              <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
                <div className="skeleton-line" style={{ width: "45%" }} />
                <div className="skeleton-line" style={{ width: "100%", height: 40 }} />
                <div className="skeleton-line" style={{ width: "100%", height: 40 }} />
              </div>
            </div>
          ) : filteredUsers.length === 0 ? (
            <EmptyState
              title="Aucun utilisateur trouvé"
              description={
                hasUserFiltersActive
                  ? "Aucun compte ne correspond aux filtres en cours."
                  : "Aucun utilisateur n'est encore enregistré."
              }
              actionLabel={hasUserFiltersActive ? "Réinitialiser les filtres" : "Ajouter un utilisateur"}
              onAction={
                hasUserFiltersActive
                  ? () => setUserFilters(EMPTY_ADMIN_USER_FILTERS)
                  : openCreateUserModal
              }
            />
          ) : (
            <>
              <div className="data-table-wrap">
                <table className="data-table admin-users-table">
                  <thead>
                    <tr>
                      <th scope="col">Utilisateur</th>
                      <th scope="col">Rôle</th>
                      <th scope="col">Statut</th>
                      <th scope="col">Créé le</th>
                      <th scope="col">Actions</th>
                    </tr>
                  </thead>
                  <tbody>
                    {filteredUsers.map((user) => {
                      const isSelf = user.id === currentUser?.id;
                      return (
                        <tr key={user.id} data-testid={`admin-user-row-${user.email}`}>
                          <td>
                            <p className="cell-primary">
                              {user.fullName}
                              {isSelf ? " (toi)" : ""}
                            </p>
                            <p className="cell-secondary">{user.email}</p>
                          </td>
                          <td>
                            <span className="chip">{getRoleLabel(user.role)}</span>
                          </td>
                          <td>
                            <UserActiveBadge active={user.active} />
                          </td>
                          <td className="cell-nowrap">
                            <p className="cell-primary">{formatShortDate(user.createdAt)}</p>
                            <p className="cell-secondary">
                              <span className="time-nowrap">{formatTime(user.createdAt)}</span>
                            </p>
                          </td>
                          <td>
                            <div style={{ display: "flex", alignItems: "center", gap: 6, flexWrap: "wrap" }}>
                              <button
                                type="button"
                                className="btn btn-secondary btn-sm"
                                onClick={() => openEditUserModal(user)}
                              >
                                <Pencil size={14} aria-hidden="true" />
                                <span>Modifier</span>
                              </button>
                              <button
                                type="button"
                                className="btn btn-danger-outline btn-sm"
                                disabled={isSelf}
                                title={
                                  isSelf
                                    ? "Tu ne peux pas supprimer ton propre compte administrateur."
                                    : `Supprimer le compte de ${user.fullName}`
                                }
                                onClick={() => {
                                  setUserDeleteTarget(user);
                                  setUserDeleteError(null);
                                }}
                              >
                                <Trash2 size={14} aria-hidden="true" />
                                <span>Supprimer</span>
                              </button>
                            </div>
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>

              <div className="mobile-cards-list">
                {filteredUsers.map((user) => {
                  const isSelf = user.id === currentUser?.id;
                  return (
                    <article
                      key={user.id}
                      className="mobile-record-card"
                      data-testid={`admin-user-card-${user.email}`}
                    >
                      <div className="mobile-record-head">
                        <div style={{ minWidth: 0 }}>
                          <p className="cell-primary">
                            {user.fullName}
                            {isSelf ? " (toi)" : ""}
                          </p>
                          <p className="cell-secondary">{user.email}</p>
                        </div>
                        <UserActiveBadge active={user.active} />
                      </div>
                      <div className="chips-list">
                        <span className="chip">{getRoleLabel(user.role)}</span>
                        <span className="cell-secondary">
                          Créé le {formatShortDate(user.createdAt)} à{" "}
                          <span className="time-nowrap">{formatTime(user.createdAt)}</span>
                        </span>
                      </div>
                      <div className="mobile-record-actions">
                        <button
                          type="button"
                          className="btn btn-secondary btn-sm"
                          onClick={() => openEditUserModal(user)}
                        >
                          <Pencil size={14} aria-hidden="true" />
                          <span>Modifier</span>
                        </button>
                        <button
                          type="button"
                          className="btn btn-danger-outline btn-sm"
                          disabled={isSelf}
                          title={
                            isSelf
                              ? "Tu ne peux pas supprimer ton propre compte administrateur."
                              : `Supprimer le compte de ${user.fullName}`
                          }
                          onClick={() => {
                            setUserDeleteTarget(user);
                            setUserDeleteError(null);
                          }}
                        >
                          <Trash2 size={14} aria-hidden="true" />
                          <span>Supprimer</span>
                        </button>
                      </div>
                    </article>
                  );
                })}
              </div>
            </>
          )}
        </section>
      ) : null}

      {/* ==================== MODALE CRÉATION / ÉDITION SALLE ==================== */}
      <ModalDialog
        open={roomModalMode !== null}
        title={
          roomModalMode === "create"
            ? "Ajouter une salle"
            : editRoomTarget
              ? `Modifier la salle ${editRoomTarget.code}`
              : "Modifier la salle"
        }
        description={
          roomModalMode === "create"
            ? "Renseigne les caractéristiques de la salle et ses équipements associés."
            : "Seuls les champs modifiés seront enregistrés."
        }
        closeDisabled={roomSaving}
        onClose={() => {
          if (!roomSaving) {
            setRoomModalMode(null);
          }
        }}
      >
        <form
          onSubmit={(event) => void handleSubmitRoomModal(event)}
          style={{ display: "flex", flexDirection: "column", gap: 14 }}
          noValidate
        >
          {roomFormServerError ? (
            <div className="alert alert-error" role="alert" data-testid="admin-room-modal-error">
              <AlertCircle size={17} aria-hidden="true" style={{ flexShrink: 0, marginTop: 1 }} />
              <span>{roomFormServerError}</span>
            </div>
          ) : null}

          <div className="dashboard-grid-2">
            <div className="field">
              <label htmlFor={formCodeId} className="field-label">
                Code salle
              </label>
              <input
                id={formCodeId}
                type="text"
                maxLength={MAX_ROOM_CODE_LENGTH}
                className="input"
                placeholder="Ex. SCI-401"
                value={roomForm.code}
                aria-invalid={Boolean(roomFormErrors.code)}
                onChange={(event) =>
                  setRoomForm((prev) => ({ ...prev, code: event.target.value }))
                }
              />
              {roomFormErrors.code ? (
                <p className="field-error" role="alert">
                  {roomFormErrors.code}
                </p>
              ) : null}
            </div>

            <div className="field">
              <label htmlFor={formCapacityId} className="field-label">
                Capacité
              </label>
              <input
                id={formCapacityId}
                type="number"
                min={1}
                step={1}
                className="input"
                placeholder="Ex. 30"
                value={roomForm.capacity}
                aria-invalid={Boolean(roomFormErrors.capacity)}
                onChange={(event) =>
                  setRoomForm((prev) => ({ ...prev, capacity: event.target.value }))
                }
              />
              {roomFormErrors.capacity ? (
                <p className="field-error" role="alert">
                  {roomFormErrors.capacity}
                </p>
              ) : null}
            </div>
          </div>

          <div className="field">
            <label htmlFor={formNameId} className="field-label">
              Nom de la salle
            </label>
            <input
              id={formNameId}
              type="text"
              maxLength={MAX_ROOM_NAME_LENGTH}
              className="input"
              placeholder="Ex. Salle Marie Curie"
              value={roomForm.name}
              aria-invalid={Boolean(roomFormErrors.name)}
              onChange={(event) =>
                setRoomForm((prev) => ({ ...prev, name: event.target.value }))
              }
            />
            {roomFormErrors.name ? (
              <p className="field-error" role="alert">
                {roomFormErrors.name}
              </p>
            ) : null}
          </div>

          <div className="field">
            <label htmlFor={formBuildingId} className="field-label">
              Bâtiment
            </label>
            <input
              id={formBuildingId}
              type="text"
              maxLength={MAX_ROOM_BUILDING_LENGTH}
              className="input"
              placeholder="Ex. Sciences"
              value={roomForm.building}
              aria-invalid={Boolean(roomFormErrors.building)}
              onChange={(event) =>
                setRoomForm((prev) => ({ ...prev, building: event.target.value }))
              }
            />
            {roomFormErrors.building ? (
              <p className="field-error" role="alert">
                {roomFormErrors.building}
              </p>
            ) : null}
          </div>

          <label htmlFor={formActiveId} className="checkbox-item">
            <input
              id={formActiveId}
              type="checkbox"
              checked={roomForm.active}
              onChange={(event) =>
                setRoomForm((prev) => ({ ...prev, active: event.target.checked }))
              }
            />
            <span>Salle active (visible et réservable dans le catalogue public)</span>
          </label>

          <div className="field">
            <span className="field-label">Équipements associés</span>
            {sortedEquipments.length > 0 ? (
              <div className="checkbox-grid">
                {sortedEquipments.map((eq) => (
                  <label key={eq.id} className="checkbox-item">
                    <input
                      type="checkbox"
                      checked={roomForm.equipmentIds.includes(eq.id)}
                      onChange={() => toggleFormEquipment(eq.id)}
                    />
                    <span>{eq.name}</span>
                  </label>
                ))}
              </div>
            ) : (
              <p className="cell-secondary">Aucun équipement disponible.</p>
            )}
          </div>

          <div className="modal-actions">
            <button
              type="button"
              className="btn btn-secondary"
              disabled={roomSaving}
              onClick={() => setRoomModalMode(null)}
            >
              Annuler
            </button>
            <button
              type="submit"
              className="btn btn-primary"
              disabled={roomSaving}
              aria-busy={roomSaving}
              data-testid="admin-room-modal-submit"
            >
              {roomSaving
                ? "Enregistrement…"
                : roomModalMode === "create"
                  ? "Créer la salle"
                  : "Enregistrer les modifications"}
            </button>
          </div>
        </form>
      </ModalDialog>

      {/* ==================== MODALE DÉSACTIVATION / RÉACTIVATION SALLE ==================== */}
      <ModalDialog
        open={toggleRoomTarget !== null}
        title={
          toggleRoomTarget?.active ? "Confirmer la désactivation" : "Confirmer la réactivation"
        }
        description={
          toggleRoomTarget?.active
            ? "La salle sera masquée du catalogue public et n'acceptera plus de nouvelle réservation. Les réservations déjà confirmées sont conservées."
            : "La salle réapparaîtra immédiatement dans le catalogue public et pourra être réservée."
        }
        closeDisabled={toggleRoomSubmitting}
        onClose={() => {
          if (!toggleRoomSubmitting) {
            setToggleRoomTarget(null);
          }
        }}
      >
        {toggleRoomTarget ? (
          <>
            <div className="modal-summary-box">
              <div className="modal-summary-row">
                <span className="cell-secondary">Salle</span>
                <strong>
                  {toggleRoomTarget.code} · {toggleRoomTarget.name}
                </strong>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">Bâtiment</span>
                <span>Bâtiment {toggleRoomTarget.building}</span>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">État actuel</span>
                <RoomActiveBadge active={toggleRoomTarget.active} />
              </div>
            </div>

            <div className="modal-actions">
              <button
                type="button"
                className="btn btn-secondary"
                disabled={toggleRoomSubmitting}
                onClick={() => setToggleRoomTarget(null)}
              >
                Annuler
              </button>
              <button
                type="button"
                className={`btn ${toggleRoomTarget.active ? "btn-danger-solid" : "btn-primary"}`}
                disabled={toggleRoomSubmitting}
                aria-busy={toggleRoomSubmitting}
                onClick={() => void handleConfirmToggleRoom()}
                data-testid="admin-confirm-toggle-room-btn"
              >
                {toggleRoomSubmitting
                  ? "Mise à jour…"
                  : toggleRoomTarget.active
                    ? "Confirmer la désactivation"
                    : "Confirmer la réactivation"}
              </button>
            </div>
          </>
        ) : null}
      </ModalDialog>

      {/* ==================== MODALE SUPPRESSION SALLE ==================== */}
      <ModalDialog
        open={deleteRoomTarget !== null}
        title="Confirmer la suppression"
        description="La suppression est définitive. Elle est refusée par le serveur si cette salle est encore référencée par une réservation."
        onClose={() => {
          if (!deleteRoomSubmitting) {
            setDeleteRoomTarget(null);
          }
        }}
      >
        {deleteRoomTarget ? (
          <>
            {deleteRoomError ? (
              <div className="alert alert-error" role="alert" data-testid="admin-delete-room-error">
                <AlertCircle size={17} aria-hidden="true" style={{ flexShrink: 0, marginTop: 1 }} />
                <span>{deleteRoomError}</span>
              </div>
            ) : null}

            <div className="modal-summary-box">
              <div className="modal-summary-row">
                <span className="cell-secondary">Salle</span>
                <strong>
                  {deleteRoomTarget.code} · {deleteRoomTarget.name}
                </strong>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">Bâtiment</span>
                <span>Bâtiment {deleteRoomTarget.building}</span>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">État actuel</span>
                <RoomActiveBadge active={deleteRoomTarget.active} />
              </div>
            </div>

            <div className="modal-actions">
              <button
                type="button"
                className="btn btn-secondary"
                disabled={deleteRoomSubmitting}
                onClick={() => setDeleteRoomTarget(null)}
              >
                Annuler
              </button>
              <button
                type="button"
                className="btn btn-danger-solid"
                disabled={deleteRoomSubmitting}
                aria-busy={deleteRoomSubmitting}
                onClick={() => void handleConfirmDeleteRoom()}
                data-testid="admin-confirm-delete-room-btn"
              >
                {deleteRoomSubmitting ? "Suppression…" : "Confirmer la suppression"}
              </button>
            </div>
          </>
        ) : null}
      </ModalDialog>

      {/* ==================== MODALE RÉVOCATION RÉSERVATION ==================== */}
      <ModalDialog
        open={revokeTarget !== null}
        title="Confirmer la révocation"
        description="Cette action révoque immédiatement la réservation et libère le créneau. L'historique reste conservé."
        closeDisabled={revoking}
        onClose={() => {
          if (!revoking) {
            setRevokeTarget(null);
          }
        }}
      >
        {revokeTarget ? (
          <>
            {revokeServerError ? (
              <div className="alert alert-error" role="alert" data-testid="admin-revoke-modal-error">
                <AlertCircle size={17} aria-hidden="true" style={{ flexShrink: 0, marginTop: 1 }} />
                <span>{revokeServerError}</span>
              </div>
            ) : null}

            <div className="modal-summary-box">
              <div className="modal-summary-row">
                <span className="cell-secondary">Titulaire</span>
                <strong>{revokeTarget.userFullName}</strong>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">E-mail</span>
                <span>{revokeTarget.userEmail}</span>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">Salle</span>
                <strong>
                  {revokeTarget.roomCode} · {revokeTarget.roomName}
                </strong>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">Début</span>
                <strong>{formatDateTime(revokeTarget.startAt)}</strong>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">Fin (+168 h)</span>
                <strong>
                  {formatDateTime(
                    resolveReservationEndAt(revokeTarget.startAt, revokeTarget.endAt)
                  )}
                </strong>
              </div>
            </div>

            <div className="field">
              <label htmlFor={revokeReasonId} className="field-label">
                Motif de révocation (facultatif)
              </label>
              <textarea
                id={revokeReasonId}
                className="textarea"
                rows={3}
                maxLength={MAX_REVOKE_REASON_LENGTH}
                placeholder="Ex. Maintenance technique imprévue, réaffectation d'examen…"
                value={revokeReason}
                aria-invalid={Boolean(revokeReasonError)}
                onChange={(event) => {
                  setRevokeReason(event.target.value);
                  setRevokeReasonError(validateRevokeReason(event.target.value));
                }}
              />
              <div className="card-header-row">
                {revokeReasonError ? (
                  <p className="field-error" role="alert">
                    {revokeReasonError}
                  </p>
                ) : (
                  <span className="field-hint">Visible par le titulaire dans son historique.</span>
                )}
                <span className="field-hint">
                  {revokeReason.trim().length} / {MAX_REVOKE_REASON_LENGTH}
                </span>
              </div>
            </div>

            <div className="modal-actions">
              <button
                type="button"
                className="btn btn-secondary"
                disabled={revoking}
                onClick={() => setRevokeTarget(null)}
              >
                Annuler
              </button>
              <button
                type="button"
                className="btn btn-danger-solid"
                disabled={revoking || Boolean(revokeReasonError)}
                aria-busy={revoking}
                onClick={() => void handleConfirmRevoke()}
                data-testid="admin-confirm-revoke-btn"
              >
                {revoking ? "Révocation en cours…" : "Confirmer la révocation"}
              </button>
            </div>
          </>
        ) : null}
      </ModalDialog>

      {/* ==================== MODALE CRÉATION / RENOMMAGE ÉQUIPEMENT ==================== */}
      <ModalDialog
        open={eqModalMode !== null}
        title={
          eqModalMode === "create"
            ? "Ajouter un équipement"
            : eqEditTarget
              ? `Renommer « ${eqEditTarget.name} »`
              : "Renommer l'équipement"
        }
        closeDisabled={eqSaving}
        onClose={() => {
          if (!eqSaving) {
            setEqModalMode(null);
          }
        }}
      >
        <form
          onSubmit={(event) => void handleSubmitEquipmentModal(event)}
          style={{ display: "flex", flexDirection: "column", gap: 14 }}
          noValidate
        >
          {eqServerError ? (
            <div className="alert alert-error" role="alert" data-testid="admin-eq-modal-error">
              <AlertCircle size={17} aria-hidden="true" style={{ flexShrink: 0, marginTop: 1 }} />
              <span>{eqServerError}</span>
            </div>
          ) : null}

          <div className="field">
            <label htmlFor={eqNameInputId} className="field-label">
              Nom de l&apos;équipement
            </label>
            <input
              id={eqNameInputId}
              type="text"
              maxLength={MAX_EQUIPMENT_NAME_LENGTH}
              className="input"
              placeholder="Ex. Visioconférence 4K"
              value={eqNameInput}
              aria-invalid={Boolean(eqNameError)}
              onChange={(event) => {
                eqFormDirtyRef.current = true;
                setEqNameInput(event.target.value);
                setEqNameError(null);
              }}
            />
            {eqNameError ? (
              <p className="field-error" role="alert">
                {eqNameError}
              </p>
            ) : null}
          </div>

          <div className="modal-actions">
            <button
              type="button"
              className="btn btn-secondary"
              disabled={eqSaving}
              onClick={() => setEqModalMode(null)}
            >
              Annuler
            </button>
            <button
              type="submit"
              className="btn btn-primary"
              disabled={eqSaving}
              aria-busy={eqSaving}
              data-testid="admin-eq-modal-submit"
            >
              {eqSaving
                ? "Enregistrement…"
                : eqModalMode === "create"
                  ? "Créer l'équipement"
                  : "Enregistrer"}
            </button>
          </div>
        </form>
      </ModalDialog>

      {/* ==================== MODALE SUPPRESSION ÉQUIPEMENT ==================== */}
      <ModalDialog
        open={eqDeleteTarget !== null}
        title="Confirmer la suppression"
        description="La suppression est définitive. Elle est refusée par le serveur si cet équipement est encore associé à une salle."
        closeDisabled={eqDeleting}
        onClose={() => {
          if (!eqDeleting) {
            setEqDeleteTarget(null);
          }
        }}
      >
        {eqDeleteTarget ? (
          <>
            {eqDeleteError ? (
              <div className="alert alert-error" role="alert" data-testid="admin-eq-delete-error">
                <AlertCircle size={17} aria-hidden="true" style={{ flexShrink: 0, marginTop: 1 }} />
                <span>{eqDeleteError}</span>
              </div>
            ) : null}

            <div className="modal-summary-box">
              <div className="modal-summary-row">
                <span className="cell-secondary">Équipement</span>
                <strong>{eqDeleteTarget.name}</strong>
              </div>
            </div>

            <div className="modal-actions">
              <button
                type="button"
                className="btn btn-secondary"
                disabled={eqDeleting}
                onClick={() => setEqDeleteTarget(null)}
              >
                Annuler
              </button>
              <button
                type="button"
                className="btn btn-danger-solid"
                disabled={eqDeleting}
                aria-busy={eqDeleting}
                onClick={() => void handleConfirmDeleteEquipment()}
                data-testid="admin-confirm-delete-eq-btn"
              >
                {eqDeleting ? "Suppression…" : "Confirmer la suppression"}
              </button>
            </div>
          </>
        ) : null}
      </ModalDialog>

      {/* ==================== MODALE CRÉATION / ÉDITION UTILISATEUR ==================== */}
      <ModalDialog
        open={userModalMode !== null}
        title={
          userModalMode === "create"
            ? "Ajouter un utilisateur"
            : editUserTarget
              ? `Modifier le compte de ${editUserTarget.fullName}`
              : "Modifier l'utilisateur"
        }
        description={
          userModalMode === "create"
            ? "Crée un compte avec son adresse e-mail, son rôle et son mot de passe initial."
            : "Laisse le mot de passe vide pour le conserver. La modification du rôle, du mot de passe ou la désactivation révoque immédiatement les sessions actives du compte."
        }
        onClose={() => {
          if (!userSaving) {
            userDetailAbortRef.current?.abort();
            setUserModalMode(null);
          }
        }}
      >
        <form
          onSubmit={(event) => void handleSubmitUserModal(event)}
          style={{ display: "flex", flexDirection: "column", gap: 14 }}
          noValidate
        >
          {userFormServerError ? (
            <div className="alert alert-error" role="alert" data-testid="admin-user-modal-error">
              <AlertCircle size={17} aria-hidden="true" style={{ flexShrink: 0, marginTop: 1 }} />
              <span>{userFormServerError}</span>
            </div>
          ) : null}

          <div className="field">
            <label htmlFor={formUserFullNameId} className="field-label">
              Nom complet
            </label>
            <input
              id={formUserFullNameId}
              type="text"
              maxLength={MAX_USER_FULL_NAME_LENGTH}
              className="input"
              placeholder="Ex. Amina Benali"
              value={userForm.fullName}
              aria-invalid={Boolean(userFormErrors.fullName)}
              onChange={(event) => updateUserFormField("fullName", event.target.value)}
            />
            {userFormErrors.fullName ? (
              <p className="field-error" role="alert">
                {userFormErrors.fullName}
              </p>
            ) : null}
          </div>

          <div className="dashboard-grid-2">
            <div className="field">
              <label htmlFor={formUserEmailId} className="field-label">
                Adresse e-mail
              </label>
              <input
                id={formUserEmailId}
                type="email"
                maxLength={MAX_USER_EMAIL_LENGTH}
                className="input"
                placeholder="Ex. amina.benali@universite.ma"
                value={userForm.email}
                aria-invalid={Boolean(userFormErrors.email)}
                onChange={(event) => updateUserFormField("email", event.target.value)}
              />
              {userFormErrors.email ? (
                <p className="field-error" role="alert">
                  {userFormErrors.email}
                </p>
              ) : null}
            </div>

            <div className="field">
              <label htmlFor={formUserRoleId} className="field-label">
                Rôle
              </label>
              <select
                id={formUserRoleId}
                className="select"
                value={userForm.role}
                aria-invalid={Boolean(userFormErrors.role)}
                onChange={(event) =>
                  updateUserFormField("role", event.target.value as Role | "")
                }
              >
                <option value="">Sélectionner un rôle…</option>
                {ROLE_OPTIONS.map((role) => (
                  <option key={role} value={role}>
                    {getRoleLabel(role)}
                  </option>
                ))}
              </select>
              {userFormErrors.role ? (
                <p className="field-error" role="alert">
                  {userFormErrors.role}
                </p>
              ) : null}
            </div>
          </div>

          <div className="field">
            <label htmlFor={formUserPasswordId} className="field-label">
              {userModalMode === "create" ? "Mot de passe initial" : "Nouveau mot de passe (facultatif)"}
            </label>
            <input
              id={formUserPasswordId}
              type="password"
              autoComplete="new-password"
              className="input"
              placeholder={
                userModalMode === "create"
                  ? "Au moins 8 caractères"
                  : "Laisse vide pour ne pas le modifier"
              }
              value={userForm.password}
              aria-invalid={Boolean(userFormErrors.password)}
              onChange={(event) => updateUserFormField("password", event.target.value)}
            />
            {userFormErrors.password ? (
              <p className="field-error" role="alert">
                {userFormErrors.password}
              </p>
            ) : (
              <p className="field-hint">
                {MIN_USER_PASSWORD_LENGTH} caractères minimum, {MAX_USER_PASSWORD_BYTES} octets UTF-8
                maximum (limite BCrypt).
                {userModalMode === "edit" ? " Laisser vide conserve le mot de passe actuel." : ""}
              </p>
            )}
          </div>

          <label htmlFor={formUserActiveId} className="checkbox-item">
            <input
              id={formUserActiveId}
              type="checkbox"
              checked={
                userModalMode === "edit" && editUserTarget?.id === currentUser?.id
                  ? true
                  : userForm.active
              }
              disabled={userModalMode === "edit" && editUserTarget?.id === currentUser?.id}
              onChange={(event) => updateUserFormField("active", event.target.checked)}
            />
            <span>Compte actif (autorise la connexion au campus)</span>
          </label>
          {userModalMode === "edit" && editUserTarget?.id === currentUser?.id ? (
            <p className="field-hint">
              Tu ne peux pas désactiver ton propre compte : un administrateur déconnecté ne pourrait
              plus administrer le campus.
            </p>
          ) : null}

          <div className="modal-actions">
            <button
              type="button"
              className="btn btn-secondary"
              disabled={userSaving}
              onClick={() => {
                userDetailAbortRef.current?.abort();
                setUserModalMode(null);
              }}
            >
              Annuler
            </button>
            <button
              type="submit"
              className="btn btn-primary"
              disabled={userSaving}
              aria-busy={userSaving}
              data-testid="admin-user-modal-submit"
            >
              {userSaving
                ? "Enregistrement…"
                : userModalMode === "create"
                  ? "Créer l'utilisateur"
                  : "Enregistrer les modifications"}
            </button>
          </div>
        </form>
      </ModalDialog>

      {/* ==================== MODALE SUPPRESSION UTILISATEUR ==================== */}
      <ModalDialog
        open={userDeleteTarget !== null}
        title="Confirmer la suppression"
        description="La suppression est définitive et révoque toutes les sessions du compte. Elle est refusée par le serveur si cet utilisateur est encore référencé par une réservation (comme titulaire ou auteur d'une révocation)."
        onClose={() => {
          if (!userDeleting) {
            setUserDeleteTarget(null);
          }
        }}
      >
        {userDeleteTarget ? (
          <>
            {userDeleteError ? (
              <div className="alert alert-error" role="alert" data-testid="admin-user-delete-error">
                <AlertCircle size={17} aria-hidden="true" style={{ flexShrink: 0, marginTop: 1 }} />
                <span>{userDeleteError}</span>
              </div>
            ) : null}

            <div className="modal-summary-box">
              <div className="modal-summary-row">
                <span className="cell-secondary">Utilisateur</span>
                <strong>{userDeleteTarget.fullName}</strong>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">E-mail</span>
                <span>{userDeleteTarget.email}</span>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">Rôle</span>
                <span className="chip">{getRoleLabel(userDeleteTarget.role)}</span>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">Statut</span>
                <UserActiveBadge active={userDeleteTarget.active} />
              </div>
            </div>

            <div className="modal-actions">
              <button
                type="button"
                className="btn btn-secondary"
                disabled={userDeleting}
                onClick={() => setUserDeleteTarget(null)}
              >
                Annuler
              </button>
              <button
                type="button"
                className="btn btn-danger-solid"
                disabled={userDeleting}
                aria-busy={userDeleting}
                onClick={() => void handleConfirmDeleteUser()}
                data-testid="admin-confirm-delete-user-btn"
              >
                {userDeleting ? "Suppression…" : "Confirmer la suppression"}
              </button>
            </div>
          </>
        ) : null}
      </ModalDialog>
    </>
  );
}
