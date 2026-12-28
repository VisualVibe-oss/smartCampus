"use client";

import React, {
  Suspense,
  useCallback,
  useEffect,
  useId,
  useMemo,
  useRef,
  useState,
} from "react";
import Link from "next/link";
import { useSearchParams } from "next/navigation";
import {
  AlertCircle,
  Ban,
  CheckCircle2,
  Eye,
  RefreshCw,
  RotateCcw,
  Search,
} from "lucide-react";
import { AppShell } from "@/components/AppShell";
import { ModalDialog } from "@/components/ModalDialog";
import {
  AccessDeniedState,
  EmptyState,
  ErrorState,
  LoadingPageSkeleton,
} from "@/components/StateView";
import { ReservationStatusBadge } from "@/components/StatusBadge";
import { useSmartCampus } from "@/context/SmartCampusContext";
import { ApiBoundaryError } from "@/lib/api-boundary";
import {
  canCancelReservation,
  formatDateTime,
  formatShortDate,
  formatTime,
  getRoleLabel,
  resolveReservationEndAt,
} from "@/lib/format";
import {
  classifyReservation,
  computePersonalReservationStats,
  filterPersonalReservations,
  getTemporalPhaseLabel,
  resolveEffectiveDisplayStatus,
  type ReservationListFilter,
  type ReservationSortOrder,
} from "@/lib/reservations-api";
import type { ReservationResponse } from "@/types/contracts";

const FILTER_TABS: readonly { key: ReservationListFilter; label: string }[] = [
  { key: "ALL", label: "Historique complet" },
  { key: "UPCOMING", label: "À venir" },
  { key: "ONGOING", label: "En cours" },
  { key: "COMPLETED", label: "Terminées" },
  { key: "CANCELLED", label: "Annulées" },
  { key: "REVOKED", label: "Révoquées" },
];

function MyReservationsContent() {
  const searchParams = useSearchParams();
  const {
    appMode,
    currentUser,
    myReservations,
    myReservationsLoaded,
    myReservationsLoading,
    myReservationsError,
    now,
    fetchApiMyReservations,
    fetchApiReservationById,
    cancelApiReservation,
    cancelMyReservation,
  } = useSmartCampus();

  const [statusFilter, setStatusFilter] = useState<ReservationListFilter>("ALL");
  const [searchQuery, setSearchQuery] = useState<string>("");
  const [sortOrder, setSortOrder] = useState<ReservationSortOrder>("start_desc");
  const [detailTarget, setDetailTarget] = useState<ReservationResponse | null>(null);
  const [cancelTarget, setCancelTarget] = useState<ReservationResponse | null>(null);
  const [cancelling, setCancelling] = useState<boolean>(false);
  const [feedback, setFeedback] = useState<{ type: "success" | "error"; text: string } | null>(
    null
  );

  const cancelInFlightRef = useRef<boolean>(false);
  const selectedAppliedRef = useRef<string | null>(null);
  const detailAbortRef = useRef<AbortController | null>(null);
  const detailSeqRef = useRef<number>(0);
  const detailIsFreshRef = useRef(false);

  const filterTabRefs = useRef<Record<string, HTMLButtonElement | null>>({});

  const handleFilterTabKeyDown = (
    event: React.KeyboardEvent<HTMLButtonElement>,
    currentKey: ReservationListFilter
  ) => {
    const idx = FILTER_TABS.findIndex((t) => t.key === currentKey);
    if (idx === -1) {
      return;
    }
    let nextTab: (typeof FILTER_TABS)[number] | null = null;
    if (event.key === "ArrowRight") {
      nextTab = FILTER_TABS[(idx + 1) % FILTER_TABS.length]!;
    } else if (event.key === "ArrowLeft") {
      nextTab = FILTER_TABS[(idx - 1 + FILTER_TABS.length) % FILTER_TABS.length]!;
    } else if (event.key === "Home") {
      nextTab = FILTER_TABS[0]!;
    } else if (event.key === "End") {
      nextTab = FILTER_TABS[FILTER_TABS.length - 1]!;
    }
    if (nextTab) {
      event.preventDefault();
      setStatusFilter(nextTab.key);
      filterTabRefs.current[nextTab.key]?.focus();
    }
  };

  const searchInputId = useId();
  const filterSelectId = useId();
  const sortSelectId = useId();

  // Chargement réel GET /api/reservations/me en mode API
  useEffect(() => {
    if (appMode !== "api" || !currentUser) {
      return;
    }
    const controller = new AbortController();
    void fetchApiMyReservations(controller.signal).catch(() => {
      // Erreur exposée de manière centralisée via myReservationsError (ou 401 -> redirection login)
    });
    return () => controller.abort();
  }, [appMode, currentUser, fetchApiMyReservations]);

  const openDetail = useCallback(
    (reservation: ReservationResponse) => {
      detailAbortRef.current?.abort();
      const seq = ++detailSeqRef.current;
      detailIsFreshRef.current = false;
      setDetailTarget(reservation);
      if (appMode !== "api") {
        return;
      }
      const controller = new AbortController();
      detailAbortRef.current = controller;
      // Rafraîchit la fiche GET /api/reservations/{id} avant affichage pour refléter l'état serveur
      void fetchApiReservationById(reservation.id, controller.signal)
        .then((fresh) => {
          if (controller.signal.aborted || detailSeqRef.current !== seq) {
            return;
          }
          detailIsFreshRef.current = true;
          setDetailTarget((current) => (current && current.id === fresh.id ? fresh : current));
        })
        .catch(() => {
          // Non bloquant : la fiche issue de la liste reste exploitable
        });
    },
    [appMode, fetchApiReservationById]
  );

  const closeDetail = useCallback(() => {
    detailAbortRef.current?.abort();
    detailAbortRef.current = null;
    detailSeqRef.current += 1;
    detailIsFreshRef.current = false;
    setDetailTarget(null);
  }, []);

  useEffect(() => () => detailAbortRef.current?.abort(), []);

  // Ouverture directe de la fiche détail si ?selected=<id> est présent dans l'URL
  useEffect(() => {
    const selectedId = searchParams.get("selected");
    if (!selectedId || selectedAppliedRef.current === selectedId) {
      return;
    }
    const found = myReservations.find((item) => item.id === selectedId);
    if (found) {
      selectedAppliedRef.current = selectedId;
      openDetail(found);
    }
  }, [searchParams, myReservations, openDetail]);

  // Synchronise detailTarget si la liste a été rafraîchie depuis le serveur
  useEffect(() => {
    if (!detailTarget) {
      return;
    }
    const updated = myReservations.find((item) => item.id === detailTarget.id);
    if (updated && updated !== detailTarget && !detailIsFreshRef.current) {
      setDetailTarget(updated);
    }
  }, [myReservations, detailTarget]);

  const stats = useMemo(
    () => computePersonalReservationStats(myReservations, now),
    [myReservations, now]
  );

  const filteredReservations = useMemo(
    () =>
      filterPersonalReservations(myReservations, {
        filter: statusFilter,
        search: searchQuery,
        sort: sortOrder,
        now,
      }),
    [myReservations, statusFilter, searchQuery, sortOrder, now]
  );

  const hasActiveFilters = statusFilter !== "ALL" || searchQuery.trim().length > 0;

  const handleResetFilters = () => {
    setStatusFilter("ALL");
    setSearchQuery("");
    setSortOrder("start_desc");
  };

  const handleRefresh = () => {
    if (appMode !== "api" || myReservationsLoading) {
      return;
    }
    setFeedback(null);
    void fetchApiMyReservations().catch(() => {
      // Erreur portée par myReservationsError
    });
  };

  const handleConfirmCancel = async () => {
    if (!cancelTarget || cancelInFlightRef.current || cancelling) {
      return;
    }
    const targetId = cancelTarget.id;

    if (appMode === "demo") {
      try {
        const updated = cancelMyReservation(targetId);
        setCancelTarget(null);
        if (detailTarget?.id === updated.id) {
          setDetailTarget(updated);
        }
        setFeedback({
          type: "success",
          text: `La réservation de la salle ${updated.roomCode} a été annulée. Ton accueil et ta liste sont à jour.`,
        });
      } catch (error) {
        const message =
          error instanceof ApiBoundaryError
            ? error.message
            : "Impossible d'annuler cette réservation.";
        setFeedback({ type: "error", text: message });
        setCancelTarget(null);
      }
      return;
    }

    cancelInFlightRef.current = true;
    setCancelling(true);
    setFeedback(null);

    try {
      const updated = await cancelApiReservation(targetId);
      setCancelTarget(null);
      if (detailTarget?.id === updated.id) {
        setDetailTarget(updated);
      }
      setFeedback({
        type: "success",
        text: `La réservation de la salle ${updated.roomCode} a été annulée et le créneau est libéré.`,
      });
    } catch (error) {
      setCancelTarget(null);
      if (error instanceof ApiBoundaryError) {
        if (error.status === 401 || error.code === "SESSION_EXPIRED") {
          return;
        }
        setFeedback({ type: "error", text: error.message });
      } else {
        setFeedback({
          type: "error",
          text: "Impossible d'annuler cette réservation pour le moment.",
        });
      }
    } finally {
      cancelInFlightRef.current = false;
      setCancelling(false);
    }
  };

  const countForTab = (key: ReservationListFilter): number => {
    switch (key) {
      case "ALL":
        return stats.total;
      case "CONFIRMED":
        return stats.activeConfirmed;
      case "UPCOMING":
        return stats.upcoming;
      case "ONGOING":
        return stats.ongoing;
      case "COMPLETED":
        return stats.completed;
      case "CANCELLED":
        return stats.cancelled;
      case "REVOKED":
        return stats.revoked;
    }
  };

  return (
    <AppShell pageTitle="Mes réservations">
      <div className="page-header">
        <div className="card-header-row">
          <div>
            <h1 className="page-title">Mes réservations</h1>
            <p className="page-subtitle">
              Suis tes créneaux personnels de 168 heures, consulte ton historique complet ou annule
              une réservation confirmée encore active.
            </p>
          </div>
          {appMode === "api" ? (
            <button
              type="button"
              className="btn btn-secondary btn-sm"
              onClick={handleRefresh}
              disabled={myReservationsLoading}
              data-testid="refresh-reservations-btn"
            >
              <RefreshCw size={14} aria-hidden="true" />
              <span>{myReservationsLoading ? "Actualisation…" : "Actualiser"}</span>
            </button>
          ) : null}
        </div>
      </div>

      {feedback ? (
        <div
          className={`alert ${feedback.type === "success" ? "alert-success" : "alert-error"}`}
          role={feedback.type === "error" ? "alert" : "status"}
          aria-live="polite"
          data-testid="reservations-feedback"
        >
          {feedback.type === "success" ? (
            <CheckCircle2
              size={18}
              aria-hidden="true"
              style={{ flexShrink: 0, marginTop: 1 }}
            />
          ) : (
            <AlertCircle
              size={18}
              aria-hidden="true"
              style={{ flexShrink: 0, marginTop: 1 }}
            />
          )}
          <span>{feedback.text}</span>
        </div>
      ) : null}

      {appMode === "api" && myReservationsError?.kind === "forbidden" ? (
        <AccessDeniedState
          roleLabel={currentUser ? getRoleLabel(currentUser.role) : "Membre"}
          serverMessage={myReservationsError.message}
        />
      ) : appMode === "api" && myReservationsError?.kind === "error" ? (
        <ErrorState
          title="Impossible de charger tes réservations"
          description={myReservationsError.message}
          onRetry={handleRefresh}
          retryLabel="Réessayer"
        />
      ) : appMode === "api" && myReservationsLoading && !myReservationsLoaded ? (
        <section
          className="card card-pad"
          role="status"
          aria-busy="true"
          aria-label="Chargement de tes réservations"
        >
          <p style={{ fontWeight: 600 }}>Chargement de tes réservations…</p>
          <div style={{ marginTop: 16, display: "flex", flexDirection: "column", gap: 12 }}>
            <div className="skeleton-line" style={{ width: "45%" }} />
            <div className="skeleton-line" style={{ width: "100%", height: 42 }} />
            <div className="skeleton-line" style={{ width: "100%", height: 42 }} />
          </div>
        </section>
      ) : (
        <>
          <section
            className="stats-kpi-grid"
            aria-label="Synthèse de mes réservations"
            data-testid="reservations-kpi-grid"
          >
            <div className="kpi-tile">
              <span className="kpi-label">Actives (à venir / en cours)</span>
              <span className="kpi-value" data-testid="kpi-active-count">
                {stats.activeConfirmed}
              </span>
            </div>
            <div className="kpi-tile">
              <span className="kpi-label">À venir</span>
              <span className="kpi-value" data-testid="kpi-upcoming-count">
                {stats.upcoming}
              </span>
            </div>
            <div className="kpi-tile">
              <span className="kpi-label">Terminées</span>
              <span className="kpi-value" data-testid="kpi-completed-count">
                {stats.completed}
              </span>
            </div>
            <div className="kpi-tile">
              <span className="kpi-label">Annulées / Révoquées</span>
              <span className="kpi-value" data-testid="kpi-closed-count">
                {stats.cancelled + stats.revoked}
              </span>
            </div>
          </section>

          <section className="card" aria-label="Liste de mes réservations">
            <div className="tabs-bar" role="tablist" aria-label="Catégories de réservations" style={{ padding: "0 16px" }}>
              {FILTER_TABS.map((tab) => {
                const isSelected =
                  statusFilter === tab.key || (statusFilter === "CONFIRMED" && tab.key === "ALL");
                return (
                  <button
                    key={tab.key}
                    ref={(el) => {
                      filterTabRefs.current[tab.key] = el;
                    }}
                    type="button"
                    role="tab"
                    tabIndex={isSelected ? 0 : -1}
                    aria-selected={statusFilter === tab.key}
                    className="tab-btn"
                    onClick={() => setStatusFilter(tab.key)}
                    onKeyDown={(event) => handleFilterTabKeyDown(event, tab.key)}
                    data-testid={`res-tab-${tab.key.toLowerCase()}`}
                  >
                    <span>{tab.label}</span>
                    <span className="cell-secondary" style={{ marginTop: 0 }}>
                      ({countForTab(tab.key)})
                    </span>
                  </button>
                );
              })}
            </div>

            <div className="toolbar">
              <div className="toolbar-search">
                <label htmlFor={searchInputId} className="sr-only">
                  Rechercher par salle ou bâtiment
                </label>
                <div className="input-wrap">
                  <span className="input-icon" aria-hidden="true">
                    <Search size={16} />
                  </span>
                  <input
                    id={searchInputId}
                    type="search"
                    className="input has-left-icon"
                    placeholder="Salle ou bâtiment…"
                    value={searchQuery}
                    onChange={(event) => setSearchQuery(event.target.value)}
                  />
                </div>
              </div>

              <div className="toolbar-filters">
                <label htmlFor={filterSelectId} className="sr-only">
                  Filtrer par statut
                </label>
                <select
                  id={filterSelectId}
                  className="select"
                  style={{ minWidth: 190 }}
                  value={statusFilter}
                  onChange={(event) => setStatusFilter(event.target.value as ReservationListFilter)}
                  aria-label="Filtrer par statut"
                >
                  <option value="ALL">Tous les statuts</option>
                  <option value="CONFIRMED">Confirmée (actives)</option>
                  <option value="UPCOMING">À venir</option>
                  <option value="ONGOING">En cours</option>
                  <option value="COMPLETED">Terminée</option>
                  <option value="CANCELLED">Annulée</option>
                  <option value="REVOKED">Révoquée</option>
                </select>

                <label htmlFor={sortSelectId} className="sr-only">
                  Trier les réservations
                </label>
                <select
                  id={sortSelectId}
                  className="select"
                  style={{ minWidth: 205 }}
                  value={sortOrder}
                  onChange={(event) => setSortOrder(event.target.value as ReservationSortOrder)}
                  aria-label="Trier les réservations"
                >
                  <option value="start_desc">Début : plus récentes</option>
                  <option value="start_asc">Début : plus proches / anciennes</option>
                  <option value="created_desc">Création : plus récentes</option>
                </select>

                {hasActiveFilters ? (
                  <button
                    type="button"
                    className="btn btn-ghost btn-sm"
                    onClick={handleResetFilters}
                  >
                    <RotateCcw size={14} aria-hidden="true" />
                    <span>Réinitialiser</span>
                  </button>
                ) : null}
              </div>
            </div>

            {filteredReservations.length === 0 ? (
              <EmptyState
                title={
                  myReservations.length === 0
                    ? "Aucune réservation enregistrée"
                    : "Aucune réservation à afficher"
                }
                description={
                  myReservations.length === 0
                    ? "Tu n'as encore aucune réservation enregistrée pour ce compte. Explore le catalogue pour réserver une salle."
                    : "Aucune réservation ne correspond aux filtres ou à la recherche sélectionnés."
                }
                actionLabel={
                  myReservations.length === 0 ? "Trouver une salle" : "Afficher tout l'historique"
                }
                actionHref={myReservations.length === 0 ? "/rooms" : undefined}
                onAction={myReservations.length === 0 ? undefined : handleResetFilters}
              />
            ) : (
              <>
                <div className="data-table-wrap">
                  <table className="data-table">
                    <thead>
                      <tr>
                        <th scope="col">Salle</th>
                        <th scope="col">Début</th>
                        <th scope="col">Fin (168 h)</th>
                        <th scope="col">Statut</th>
                        <th scope="col">Actions</th>
                      </tr>
                    </thead>
                    <tbody>
                      {filteredReservations.map((reservation) => {
                        const resolvedEnd = resolveReservationEndAt(
                          reservation.startAt,
                          reservation.endAt
                        );
                        const effectiveStatus = resolveEffectiveDisplayStatus(reservation, now);
                        const category = classifyReservation(reservation, now);
                        const cancellable =
                          currentUser !== null &&
                          effectiveStatus === "CONFIRMED" &&
                          canCancelReservation(reservation, currentUser.id, now);
                        return (
                          <tr key={reservation.id} data-testid={`my-res-row-${reservation.id}`}>
                            <td>
                              <p className="cell-primary">
                                {reservation.roomCode} · {reservation.roomName}
                              </p>
                              <p className="cell-secondary">
                                Bâtiment {reservation.roomBuilding}
                              </p>
                              {effectiveStatus === "REVOKED" && reservation.revocationReason ? (
                                <p className="cell-secondary" style={{ color: "var(--sc-danger-fg)" }}>
                                  Motif : {reservation.revocationReason}
                                </p>
                              ) : null}
                            </td>
                            <td className="cell-nowrap">
                              <p className="cell-primary">
                                {formatShortDate(reservation.startAt)}
                              </p>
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
                              <div style={{ display: "flex", alignItems: "center", gap: 6, flexWrap: "wrap" }}>
                                <ReservationStatusBadge status={effectiveStatus} />
                                {category === "ONGOING" || category === "UPCOMING" ? (
                                  <span className="badge-phase">
                                    {getTemporalPhaseLabel(category)}
                                  </span>
                                ) : null}
                              </div>
                            </td>
                            <td>
                              <div
                                style={{
                                  display: "flex",
                                  alignItems: "center",
                                  gap: 6,
                                  flexWrap: "wrap",
                                }}
                              >
                                <button
                                  type="button"
                                  className="btn btn-secondary btn-sm"
                                  onClick={() => openDetail(reservation)}
                                >
                                  <Eye size={14} aria-hidden="true" />
                                  <span>Détails</span>
                                </button>
                                {cancellable ? (
                                  <button
                                    type="button"
                                    className="btn btn-danger-outline btn-sm"
                                    onClick={() => setCancelTarget(reservation)}
                                  >
                                    <Ban size={14} aria-hidden="true" />
                                    <span>Annuler</span>
                                  </button>
                                ) : null}
                              </div>
                            </td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                </div>

                <div className="mobile-cards-list">
                  {filteredReservations.map((reservation) => {
                    const resolvedEnd = resolveReservationEndAt(
                      reservation.startAt,
                      reservation.endAt
                    );
                    const effectiveStatus = resolveEffectiveDisplayStatus(reservation, now);
                    const category = classifyReservation(reservation, now);
                    const cancellable =
                      currentUser !== null &&
                      effectiveStatus === "CONFIRMED" &&
                      canCancelReservation(reservation, currentUser.id, now);
                    return (
                      <article
                        key={reservation.id}
                        className="mobile-record-card"
                        data-testid={`my-res-card-${reservation.id}`}
                      >
                        <div className="mobile-record-head">
                          <div style={{ minWidth: 0 }}>
                            <p className="cell-primary">
                              {reservation.roomCode} · {reservation.roomName}
                            </p>
                            <p className="cell-secondary">Bâtiment {reservation.roomBuilding}</p>
                          </div>
                          <div style={{ display: "flex", alignItems: "center", gap: 6, flexWrap: "wrap" }}>
                            <ReservationStatusBadge status={effectiveStatus} />
                            {category === "ONGOING" || category === "UPCOMING" ? (
                              <span className="badge-phase">{getTemporalPhaseLabel(category)}</span>
                            ) : null}
                          </div>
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
                            Motif de révocation : {reservation.revocationReason}
                          </p>
                        ) : null}

                        <div className="mobile-record-actions">
                          <button
                            type="button"
                            className="btn btn-secondary btn-sm"
                            onClick={() => openDetail(reservation)}
                          >
                            <Eye size={14} aria-hidden="true" />
                            <span>Détails</span>
                          </button>
                          {cancellable ? (
                            <button
                              type="button"
                              className="btn btn-danger-outline btn-sm"
                              onClick={() => setCancelTarget(reservation)}
                            >
                              <Ban size={14} aria-hidden="true" />
                              <span>Annuler</span>
                            </button>
                          ) : null}
                        </div>
                      </article>
                    );
                  })}
                </div>

                <div className="table-footer">
                  <span data-testid="reservations-visible-count">
                    {filteredReservations.length} réservation
                    {filteredReservations.length > 1 ? "s" : ""} affichée
                    {filteredReservations.length > 1 ? "s" : ""} sur {myReservations.length}
                  </span>
                  <span>Durée réglementaire : 168 heures écoulées</span>
                </div>
              </>
            )}
          </section>

          <ModalDialog
            open={detailTarget !== null}
            title={detailTarget ? `Salle ${detailTarget.roomCode}` : "Détails de la réservation"}
            description={
              detailTarget
                ? `${detailTarget.roomName} · Bâtiment ${detailTarget.roomBuilding}`
                : undefined
            }
            onClose={closeDetail}
          >
            {detailTarget ? (
              <>
                <div className="modal-summary-box">
                  <div className="modal-summary-row">
                    <span className="cell-secondary">Statut</span>
                    <div style={{ display: "flex", alignItems: "center", gap: 6 }}>
                      <ReservationStatusBadge
                        status={resolveEffectiveDisplayStatus(detailTarget, now)}
                      />
                      {classifyReservation(detailTarget, now) === "ONGOING" ||
                      classifyReservation(detailTarget, now) === "UPCOMING" ? (
                        <span className="badge-phase">
                          {getTemporalPhaseLabel(classifyReservation(detailTarget, now))}
                        </span>
                      ) : null}
                    </div>
                  </div>
                  <div className="modal-summary-row">
                    <span className="cell-secondary">Début</span>
                    <strong>{formatDateTime(detailTarget.startAt)}</strong>
                  </div>
                  <div className="modal-summary-row">
                    <span className="cell-secondary">Fin (+168 h)</span>
                    <strong>
                      {formatDateTime(
                        resolveReservationEndAt(detailTarget.startAt, detailTarget.endAt)
                      )}
                    </strong>
                  </div>
                  <div className="modal-summary-row">
                    <span className="cell-secondary">Créée le</span>
                    <span>{formatDateTime(detailTarget.createdAt)}</span>
                  </div>
                  {detailTarget.cancelledAt ? (
                    <div className="modal-summary-row">
                      <span className="cell-secondary">Annulée le</span>
                      <span>{formatDateTime(detailTarget.cancelledAt)}</span>
                    </div>
                  ) : null}
                  {detailTarget.revokedAt ? (
                    <div className="modal-summary-row">
                      <span className="cell-secondary">Révoquée le</span>
                      <span>{formatDateTime(detailTarget.revokedAt)}</span>
                    </div>
                  ) : null}
                  {detailTarget.revocationReason ? (
                    <div style={{ marginTop: 4 }}>
                      <p className="cell-secondary">Motif de révocation</p>
                      <p style={{ marginTop: 2 }}>{detailTarget.revocationReason}</p>
                    </div>
                  ) : null}
                </div>

                <div className="modal-actions">
                  <Link
                    href={`/rooms/${encodeURIComponent(detailTarget.roomId)}`}
                    className="btn btn-secondary"
                    onClick={() => closeDetail()}
                  >
                    Voir la salle
                  </Link>
                  {currentUser &&
                  resolveEffectiveDisplayStatus(detailTarget, now) === "CONFIRMED" &&
                  canCancelReservation(detailTarget, currentUser.id, now) ? (
                    <button
                      type="button"
                      className="btn btn-danger-outline"
                      onClick={() => {
                        const target = detailTarget;
                        closeDetail();
                        setCancelTarget(target);
                      }}
                    >
                      Annuler cette réservation
                    </button>
                  ) : null}
                  <button
                    type="button"
                    className="btn btn-primary"
                    onClick={() => closeDetail()}
                  >
                    Fermer
                  </button>
                </div>
              </>
            ) : null}
          </ModalDialog>

          <ModalDialog
            open={cancelTarget !== null}
            title="Confirmer l'annulation"
            description="Cette action marque la réservation comme annulée et libère immédiatement la salle. Elle est irréversible."
            closeDisabled={cancelling}
            onClose={() => {
              if (!cancelling) {
                setCancelTarget(null);
              }
            }}
          >
            {cancelTarget ? (
              <>
                <div className="modal-summary-box">
                  <div className="modal-summary-row">
                    <span className="cell-secondary">Salle</span>
                    <strong>
                      {cancelTarget.roomCode} · {cancelTarget.roomName}
                    </strong>
                  </div>
                  <div className="modal-summary-row">
                    <span className="cell-secondary">Bâtiment</span>
                    <span>Bâtiment {cancelTarget.roomBuilding}</span>
                  </div>
                  <div className="modal-summary-row">
                    <span className="cell-secondary">Début</span>
                    <strong>{formatDateTime(cancelTarget.startAt)}</strong>
                  </div>
                  <div className="modal-summary-row">
                    <span className="cell-secondary">Fin (+168 h)</span>
                    <strong>
                      {formatDateTime(
                        resolveReservationEndAt(cancelTarget.startAt, cancelTarget.endAt)
                      )}
                    </strong>
                  </div>
                </div>

                <div className="modal-actions">
                  <button
                    type="button"
                    className="btn btn-secondary"
                    disabled={cancelling}
                    onClick={() => setCancelTarget(null)}
                  >
                    Conserver
                  </button>
                  <button
                    type="button"
                    className="btn btn-danger-solid"
                    disabled={cancelling}
                    aria-busy={cancelling}
                    onClick={() => void handleConfirmCancel()}
                    data-testid="confirm-cancel-btn"
                  >
                    {cancelling ? "Annulation en cours…" : "Confirmer l'annulation"}
                  </button>
                </div>
              </>
            ) : null}
          </ModalDialog>
        </>
      )}
    </AppShell>
  );
}

export default function MyReservationsPage() {
  return (
    <Suspense fallback={<LoadingPageSkeleton label="Chargement de tes réservations…" />}>
      <MyReservationsContent />
    </Suspense>
  );
}
