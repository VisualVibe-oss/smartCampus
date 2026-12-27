"use client";

import React, { useCallback, useEffect, useId, useMemo, useState } from "react";
import {
  Ban,
  CalendarDays,
  CheckCircle2,
  DoorOpen,
  Pencil,
  Power,
  RotateCcw,
  Search,
  ShieldCheck,
} from "lucide-react";
import { AppShell } from "@/components/AppShell";
import { ModalDialog } from "@/components/ModalDialog";
import {
  AccessDeniedState,
  ApiUnavailableState,
  EmptyState,
  ErrorState,
} from "@/components/StateView";
import { ReservationStatusBadge, RoomActiveBadge } from "@/components/StatusBadge";
import { useSmartCampus } from "@/context/SmartCampusContext";
import { ApiBoundaryError, type AdminAccessCheckResult } from "@/lib/api-boundary";
import {
  canRevokeReservation,
  formatDateTime,
  formatShortDate,
  formatTime,
  getRoleLabel,
  resolveReservationEndAt,
} from "@/lib/format";
import { validateRoomEdit, type RoomEditValidationErrors } from "@/lib/validation";
import type {
  AdminReservationResponse,
  ReservationDisplayStatus,
  RoomResponse,
} from "@/types/contracts";

type AdminTab = "reservations" | "rooms";
type ReservationStatusFilter = "ALL" | ReservationDisplayStatus;
type RoomActiveFilter = "ALL" | "ACTIVE" | "INACTIVE";

type ApiAdminGuardState =
  | { status: "idle" | "checking" }
  | { status: "authorized"; result: AdminAccessCheckResult }
  | { status: "forbidden"; message: string }
  | { status: "error"; message: string };

export default function AdminDashboardPage() {
  const {
    appMode,
    currentUser,
    now,
    equipments,
    adminReservations,
    adminRooms,
    verifyAdminAccess,
    revokeAdminReservation,
    patchAdminRoom,
  } = useSmartCampus();

  const [apiGuard, setApiGuard] = useState<ApiAdminGuardState>({ status: "idle" });
  const [activeTab, setActiveTab] = useState<AdminTab>("reservations");
  const [feedback, setFeedback] = useState<{ type: "success" | "error"; text: string } | null>(
    null
  );

  // Filtres onglet Réservations (mode démo)
  const [resSearch, setResSearch] = useState("");
  const [resStatus, setResStatus] = useState<ReservationStatusFilter>("ALL");

  // Filtres onglet Salles (mode démo)
  const [roomSearch, setRoomSearch] = useState("");
  const [roomActiveFilter, setRoomActiveFilter] = useState<RoomActiveFilter>("ALL");

  // Modales (mode démo)
  const [revokeTarget, setRevokeTarget] = useState<AdminReservationResponse | null>(null);
  const [revokeReason, setRevokeReason] = useState("");
  const [editTarget, setEditTarget] = useState<RoomResponse | null>(null);
  const [editCode, setEditCode] = useState("");
  const [editName, setEditName] = useState("");
  const [editBuilding, setEditBuilding] = useState("");
  const [editCapacity, setEditCapacity] = useState("");
  const [editEquipmentIds, setEditEquipmentIds] = useState<string[]>([]);
  const [editErrors, setEditErrors] = useState<RoomEditValidationErrors>({});
  const [toggleRoomTarget, setToggleRoomTarget] = useState<RoomResponse | null>(null);

  const resSearchId = useId();
  const resStatusId = useId();
  const roomSearchId = useId();
  const roomActiveId = useId();
  const revokeReasonId = useId();

  const runServerAdminCheck = useCallback(async () => {
    if (appMode !== "api" || !currentUser) {
      return;
    }
    setApiGuard({ status: "checking" });
    try {
      const result = await verifyAdminAccess();
      setApiGuard({ status: "authorized", result });
    } catch (error) {
      if (error instanceof ApiBoundaryError) {
        if (error.status === 403 || error.code === "FORBIDDEN") {
          setApiGuard({ status: "forbidden", message: error.message });
          return;
        }
        if (error.status === 401 || error.code === "SESSION_EXPIRED") {
          // La session est déjà invalidée et AppShell redirige vers /login?reason=expired.
          return;
        }
        setApiGuard({ status: "error", message: error.message });
        return;
      }
      setApiGuard({
        status: "error",
        message: "Impossible de vérifier les droits d'administration auprès du serveur.",
      });
    }
  }, [appMode, currentUser, verifyAdminAccess]);

  useEffect(() => {
    if (appMode !== "api" || !currentUser) {
      return;
    }
    void runServerAdminCheck();
  }, [appMode, currentUser, runServerAdminCheck]);

  const filteredReservations = useMemo(() => {
    const q = resSearch.trim().toLowerCase();
    return adminReservations.filter((item) => {
      if (resStatus !== "ALL" && item.displayStatus !== resStatus) {
        return false;
      }
      if (q) {
        const matches =
          item.userFullName.toLowerCase().includes(q) ||
          item.userEmail.toLowerCase().includes(q) ||
          item.roomCode.toLowerCase().includes(q) ||
          item.roomName.toLowerCase().includes(q) ||
          item.roomBuilding.toLowerCase().includes(q);
        if (!matches) {
          return false;
        }
      }
      return true;
    });
  }, [adminReservations, resSearch, resStatus]);

  const filteredRooms = useMemo(() => {
    const q = roomSearch.trim().toLowerCase();
    return adminRooms.filter((room) => {
      if (roomActiveFilter === "ACTIVE" && !room.active) {
        return false;
      }
      if (roomActiveFilter === "INACTIVE" && room.active) {
        return false;
      }
      if (q) {
        const matches =
          room.code.toLowerCase().includes(q) ||
          room.name.toLowerCase().includes(q) ||
          room.building.toLowerCase().includes(q);
        if (!matches) {
          return false;
        }
      }
      return true;
    });
  }, [adminRooms, roomSearch, roomActiveFilter]);

  const openEditRoom = (room: RoomResponse) => {
    setEditTarget(room);
    setEditCode(room.code);
    setEditName(room.name);
    setEditBuilding(room.building);
    setEditCapacity(String(room.capacity));
    setEditEquipmentIds([...room.equipmentIds]);
    setEditErrors({});
  };

  const handleConfirmRevoke = () => {
    if (!revokeTarget) {
      return;
    }
    try {
      const updated = revokeAdminReservation(revokeTarget.id, {
        reason: revokeReason.trim() || undefined,
      });
      setRevokeTarget(null);
      setRevokeReason("");
      setFeedback({
        type: "success",
        text: `La réservation de ${updated.userFullName} pour la salle ${updated.roomCode} a été révoquée.`,
      });
    } catch (error) {
      setFeedback({
        type: "error",
        text:
          error instanceof ApiBoundaryError
            ? error.message
            : "Impossible de révoquer cette réservation.",
      });
      setRevokeTarget(null);
    }
  };

  const handleSubmitRoomEdit = (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!editTarget) {
      return;
    }
    const parsedCapacity = Number(editCapacity);
    const errors = validateRoomEdit(
      {
        code: editCode,
        name: editName,
        building: editBuilding,
        capacity: Number.isInteger(parsedCapacity) ? parsedCapacity : NaN,
      },
      adminRooms,
      editTarget.id
    );
    setEditErrors(errors);
    if (Object.values(errors).some(Boolean)) {
      return;
    }

    try {
      const updated = patchAdminRoom(editTarget.id, {
        code: editCode.trim(),
        name: editName.trim(),
        building: editBuilding.trim(),
        capacity: parsedCapacity,
        equipmentIds: editEquipmentIds,
      });
      setEditTarget(null);
      setFeedback({
        type: "success",
        text: `La salle ${updated.code} (${updated.name}) a été mise à jour.`,
      });
    } catch (error) {
      setFeedback({
        type: "error",
        text:
          error instanceof ApiBoundaryError
            ? error.message
            : "Impossible de mettre à jour cette salle.",
      });
    }
  };

  const handleConfirmToggleRoom = () => {
    if (!toggleRoomTarget) {
      return;
    }
    const nextActive = !toggleRoomTarget.active;
    try {
      const updated = patchAdminRoom(toggleRoomTarget.id, { active: nextActive });
      setToggleRoomTarget(null);
      setFeedback({
        type: "success",
        text: nextActive
          ? `La salle ${updated.code} a été réactivée et réapparaît dans le catalogue public.`
          : `La salle ${updated.code} a été désactivée et retirée du catalogue public.`,
      });
    } catch (error) {
      setFeedback({
        type: "error",
        text:
          error instanceof ApiBoundaryError
            ? error.message
            : "Impossible de modifier le statut de cette salle.",
      });
      setToggleRoomTarget(null);
    }
  };

  const handleTabKeyDown = (event: React.KeyboardEvent<HTMLButtonElement>, current: AdminTab) => {
    if (event.key === "ArrowRight" || event.key === "ArrowLeft") {
      event.preventDefault();
      setActiveTab(current === "reservations" ? "rooms" : "reservations");
    }
  };

  return (
    <AppShell pageTitle="Administration" requireAdmin={appMode === "demo"}>
      {appMode === "api" ? (
        apiGuard.status === "idle" || apiGuard.status === "checking" ? (
          <section className="card card-pad" role="status" aria-live="polite">
            <p style={{ fontWeight: 600, fontSize: 15 }}>
              Vérification des droits d&apos;administration auprès du serveur Spring Boot…
            </p>
            <div style={{ marginTop: 14, display: "flex", flexDirection: "column", gap: 10 }}>
              <div className="skeleton-line" style={{ width: "65%" }} />
              <div className="skeleton-line" style={{ width: "90%" }} />
            </div>
          </section>
        ) : apiGuard.status === "forbidden" ? (
          <AccessDeniedState
            roleLabel={currentUser ? getRoleLabel(currentUser.role) : "Membre"}
            serverMessage={apiGuard.message}
          />
        ) : apiGuard.status === "error" ? (
          <ErrorState
            title="Vérification des droits impossible"
            description={apiGuard.message}
            onRetry={() => void runServerAdminCheck()}
          />
        ) : apiGuard.status === "authorized" ? (
          <>
            <div className="page-header">
              <div className="card-header-row">
                <h1 className="page-title">Gestion du campus</h1>
                <span className="badge badge-confirmed" data-testid="admin-server-verified">
                  <ShieldCheck size={14} aria-hidden="true" />
                  <span>
                    Accès ADMIN confirmé par le serveur (HTTP {apiGuard.result.status})
                  </span>
                </span>
              </div>
              <p className="page-subtitle">
                Autorisation validée par Spring Boot sur <code>{apiGuard.result.endpoint}</code>.
              </p>
            </div>

            <ApiUnavailableState
              title="Tableaux d'administration métier à raccorder"
              description="Le contrôle d'accès administrateur est actif côté serveur. Le chargement complet des réservations (SC-127), la révocation et l'édition des salles seront raccordés dans la prochaine mission sans afficher de données fictives."
              endpointHint="GET /api/admin/reservations · PATCH /api/admin/reservations/{id}/revoke · PATCH /api/admin/rooms/{id}"
            />
          </>
        ) : null
      ) : (
        <>
          <div className="page-header">
            <h1 className="page-title">Gestion du campus</h1>
            <p className="page-subtitle">
              Consulte les réservations de tous les membres et gère les salles du campus.
            </p>
          </div>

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

          <div className="tabs-bar" role="tablist" aria-label="Sections d'administration">
            <button
              type="button"
              id="tab-admin-reservations"
              role="tab"
              aria-selected={activeTab === "reservations"}
              aria-controls="panel-admin-reservations"
              className="tab-btn"
              onClick={() => setActiveTab("reservations")}
              onKeyDown={(event) => handleTabKeyDown(event, "reservations")}
            >
              <CalendarDays size={16} aria-hidden="true" />
              <span>Réservations</span>
            </button>

            <button
              type="button"
              id="tab-admin-rooms"
              role="tab"
              aria-selected={activeTab === "rooms"}
              aria-controls="panel-admin-rooms"
              className="tab-btn"
              onClick={() => setActiveTab("rooms")}
              onKeyDown={(event) => handleTabKeyDown(event, "rooms")}
            >
              <DoorOpen size={16} aria-hidden="true" />
              <span>Salles</span>
            </button>
          </div>

          {activeTab === "reservations" ? (
            <section
              id="panel-admin-reservations"
              role="tabpanel"
              aria-labelledby="tab-admin-reservations"
              className="card"
            >
              <div className="toolbar">
                <div className="toolbar-search">
                  <label htmlFor={resSearchId} className="sr-only">
                    Rechercher un titulaire ou une salle
                  </label>
                  <div className="input-wrap">
                    <span className="input-icon" aria-hidden="true">
                      <Search size={16} />
                    </span>
                    <input
                      id={resSearchId}
                      type="search"
                      className="input has-left-icon"
                      placeholder="Rechercher un titulaire ou une salle"
                      value={resSearch}
                      onChange={(event) => setResSearch(event.target.value)}
                    />
                  </div>
                </div>

                <div className="toolbar-filters">
                  <label htmlFor={resStatusId} className="sr-only">
                    Filtrer par statut de réservation
                  </label>
                  <select
                    id={resStatusId}
                    className="select"
                    style={{ minWidth: 185 }}
                    value={resStatus}
                    onChange={(event) =>
                      setResStatus(event.target.value as ReservationStatusFilter)
                    }
                    aria-label="Filtrer les réservations par statut"
                  >
                    <option value="ALL">Tous les statuts</option>
                    <option value="CONFIRMED">Confirmée</option>
                    <option value="COMPLETED">Terminée</option>
                    <option value="CANCELLED">Annulée</option>
                    <option value="REVOKED">Révoquée</option>
                  </select>
                  {resSearch || resStatus !== "ALL" ? (
                    <button
                      type="button"
                      className="btn btn-ghost btn-sm"
                      onClick={() => {
                        setResSearch("");
                        setResStatus("ALL");
                      }}
                    >
                      <RotateCcw size={14} aria-hidden="true" />
                      <span>Réinitialiser</span>
                    </button>
                  ) : null}
                </div>
              </div>

              {filteredReservations.length === 0 ? (
                <EmptyState
                  title="Aucune réservation trouvée"
                  description="Essaie un autre terme de recherche ou réinitialise le filtre de statut."
                  actionLabel="Réinitialiser les filtres"
                  onAction={() => {
                    setResSearch("");
                    setResStatus("ALL");
                  }}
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
                          <th scope="col">Fin</th>
                          <th scope="col">Statut</th>
                          <th scope="col">Action</th>
                        </tr>
                      </thead>
                      <tbody>
                        {filteredReservations.map((reservation) => {
                          const resolvedEnd = resolveReservationEndAt(
                            reservation.startAt,
                            reservation.endAt
                          );
                          const revocable =
                            currentUser !== null &&
                            canRevokeReservation(reservation, currentUser.role, now);

                          return (
                            <tr
                              key={reservation.id}
                              data-testid={`admin-res-row-${reservation.id}`}
                            >
                              <td>
                                <p className="cell-primary">{reservation.userFullName}</p>
                                <p className="cell-secondary">{reservation.userEmail}</p>
                              </td>
                              <td>
                                <p className="cell-primary">{reservation.roomCode}</p>
                                <p className="cell-secondary">{reservation.roomName}</p>
                              </td>
                              <td className="cell-nowrap">
                                <p className="cell-primary">
                                  {formatShortDate(reservation.startAt)}
                                </p>
                                <p className="cell-secondary">
                                  {formatTime(reservation.startAt)}
                                </p>
                              </td>
                              <td className="cell-nowrap">
                                <p className="cell-primary">{formatShortDate(resolvedEnd)}</p>
                                <p className="cell-secondary">{formatTime(resolvedEnd)}</p>
                              </td>
                              <td>
                                <ReservationStatusBadge status={reservation.displayStatus} />
                              </td>
                              <td>
                                {revocable ? (
                                  <button
                                    type="button"
                                    className="btn btn-danger-outline btn-sm"
                                    onClick={() => {
                                      setRevokeTarget(reservation);
                                      setRevokeReason("");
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
                    {filteredReservations.map((reservation) => {
                      const resolvedEnd = resolveReservationEndAt(
                        reservation.startAt,
                        reservation.endAt
                      );
                      const revocable =
                        currentUser !== null &&
                        canRevokeReservation(reservation, currentUser.role, now);

                      return (
                        <article key={reservation.id} className="mobile-record-card">
                          <div className="mobile-record-head">
                            <div style={{ minWidth: 0 }}>
                              <p className="cell-primary">{reservation.userFullName}</p>
                              <p className="cell-secondary">{reservation.userEmail}</p>
                            </div>
                            <ReservationStatusBadge status={reservation.displayStatus} />
                          </div>

                          <div>
                            <p className="timeline-label">Salle</p>
                            <p className="cell-primary">
                              {reservation.roomCode} · {reservation.roomName}
                            </p>
                          </div>

                          <div className="mobile-record-meta">
                            <div>
                              <p className="timeline-label">Début</p>
                              <p className="cell-primary">
                                {formatDateTime(reservation.startAt)}
                              </p>
                            </div>
                            <div>
                              <p className="timeline-label">Fin (168 h)</p>
                              <p className="cell-primary">{formatDateTime(resolvedEnd)}</p>
                            </div>
                          </div>

                          {revocable ? (
                            <div className="mobile-record-actions">
                              <button
                                type="button"
                                className="btn btn-danger-outline btn-sm"
                                onClick={() => {
                                  setRevokeTarget(reservation);
                                  setRevokeReason("");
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

                  <div className="table-footer">
                    <span>
                      {filteredReservations.length} réservation
                      {filteredReservations.length > 1 ? "s" : ""}
                    </span>
                    <span>Page 1 sur 1</span>
                  </div>
                </>
              )}
            </section>
          ) : (
            <section
              id="panel-admin-rooms"
              role="tabpanel"
              aria-labelledby="tab-admin-rooms"
              className="card"
            >
              <div className="toolbar">
                <div className="toolbar-search">
                  <label htmlFor={roomSearchId} className="sr-only">
                    Rechercher une salle ou un bâtiment
                  </label>
                  <div className="input-wrap">
                    <span className="input-icon" aria-hidden="true">
                      <Search size={16} />
                    </span>
                    <input
                      id={roomSearchId}
                      type="search"
                      className="input has-left-icon"
                      placeholder="Rechercher un code, un nom ou un bâtiment"
                      value={roomSearch}
                      onChange={(event) => setRoomSearch(event.target.value)}
                    />
                  </div>
                </div>

                <div className="toolbar-filters">
                  <label htmlFor={roomActiveId} className="sr-only">
                    Filtrer par état d&apos;activation
                  </label>
                  <select
                    id={roomActiveId}
                    className="select"
                    style={{ minWidth: 180 }}
                    value={roomActiveFilter}
                    onChange={(event) =>
                      setRoomActiveFilter(event.target.value as RoomActiveFilter)
                    }
                    aria-label="Filtrer les salles par statut"
                  >
                    <option value="ALL">Toutes les salles</option>
                    <option value="ACTIVE">Actives uniquement</option>
                    <option value="INACTIVE">Désactivées uniquement</option>
                  </select>
                  {roomSearch || roomActiveFilter !== "ALL" ? (
                    <button
                      type="button"
                      className="btn btn-ghost btn-sm"
                      onClick={() => {
                        setRoomSearch("");
                        setRoomActiveFilter("ALL");
                      }}
                    >
                      <RotateCcw size={14} aria-hidden="true" />
                      <span>Réinitialiser</span>
                    </button>
                  ) : null}
                </div>
              </div>

              {filteredRooms.length === 0 ? (
                <EmptyState
                  title="Aucune salle trouvée"
                  description="Aucune salle ne correspond aux filtres en cours."
                  actionLabel="Réinitialiser les filtres"
                  onAction={() => {
                    setRoomSearch("");
                    setRoomActiveFilter("ALL");
                  }}
                />
              ) : (
                <>
                  <div className="data-table-wrap">
                    <table className="data-table">
                      <thead>
                        <tr>
                          <th scope="col">Salle</th>
                          <th scope="col">Bâtiment</th>
                          <th scope="col">Capacité</th>
                          <th scope="col">Statut</th>
                          <th scope="col">Actions</th>
                        </tr>
                      </thead>
                      <tbody>
                        {filteredRooms.map((room) => (
                          <tr key={room.id} data-testid={`admin-room-row-${room.id}`}>
                            <td>
                              <p className="cell-primary">{room.code}</p>
                              <p className="cell-secondary">{room.name}</p>
                            </td>
                            <td>{room.building}</td>
                            <td>{room.capacity} places</td>
                            <td>
                              <RoomActiveBadge active={room.active} />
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
                                  onClick={() => openEditRoom(room)}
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
                              </div>
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>

                  <div className="mobile-cards-list">
                    {filteredRooms.map((room) => (
                      <article key={room.id} className="mobile-record-card">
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

                        <div className="mobile-record-actions">
                          <button
                            type="button"
                            className="btn btn-secondary btn-sm"
                            onClick={() => openEditRoom(room)}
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
                        </div>
                      </article>
                    ))}
                  </div>

                  <div className="table-footer">
                    <span>
                      {filteredRooms.length} salle{filteredRooms.length > 1 ? "s" : ""}
                    </span>
                    <span>Page 1 sur 1</span>
                  </div>
                </>
              )}
            </section>
          )}

          {/* Modale de révocation de réservation */}
          <ModalDialog
            open={revokeTarget !== null}
            title="Confirmer la révocation"
            description="Vérifie la salle, le titulaire et les dates avant de révoquer cette réservation."
            onClose={() => setRevokeTarget(null)}
          >
            {revokeTarget ? (
              <>
                <div className="modal-summary-box">
                  <div className="modal-summary-row">
                    <span className="cell-secondary">Salle</span>
                    <strong>
                      {revokeTarget.roomCode} · {revokeTarget.roomName}
                    </strong>
                  </div>
                  <div className="modal-summary-row">
                    <span className="cell-secondary">Titulaire</span>
                    <strong>
                      {revokeTarget.userFullName} ({revokeTarget.userEmail})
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
                    rows={3}
                    maxLength={1000}
                    className="textarea"
                    placeholder="Ex. Maintenance imprévue ou réaffectation prioritaire"
                    value={revokeReason}
                    onChange={(event) => setRevokeReason(event.target.value)}
                  />
                </div>

                <div className="modal-actions">
                  <button
                    type="button"
                    className="btn btn-secondary"
                    onClick={() => setRevokeTarget(null)}
                  >
                    Annuler
                  </button>
                  <button
                    type="button"
                    className="btn btn-danger-solid"
                    onClick={handleConfirmRevoke}
                  >
                    Confirmer la révocation
                  </button>
                </div>
              </>
            ) : null}
          </ModalDialog>

          {/* Modale d'édition de salle */}
          <ModalDialog
            open={editTarget !== null}
            title={editTarget ? `Modifier la salle ${editTarget.code}` : "Modifier une salle"}
            description="Met à jour les caractéristiques locales de cette salle (contrat PATCH /api/admin/rooms/{id})."
            onClose={() => setEditTarget(null)}
          >
            {editTarget ? (
              <form
                onSubmit={handleSubmitRoomEdit}
                style={{ display: "flex", flexDirection: "column", gap: 14 }}
                noValidate
              >
                <div className="field">
                  <label htmlFor="edit-room-code" className="field-label">
                    Code
                  </label>
                  <input
                    id="edit-room-code"
                    type="text"
                    className="input"
                    value={editCode}
                    aria-invalid={Boolean(editErrors.code)}
                    onChange={(event) => setEditCode(event.target.value)}
                  />
                  {editErrors.code ? <p className="field-error">{editErrors.code}</p> : null}
                </div>

                <div className="field">
                  <label htmlFor="edit-room-name" className="field-label">
                    Nom de la salle
                  </label>
                  <input
                    id="edit-room-name"
                    type="text"
                    className="input"
                    value={editName}
                    aria-invalid={Boolean(editErrors.name)}
                    onChange={(event) => setEditName(event.target.value)}
                  />
                  {editErrors.name ? <p className="field-error">{editErrors.name}</p> : null}
                </div>

                <div className="dashboard-grid-2">
                  <div className="field">
                    <label htmlFor="edit-room-building" className="field-label">
                      Bâtiment
                    </label>
                    <input
                      id="edit-room-building"
                      type="text"
                      className="input"
                      value={editBuilding}
                      aria-invalid={Boolean(editErrors.building)}
                      onChange={(event) => setEditBuilding(event.target.value)}
                    />
                    {editErrors.building ? (
                      <p className="field-error">{editErrors.building}</p>
                    ) : null}
                  </div>

                  <div className="field">
                    <label htmlFor="edit-room-capacity" className="field-label">
                      Capacité
                    </label>
                    <input
                      id="edit-room-capacity"
                      type="number"
                      min={1}
                      step={1}
                      className="input"
                      value={editCapacity}
                      aria-invalid={Boolean(editErrors.capacity)}
                      onChange={(event) => setEditCapacity(event.target.value)}
                    />
                    {editErrors.capacity ? (
                      <p className="field-error">{editErrors.capacity}</p>
                    ) : null}
                  </div>
                </div>

                <fieldset style={{ border: "none", padding: 0, margin: 0 }}>
                  <legend className="field-label" style={{ marginBottom: 8 }}>
                    Équipements
                  </legend>
                  <div className="checkbox-grid">
                    {equipments.map((eq) => {
                      const checked = editEquipmentIds.includes(eq.id);
                      return (
                        <label key={eq.id} className="checkbox-item">
                          <input
                            type="checkbox"
                            checked={checked}
                            onChange={(event) => {
                              if (event.target.checked) {
                                setEditEquipmentIds((prev) => [...prev, eq.id]);
                              } else {
                                setEditEquipmentIds((prev) =>
                                  prev.filter((item) => item !== eq.id)
                                );
                              }
                            }}
                          />
                          <span>{eq.name}</span>
                        </label>
                      );
                    })}
                  </div>
                </fieldset>

                <div className="modal-actions">
                  <button
                    type="button"
                    className="btn btn-secondary"
                    onClick={() => setEditTarget(null)}
                  >
                    Annuler
                  </button>
                  <button type="submit" className="btn btn-primary">
                    Enregistrer les modifications
                  </button>
                </div>
              </form>
            ) : null}
          </ModalDialog>

          {/* Modale de désactivation / réactivation de salle */}
          <ModalDialog
            open={toggleRoomTarget !== null}
            title={
              toggleRoomTarget?.active
                ? "Confirmer la désactivation de la salle"
                : "Confirmer la réactivation de la salle"
            }
            description={
              toggleRoomTarget?.active
                ? "Une salle désactivée disparaît immédiatement du catalogue public et n'accepte plus de nouvelle réservation."
                : "La salle redeviendra visible dans le catalogue public et disponible à la réservation."
            }
            onClose={() => setToggleRoomTarget(null)}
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
                    <strong>{toggleRoomTarget.building}</strong>
                  </div>
                  <div className="modal-summary-row">
                    <span className="cell-secondary">Capacité</span>
                    <strong>{toggleRoomTarget.capacity} places</strong>
                  </div>
                </div>

                <div className="modal-actions">
                  <button
                    type="button"
                    className="btn btn-secondary"
                    onClick={() => setToggleRoomTarget(null)}
                  >
                    Annuler
                  </button>
                  <button
                    type="button"
                    className={
                      toggleRoomTarget.active ? "btn btn-danger-solid" : "btn btn-primary"
                    }
                    onClick={handleConfirmToggleRoom}
                  >
                    {toggleRoomTarget.active
                      ? "Confirmer la désactivation"
                      : "Confirmer la réactivation"}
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
