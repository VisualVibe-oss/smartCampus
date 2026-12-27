"use client";

import React, { Suspense, useCallback, useEffect, useId, useMemo, useRef, useState } from "react";
import Link from "next/link";
import { useRouter, useSearchParams } from "next/navigation";
import { Building2, ChevronRight, RotateCcw, Search, Users } from "lucide-react";
import { AppShell } from "@/components/AppShell";
import {
  AccessDeniedState,
  EmptyState,
  ErrorState,
  LoadingPageSkeleton,
} from "@/components/StateView";
import { useSmartCampus } from "@/context/SmartCampusContext";
import { ApiBoundaryError } from "@/lib/api-boundary";
import { getRoleLabel } from "@/lib/format";
import {
  buildRoomSearchQueryParams,
  EMPTY_ROOM_FILTERS,
  hasAnyActiveFilter,
  hasFilterErrors,
  parseRoomSearchFromUrlParams,
  validateRoomSearchFilters,
  type RoomFilterValidationErrors,
  type RoomSearchFilters,
} from "@/lib/rooms-api";
import type { RoomCatalogueResponse } from "@/types/contracts";

function isAbortError(error: unknown): boolean {
  return (
    (error instanceof DOMException && error.name === "AbortError") ||
    (error instanceof Error && error.name === "AbortError")
  );
}

function RoomsCatalogueContent() {
  const router = useRouter();
  const routerRef = useRef(router);
  routerRef.current = router;
  const searchParams = useSearchParams();
  const {
    appMode,
    currentUser,
    publicRooms,
    equipments,
    knownApiBuildings,
    fetchApiRooms,
    fetchApiEquipments,
  } = useSmartCampus();

  const initialFilters = useMemo(
    () => parseRoomSearchFromUrlParams(new URLSearchParams(searchParams.toString())),
    // Initialisation au montage ; les changements ultérieurs sont pilotés par les contrôles
    // eslint-disable-next-line react-hooks/exhaustive-deps
    []
  );

  const [filters, setFilters] = useState<RoomSearchFilters>(initialFilters);
  const [validationErrors, setValidationErrors] = useState<RoomFilterValidationErrors>(() =>
    validateRoomSearchFilters(initialFilters)
  );

  const initialQueryKey = useMemo(
    () =>
      hasFilterErrors(validateRoomSearchFilters(initialFilters))
        ? ""
        : buildRoomSearchQueryParams(initialFilters).toString(),
    [initialFilters]
  );

  // État API réel (utilisé uniquement quand appMode === "api")
  const [apiRooms, setApiRooms] = useState<RoomCatalogueResponse[]>([]);
  const [loading, setLoading] = useState<boolean>(appMode === "api");
  const [apiError, setApiError] = useState<{ kind: "error" | "forbidden"; message: string } | null>(
    null
  );
  const [hasLoadedOnce, setHasLoadedOnce] = useState<boolean>(false);
  const [campusHasZeroActiveRooms, setCampusHasZeroActiveRooms] = useState<boolean>(false);
  const [displayedQueryKey, setDisplayedQueryKey] = useState<string>(initialQueryKey);

  const requestSeqRef = useRef<number>(0);
  const activeAbortRef = useRef<AbortController | null>(null);
  const debounceTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const inFlightQueryKeyRef = useRef<string | null>(null);
  const lastFetchedQueryKeyRef = useRef<string | null>(null);
  const hasRequestedOnceRef = useRef<boolean>(false);
  const lastSyncedUrlRef = useRef<string>(
    searchParams.toString() ? `/rooms?${searchParams.toString()}` : "/rooms"
  );

  const searchId = useId();
  const nameErrorId = useId();
  const buildingId = useId();
  const capacityId = useId();
  const capacityErrorId = useId();
  const equipmentSelectId = useId();
  const equipmentErrorId = useId();

  const clearDebounceTimer = useCallback(() => {
    if (debounceTimerRef.current !== null) {
      clearTimeout(debounceTimerRef.current);
      debounceTimerRef.current = null;
    }
  }, []);

  const cancelPendingSearch = useCallback(() => {
    clearDebounceTimer();
    requestSeqRef.current += 1;
    activeAbortRef.current?.abort();
    activeAbortRef.current = null;
    inFlightQueryKeyRef.current = null;
  }, [clearDebounceTimer]);

  const syncUrlToQueryKey = useCallback((queryKey: string) => {
    const nextUrl = queryKey ? `/rooms?${queryKey}` : "/rooms";
    if (lastSyncedUrlRef.current !== nextUrl) {
      lastSyncedUrlRef.current = nextUrl;
      routerRef.current.replace(nextUrl, { scroll: false });
    }
  }, []);

  // Chargement des options d'équipements depuis GET /api/equipment (autorisé pour tous les rôles)
  useEffect(() => {
    if (appMode !== "api" || !currentUser || equipments.length > 0) {
      return;
    }
    const controller = new AbortController();
    void fetchApiEquipments(controller.signal).catch(() => {
      // Non bloquant : la liste principale reste exploitable si /api/equipment échoue.
    });
    return () => controller.abort();
  }, [appMode, currentUser, equipments.length, fetchApiEquipments]);

  const executeApiSearch = useCallback(
    async (targetFilters: RoomSearchFilters, options: { force?: boolean } = {}) => {
      if (appMode !== "api" || !currentUser) {
        return;
      }

      const errors = validateRoomSearchFilters(targetFilters);
      setValidationErrors(errors);
      if (hasFilterErrors(errors)) {
        cancelPendingSearch();
        setLoading(false);
        if (lastFetchedQueryKeyRef.current !== null) {
          syncUrlToQueryKey(lastFetchedQueryKeyRef.current);
        }
        return;
      }

      const params = buildRoomSearchQueryParams(targetFilters);
      const queryKey = params.toString();

      // Évite de dupliquer une requête identique déjà en vol
      if (!options.force && inFlightQueryKeyRef.current === queryKey) {
        return;
      }

      // Déduplication : annule et invalide d'abord toute requête concurrente en attente (scénario A-B-A)
      // avant de restituer les résultats déjà chargés et l'URL cohérente sans appel réseau superflu.
      if (!options.force && lastFetchedQueryKeyRef.current === queryKey) {
        cancelPendingSearch();
        setLoading(false);
        setApiError(null);
        syncUrlToQueryKey(queryKey);
        return;
      }

      cancelPendingSearch();
      hasRequestedOnceRef.current = true;
      const controller = new AbortController();
      activeAbortRef.current = controller;
      inFlightQueryKeyRef.current = queryKey;
      const mySeq = requestSeqRef.current;

      setLoading(true);
      setApiError(null);

      try {
        const rooms = await fetchApiRooms(targetFilters, controller.signal);
        if (requestSeqRef.current !== mySeq) {
          return;
        }
        activeAbortRef.current = null;
        inFlightQueryKeyRef.current = null;
        lastFetchedQueryKeyRef.current = queryKey;
        setDisplayedQueryKey(queryKey);
        syncUrlToQueryKey(queryKey);
        setApiRooms(rooms);
        setHasLoadedOnce(true);
        if (!hasAnyActiveFilter(targetFilters)) {
          setCampusHasZeroActiveRooms(rooms.length === 0);
        } else if (rooms.length > 0) {
          setCampusHasZeroActiveRooms(false);
        }
      } catch (error) {
        if (isAbortError(error) || requestSeqRef.current !== mySeq) {
          return;
        }
        activeAbortRef.current = null;
        inFlightQueryKeyRef.current = null;
        // Invalide la clé dédupliquée pour qu'un retour sur la recherche précédente recharge proprement
        lastFetchedQueryKeyRef.current = null;
        if (error instanceof ApiBoundaryError) {
          if (error.status === 401 || error.code === "SESSION_EXPIRED") {
            return;
          }
          if (error.status === 403 || error.code === "FORBIDDEN") {
            setApiError({ kind: "forbidden", message: error.message });
            return;
          }
          setApiError({ kind: "error", message: error.message });
          return;
        }
        setApiError({
          kind: "error",
          message: "Impossible de charger le catalogue des salles pour le moment.",
        });
      } finally {
        if (requestSeqRef.current === mySeq) {
          setLoading(false);
        }
      }
    },
    [appMode, currentUser, fetchApiRooms, cancelPendingSearch, syncUrlToQueryKey]
  );

  // Déclenche la recherche API avec anti-rebond léger sur les saisies texte
  useEffect(() => {
    if (appMode !== "api" || !currentUser) {
      return;
    }
    const errors = validateRoomSearchFilters(filters);
    setValidationErrors(errors);
    if (hasFilterErrors(errors)) {
      cancelPendingSearch();
      setLoading(false);
      if (lastFetchedQueryKeyRef.current !== null) {
        syncUrlToQueryKey(lastFetchedQueryKeyRef.current);
      }
      return;
    }

    const queryKey = buildRoomSearchQueryParams(filters).toString();

    // Si une requête en cours correspond à d'autres filtres, l'invalider immédiatement
    // pour empêcher toute réponse tardive pendant la fenêtre d'anti-rebond.
    if (inFlightQueryKeyRef.current !== null && inFlightQueryKeyRef.current !== queryKey) {
      cancelPendingSearch();
      setLoading(false);
    }

    // Retour sur les filtres déjà chargés (ex. A-B-A) : rétablit l'état et l'URL sans appel inutile
    if (lastFetchedQueryKeyRef.current === queryKey) {
      clearDebounceTimer();
      setLoading(false);
      setApiError(null);
      syncUrlToQueryKey(queryKey);
      return;
    }

    // Requête identique déjà en cours (ex. après soumission manuelle ou réinitialisation)
    if (inFlightQueryKeyRef.current === queryKey) {
      clearDebounceTimer();
      return;
    }

    clearDebounceTimer();
    const delayMs = !hasRequestedOnceRef.current ? 0 : 220;
    debounceTimerRef.current = setTimeout(() => {
      debounceTimerRef.current = null;
      void executeApiSearch(filters);
    }, delayMs);

    return () => {
      clearDebounceTimer();
    };
  }, [
    appMode,
    currentUser,
    filters,
    executeApiSearch,
    cancelPendingSearch,
    clearDebounceTimer,
    syncUrlToQueryKey,
  ]);

  // Charge les options de bâtiments si l'arrivée sur /rooms comporte déjà un filtre building
  useEffect(() => {
    if (
      appMode !== "api" ||
      !currentUser ||
      knownApiBuildings.length > 1 ||
      !hasAnyActiveFilter(initialFilters)
    ) {
      return;
    }
    const controller = new AbortController();
    void fetchApiRooms({}, controller.signal).catch(() => {
      // Non bloquant : la liste filtrée principale gère l'erreur si nécessaire.
    });
    return () => controller.abort();
  }, [appMode, currentUser, knownApiBuildings.length, initialFilters, fetchApiRooms]);

  useEffect(() => {
    return () => {
      cancelPendingSearch();
    };
  }, [cancelPendingSearch]);

  // Mode démo : filtrage client local identique à UI-01
  const demoBuildings = useMemo(() => {
    const unique = new Set(publicRooms.map((room) => room.building));
    return Array.from(unique).sort((a, b) => a.localeCompare(b, "fr"));
  }, [publicRooms]);

  const demoFilteredRooms = useMemo(() => {
    if (appMode !== "demo") {
      return [];
    }
    const normalizedQuery = filters.name.trim().toLowerCase();
    const minCapNumber = filters.minCapacity.trim() ? Number(filters.minCapacity) : null;

    return publicRooms.filter((room) => {
      if (normalizedQuery) {
        const matches =
          room.name.toLowerCase().includes(normalizedQuery) ||
          room.code.toLowerCase().includes(normalizedQuery) ||
          room.building.toLowerCase().includes(normalizedQuery);
        if (!matches) {
          return false;
        }
      }
      if (filters.building && room.building !== filters.building) {
        return false;
      }
      if (minCapNumber !== null && !Number.isNaN(minCapNumber) && room.capacity < minCapNumber) {
        return false;
      }
      if (
        filters.equipmentId &&
        !room.equipment.some((item) => item.id === filters.equipmentId)
      ) {
        return false;
      }
      return true;
    });
  }, [appMode, publicRooms, filters]);

  const buildings = useMemo(() => {
    const base = appMode === "api" ? knownApiBuildings : demoBuildings;
    if (filters.building && !base.includes(filters.building)) {
      return [...base, filters.building].sort((a, b) => a.localeCompare(b, "fr"));
    }
    return base;
  }, [appMode, knownApiBuildings, demoBuildings, filters.building]);

  const displayedRooms = appMode === "api" ? apiRooms : demoFilteredRooms;
  const activeFilterCount = hasAnyActiveFilter(filters);
  const currentQueryString = useMemo(
    () =>
      hasFilterErrors(validationErrors)
        ? ""
        : buildRoomSearchQueryParams(filters).toString(),
    [filters, validationErrors]
  );

  const handleResetFilters = () => {
    setFilters(EMPTY_ROOM_FILTERS);
    setValidationErrors({});
    if (appMode === "api") {
      void executeApiSearch(EMPTY_ROOM_FILTERS, { force: true });
    }
  };

  const handleSubmitForm = (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (appMode === "api") {
      void executeApiSearch(filters, { force: true });
    }
  };

  const linkQueryString = appMode === "api" ? displayedQueryKey : currentQueryString;

  const buildRoomHref = (roomId: string) =>
    linkQueryString
      ? `/rooms/${encodeURIComponent(roomId)}?from=${encodeURIComponent(linkQueryString)}`
      : `/rooms/${encodeURIComponent(roomId)}`;

  return (
    <AppShell pageTitle="Catalogue des salles">
      <div className="page-header">
        <h1 className="page-title">Catalogue des salles</h1>
        <p className="page-subtitle">
          Consulte les salles actives du campus, combine les filtres de recherche et vérifie une
          fenêtre de 168 heures.
        </p>
      </div>

      <section className="card" aria-label="Filtres du catalogue des salles">
        <form onSubmit={handleSubmitForm} noValidate>
          <div className="filter-grid">
            <div className="field">
              <label htmlFor={searchId} className="field-label">
                Nom de salle
              </label>
              <div className="input-wrap">
                <span className="input-icon" aria-hidden="true">
                  <Search size={16} />
                </span>
                <input
                  id={searchId}
                  type="search"
                  className="input has-left-icon"
                  placeholder="Ex. Lavoisier, Amphithéâtre"
                  value={filters.name}
                  aria-invalid={Boolean(validationErrors.name)}
                  aria-describedby={validationErrors.name ? nameErrorId : undefined}
                  onChange={(event) =>
                    setFilters((prev) => ({ ...prev, name: event.target.value }))
                  }
                />
              </div>
              {validationErrors.name ? (
                <p id={nameErrorId} className="field-error" role="alert">
                  {validationErrors.name}
                </p>
              ) : null}
            </div>

            <div className="field">
              <label htmlFor={buildingId} className="field-label">
                Bâtiment
              </label>
              <select
                id={buildingId}
                className="select"
                value={filters.building}
                onChange={(event) =>
                  setFilters((prev) => ({ ...prev, building: event.target.value }))
                }
              >
                <option value="">Tous les bâtiments</option>
                {buildings.map((item) => (
                  <option key={item} value={item}>
                    {item}
                  </option>
                ))}
              </select>
            </div>

            <div className="field">
              <label htmlFor={capacityId} className="field-label">
                Capacité minimale
              </label>
              <input
                id={capacityId}
                type="number"
                inputMode="numeric"
                min={1}
                step={1}
                className="input"
                placeholder="Ex. 25"
                value={filters.minCapacity}
                aria-invalid={Boolean(validationErrors.minCapacity)}
                aria-describedby={validationErrors.minCapacity ? capacityErrorId : undefined}
                onChange={(event) =>
                  setFilters((prev) => ({ ...prev, minCapacity: event.target.value }))
                }
              />
              {validationErrors.minCapacity ? (
                <p id={capacityErrorId} className="field-error" role="alert">
                  {validationErrors.minCapacity}
                </p>
              ) : null}
            </div>

            <div className="field">
              <label htmlFor={equipmentSelectId} className="field-label">
                Équipement
              </label>
              <select
                id={equipmentSelectId}
                className="select"
                value={filters.equipmentId}
                aria-invalid={Boolean(validationErrors.equipmentId)}
                aria-describedby={validationErrors.equipmentId ? equipmentErrorId : undefined}
                onChange={(event) =>
                  setFilters((prev) => ({ ...prev, equipmentId: event.target.value }))
                }
              >
                <option value="">Tous les équipements</option>
                {equipments.map((item) => (
                  <option key={item.id} value={item.id}>
                    {item.name}
                  </option>
                ))}
              </select>
              {validationErrors.equipmentId ? (
                <p id={equipmentErrorId} className="field-error" role="alert">
                  {validationErrors.equipmentId}
                </p>
              ) : null}
            </div>
          </div>

          <div className="table-footer">
            <span role="status" aria-live="polite" data-testid="rooms-result-count">
              {loading
                ? "Recherche des salles en cours…"
                : hasFilterErrors(validationErrors)
                  ? "Corrige les filtres invalides pour lancer la recherche."
                  : `${displayedRooms.length} salle${displayedRooms.length > 1 ? "s" : ""} active${
                      displayedRooms.length > 1 ? "s" : ""
                    } affichée${displayedRooms.length > 1 ? "s" : ""}${
                      appMode === "demo" ? ` sur ${publicRooms.length}` : ""
                    }`}
            </span>

            <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
              {appMode === "api" ? (
                <button
                  type="submit"
                  className="btn btn-primary btn-sm"
                  disabled={loading || hasFilterErrors(validationErrors)}
                >
                  <Search size={14} aria-hidden="true" />
                  <span>Filtrer</span>
                </button>
              ) : null}
              {activeFilterCount ? (
                <button
                  type="button"
                  className="btn btn-ghost btn-sm"
                  onClick={handleResetFilters}
                >
                  <RotateCcw size={14} aria-hidden="true" />
                  <span>Réinitialiser les filtres</span>
                </button>
              ) : null}
            </div>
          </div>
        </form>
      </section>

      {appMode === "api" && apiError?.kind === "forbidden" ? (
        <AccessDeniedState
          roleLabel={currentUser ? getRoleLabel(currentUser.role) : "Membre"}
          serverMessage={apiError.message}
        />
      ) : appMode === "api" && apiError?.kind === "error" ? (
        <ErrorState
          title="Impossible de charger les salles"
          description={apiError.message}
          onRetry={() => void executeApiSearch(filters, { force: true })}
          retryLabel="Réessayer"
        />
      ) : appMode === "api" && loading && !hasLoadedOnce ? (
        <section
          className="rooms-grid"
          role="status"
          aria-busy="true"
          aria-label="Chargement du catalogue des salles"
        >
          {[1, 2, 3].map((slot) => (
            <div key={slot} className="card card-pad" style={{ display: "flex", flexDirection: "column", gap: 12 }}>
              <div className="skeleton-line" style={{ width: "35%" }} />
              <div className="skeleton-line" style={{ width: "80%" }} />
              <div className="skeleton-line" style={{ width: "55%" }} />
              <div className="skeleton-line" style={{ width: "100%", height: 36 }} />
            </div>
          ))}
        </section>
      ) : displayedRooms.length === 0 ? (
        <div className="card">
          {appMode === "api" && campusHasZeroActiveRooms && !activeFilterCount ? (
            <EmptyState
              title="Aucune salle active disponible"
              description="Le campus ne comporte actuellement aucune salle active publiée au catalogue."
              actionLabel="Actualiser le catalogue"
              onAction={() => void executeApiSearch(filters, { force: true })}
            />
          ) : (
            <EmptyState
              title="Aucune salle ne correspond à ces critères"
              description="Ajuste la capacité minimale, le bâtiment, le nom ou l'équipement sélectionné pour afficher d'autres salles actives."
              actionLabel={activeFilterCount ? "Réinitialiser les filtres" : undefined}
              onAction={activeFilterCount ? handleResetFilters : undefined}
            />
          )}
        </div>
      ) : (
        <section
          className="rooms-grid"
          aria-label="Liste des salles actives"
          aria-busy={loading}
          style={loading ? { opacity: 0.72, transition: "opacity 0.15s ease" } : undefined}
        >
          {displayedRooms.map((room) => (
            <article key={room.id} className="card room-card" data-testid={`room-card-${room.code}`}>
              <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
                <div className="card-header-row">
                  <span className="badge badge-demo">{room.code}</span>
                  <span
                    style={{
                      display: "inline-flex",
                      alignItems: "center",
                      gap: 5,
                      fontSize: 13,
                      fontWeight: 600,
                      color: "var(--sc-text-secondary)",
                    }}
                  >
                    <Users size={14} aria-hidden="true" />
                    <span>{room.capacity} places</span>
                  </span>
                </div>

                <div>
                  <h2 style={{ fontSize: 17, fontWeight: 700, overflowWrap: "anywhere" }}>
                    {room.name}
                  </h2>
                  <p
                    style={{
                      marginTop: 4,
                      display: "inline-flex",
                      alignItems: "center",
                      gap: 6,
                      fontSize: 13.5,
                      color: "var(--sc-text-secondary)",
                    }}
                  >
                    <Building2 size={14} aria-hidden="true" />
                    <span>Bâtiment {room.building}</span>
                  </p>
                </div>

                <div className="chips-list" aria-label="Équipements disponibles">
                  {room.equipment.length > 0 ? (
                    room.equipment.map((eq) => (
                      <span key={eq.id} className="chip">
                        {eq.name}
                      </span>
                    ))
                  ) : (
                    <span className="cell-secondary">Aucun équipement renseigné</span>
                  )}
                </div>
              </div>

              <div style={{ paddingTop: 8, borderTop: "1px solid var(--sc-border)" }}>
                <Link href={buildRoomHref(room.id)} className="btn btn-secondary btn-full">
                  <span>Voir la fiche et la disponibilité</span>
                  <ChevronRight size={16} aria-hidden="true" />
                </Link>
              </div>
            </article>
          ))}
        </section>
      )}
    </AppShell>
  );
}

export default function RoomsCataloguePage() {
  return (
    <Suspense fallback={<LoadingPageSkeleton label="Chargement du catalogue des salles…" />}>
      <RoomsCatalogueContent />
    </Suspense>
  );
}
