"use client";

import React, { Suspense, useEffect, useId, useMemo, useState } from "react";
import { useSearchParams } from "next/navigation";
import { Ban, CheckCircle2, Eye } from "lucide-react";
import { AppShell } from "@/components/AppShell";
import { ModalDialog } from "@/components/ModalDialog";
import { ApiUnavailableState, EmptyState, LoadingPageSkeleton } from "@/components/StateView";
import { ReservationStatusBadge } from "@/components/StatusBadge";
import { useSmartCampus } from "@/context/SmartCampusContext";
import { ApiBoundaryError } from "@/lib/api-boundary";
import {
  canCancelReservation,
  formatDateTime,
  formatShortDate,
  formatTime,
  resolveReservationEndAt,
} from "@/lib/format";
import type { ReservationDisplayStatus, ReservationResponse } from "@/types/contracts";

type StatusFilter = "ALL" | ReservationDisplayStatus;

function MyReservationsContent() {
  const searchParams = useSearchParams();
  const { appMode, currentUser, myReservations, now, cancelMyReservation } = useSmartCampus();

  const [statusFilter, setStatusFilter] = useState<StatusFilter>("ALL");
  const [detailTarget, setDetailTarget] = useState<ReservationResponse | null>(null);
  const [cancelTarget, setCancelTarget] = useState<ReservationResponse | null>(null);
  const [feedback, setFeedback] = useState<{ type: "success" | "error"; text: string } | null>(
    null
  );

  const filterSelectId = useId();

  useEffect(() => {
    if (appMode !== "demo") {
      return;
    }
    const selectedId = searchParams.get("selected");
    if (!selectedId) {
      return;
    }
    const found = myReservations.find((item) => item.id === selectedId);
    if (found) {
      setDetailTarget(found);
    }
  }, [appMode, searchParams, myReservations]);

  const filteredReservations = useMemo(() => {
    if (statusFilter === "ALL") {
      return myReservations;
    }
    return myReservations.filter((item) => item.displayStatus === statusFilter);
  }, [myReservations, statusFilter]);

  const handleConfirmCancel = () => {
    if (!cancelTarget) {
      return;
    }
    try {
      const updated = cancelMyReservation(cancelTarget.id);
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
  };

  return (
    <AppShell pageTitle="Mes réservations">
      <div className="page-header">
        <h1 className="page-title">Mes réservations</h1>
        <p className="page-subtitle">
          Suis tes créneaux personnels de 168 heures, consulte leurs détails ou annule une
          réservation confirmée encore active.
        </p>
      </div>

      {appMode === "api" ? (
        <ApiUnavailableState
          title="Réservations personnelles indisponibles en mode API"
          description="Le chargement de tes réservations et l'annulation côté Spring Boot (SC-112) seront branchés dans une mission ultérieure. Aucune donnée de démonstration n'est affichée."
          endpointHint="GET /api/reservations/me · PATCH /api/reservations/{id}/cancel"
        />
      ) : (
        <>
          {feedback ? (
            <div
              className={`alert ${feedback.type === "success" ? "alert-success" : "alert-error"}`}
              role={feedback.type === "error" ? "alert" : "status"}
              aria-live="polite"
            >
              <CheckCircle2
                size={18}
                aria-hidden="true"
                style={{ flexShrink: 0, marginTop: 1 }}
              />
              <span>{feedback.text}</span>
            </div>
          ) : null}

          <section className="card" aria-label="Liste de mes réservations">
            <div className="toolbar">
              <div style={{ fontWeight: 600, fontSize: 14, color: "var(--sc-ink)" }}>
                {filteredReservations.length} réservation
                {filteredReservations.length > 1 ? "s" : ""}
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
                  onChange={(event) => setStatusFilter(event.target.value as StatusFilter)}
                  aria-label="Filtrer par statut"
                >
                  <option value="ALL">Tous les statuts</option>
                  <option value="CONFIRMED">Confirmée</option>
                  <option value="COMPLETED">Terminée</option>
                  <option value="CANCELLED">Annulée</option>
                  <option value="REVOKED">Révoquée</option>
                </select>
              </div>
            </div>

            {filteredReservations.length === 0 ? (
              <EmptyState
                title="Aucune réservation à afficher"
                description={
                  statusFilter === "ALL"
                    ? "Tu n'as encore aucune réservation enregistrée pour ce profil."
                    : "Aucune réservation ne correspond au statut sélectionné."
                }
                actionLabel={
                  statusFilter === "ALL" ? "Trouver une salle" : "Afficher tous les statuts"
                }
                actionHref={statusFilter === "ALL" ? "/rooms" : undefined}
                onAction={statusFilter === "ALL" ? undefined : () => setStatusFilter("ALL")}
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
                        const cancellable =
                          currentUser !== null &&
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
                            </td>
                            <td className="cell-nowrap">
                              <p className="cell-primary">
                                {formatShortDate(reservation.startAt)}
                              </p>
                              <p className="cell-secondary">{formatTime(reservation.startAt)}</p>
                            </td>
                            <td className="cell-nowrap">
                              <p className="cell-primary">{formatShortDate(resolvedEnd)}</p>
                              <p className="cell-secondary">{formatTime(resolvedEnd)}</p>
                            </td>
                            <td>
                              <ReservationStatusBadge status={reservation.displayStatus} />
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
                                  onClick={() => setDetailTarget(reservation)}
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
                    const cancellable =
                      currentUser !== null &&
                      canCancelReservation(reservation, currentUser.id, now);
                    return (
                      <article key={reservation.id} className="mobile-record-card">
                        <div className="mobile-record-head">
                          <div style={{ minWidth: 0 }}>
                            <p className="cell-primary">
                              {reservation.roomCode} · {reservation.roomName}
                            </p>
                            <p className="cell-secondary">Bâtiment {reservation.roomBuilding}</p>
                          </div>
                          <ReservationStatusBadge status={reservation.displayStatus} />
                        </div>

                        <div className="mobile-record-meta">
                          <div>
                            <p className="timeline-label">Début</p>
                            <p className="cell-primary">{formatDateTime(reservation.startAt)}</p>
                          </div>
                          <div>
                            <p className="timeline-label">Fin (168 h)</p>
                            <p className="cell-primary">{formatDateTime(resolvedEnd)}</p>
                          </div>
                        </div>

                        <div className="mobile-record-actions">
                          <button
                            type="button"
                            className="btn btn-secondary btn-sm"
                            onClick={() => setDetailTarget(reservation)}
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
                  <span>
                    {filteredReservations.length} réservation
                    {filteredReservations.length > 1 ? "s" : ""} affichée
                    {filteredReservations.length > 1 ? "s" : ""}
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
            onClose={() => setDetailTarget(null)}
          >
            {detailTarget ? (
              <>
                <div className="modal-summary-box">
                  <div className="modal-summary-row">
                    <span className="cell-secondary">Statut</span>
                    <ReservationStatusBadge status={detailTarget.displayStatus} />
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
                  {currentUser && canCancelReservation(detailTarget, currentUser.id, now) ? (
                    <button
                      type="button"
                      className="btn btn-danger-outline"
                      onClick={() => {
                        const target = detailTarget;
                        setDetailTarget(null);
                        setCancelTarget(target);
                      }}
                    >
                      Annuler cette réservation
                    </button>
                  ) : null}
                  <button
                    type="button"
                    className="btn btn-primary"
                    onClick={() => setDetailTarget(null)}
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
            description="Cette action marque la réservation comme annulée. Elle ne pourra plus être rétablie."
            onClose={() => setCancelTarget(null)}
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
                    onClick={() => setCancelTarget(null)}
                  >
                    Conserver
                  </button>
                  <button
                    type="button"
                    className="btn btn-danger-solid"
                    onClick={handleConfirmCancel}
                  >
                    Confirmer l&apos;annulation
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
