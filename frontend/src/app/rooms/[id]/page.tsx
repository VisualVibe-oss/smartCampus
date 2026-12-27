"use client";

import React, { Suspense, use, useCallback, useEffect, useId, useMemo, useRef, useState } from "react";
import Link from "next/link";
import { useSearchParams } from "next/navigation";
import {
  AlertCircle,
  ArrowLeft,
  ArrowRight,
  Building2,
  CalendarCheck2,
  CalendarClock,
  CheckCircle2,
  Info,
  Users,
} from "lucide-react";
import { AppShell } from "@/components/AppShell";
import { ModalDialog } from "@/components/ModalDialog";
import {
  AccessDeniedState,
  EmptyState,
  ErrorState,
  LoadingPageSkeleton,
} from "@/components/StateView";
import {
  ReservationStatusBadge,
  RoomActiveBadge,
  RoomAvailabilityBadge,
} from "@/components/StatusBadge";
import { useSmartCampus } from "@/context/SmartCampusContext";
import { ApiBoundaryError } from "@/lib/api-boundary";
import {
  addReservationDuration,
  formatDateTimeInExplicitZone,
  getAvailabilityMeta,
  getRoleLabel,
  RESERVATION_DURATION_HOURS,
} from "@/lib/format";
import {
  buildAvailabilityStartAtIso,
  buildSafeRoomsReturnHref,
  EXPLICIT_TIMEZONE_OPTIONS,
  validateAvailabilityStartInput,
} from "@/lib/rooms-api";
import type {
  ReservationResponse,
  RoomAvailabilityResponse,
  RoomResponse,
} from "@/types/contracts";

function isAbortError(error: unknown): boolean {
  return (
    (error instanceof DOMException && error.name === "AbortError") ||
    (error instanceof Error && error.name === "AbortError")
  );
}

function defaultFutureDateAndTime(baseNow: Date): { date: string; time: string } {
  const pad = (n: number) => String(n).padStart(2, "0");
  const tomorrow = new Date(baseNow.getTime() + 25 * 60 * 60 * 1000);
  tomorrow.setUTCMinutes(0, 0, 0);
  return {
    date: `${tomorrow.getUTCFullYear()}-${pad(tomorrow.getUTCMonth() + 1)}-${pad(
      tomorrow.getUTCDate()
    )}`,
    time: `${pad(tomorrow.getUTCHours())}:00`,
  };
}

function RoomDetailContent({ id }: { id: string }) {
  const searchParams = useSearchParams();
  const {
    appMode,
    currentUser,
    now,
    getRoomById,
    checkRoomAvailability,
    fetchApiRoomDetail,
    fetchApiRoomAvailability,
    createApiReservation,
  } = useSmartCampus();

  const returnHref = useMemo(
    () => buildSafeRoomsReturnHref(searchParams.get("from")),
    [searchParams]
  );

  const defaultValues = useMemo(() => defaultFutureDateAndTime(now), [now]);
  const [dateValue, setDateValue] = useState<string>(defaultValues.date);
  const [timeValue, setTimeValue] = useState<string>(defaultValues.time);
  const [timezoneOffset, setTimezoneOffset] = useState<string>("Z");

  // État fiche salle (mode API)
  const [apiRoom, setApiRoom] = useState<RoomResponse | null>(null);
  const [roomLoading, setRoomLoading] = useState<boolean>(appMode === "api");
  const [roomError, setRoomError] = useState<{
    kind: "not_found" | "forbidden" | "error";
    message: string;
  } | null>(null);

  // État vérification de disponibilité (mode API)
  const [apiAvailability, setApiAvailability] = useState<RoomAvailabilityResponse | null>(null);
  const [availabilityLoading, setAvailabilityLoading] = useState<boolean>(false);
  const [availabilityError, setAvailabilityError] = useState<string | null>(null);

  // État création de réservation (mode API)
  const [bookingConfirmIso, setBookingConfirmIso] = useState<string | null>(null);
  const [bookingSubmitting, setBookingSubmitting] = useState<boolean>(false);
  const [bookingError, setBookingError] = useState<string | null>(null);
  const [createdReservation, setCreatedReservation] = useState<ReservationResponse | null>(null);

  const detailSeqRef = useRef<number>(0);
  const detailAbortRef = useRef<AbortController | null>(null);
  const availabilitySeqRef = useRef<number>(0);
  const availabilityAbortRef = useRef<AbortController | null>(null);
  const bookingSeqRef = useRef<number>(0);
  const bookingAbortRef = useRef<AbortController | null>(null);
  const bookingInFlightRef = useRef<boolean>(false);

  const dateInputId = useId();
  const timeInputId = useId();
  const tzSelectId = useId();

  const cancelPendingDetail = useCallback(() => {
    detailSeqRef.current += 1;
    detailAbortRef.current?.abort();
    detailAbortRef.current = null;
  }, []);

  const cancelPendingAvailability = useCallback(() => {
    availabilitySeqRef.current += 1;
    availabilityAbortRef.current?.abort();
    availabilityAbortRef.current = null;
  }, []);

  const cancelPendingBooking = useCallback(() => {
    bookingSeqRef.current += 1;
    bookingAbortRef.current?.abort();
    bookingAbortRef.current = null;
    bookingInFlightRef.current = false;
  }, []);

  const loadRoomDetail = useCallback(async () => {
    if (appMode !== "api" || !currentUser) {
      return;
    }
    cancelPendingDetail();
    const mySeq = detailSeqRef.current;
    const controller = new AbortController();
    detailAbortRef.current = controller;

    setRoomLoading(true);
    setRoomError(null);
    setApiRoom(null);
    setApiAvailability(null);
    setAvailabilityError(null);
    setBookingError(null);
    setCreatedReservation(null);
    setBookingConfirmIso(null);

    try {
      const detail = await fetchApiRoomDetail(id, controller.signal);
      if (detailSeqRef.current !== mySeq) {
        return;
      }
      detailAbortRef.current = null;
      setApiRoom(detail);
    } catch (error) {
      if (isAbortError(error) || detailSeqRef.current !== mySeq) {
        return;
      }
      detailAbortRef.current = null;
      if (error instanceof ApiBoundaryError) {
        if (error.status === 401 || error.code === "SESSION_EXPIRED") {
          return;
        }
        if (error.status === 404 || error.code === "NOT_FOUND") {
          setRoomError({ kind: "not_found", message: error.message });
          return;
        }
        if (error.status === 403 || error.code === "FORBIDDEN") {
          setRoomError({ kind: "forbidden", message: error.message });
          return;
        }
        setRoomError({ kind: "error", message: error.message });
        return;
      }
      setRoomError({
        kind: "error",
        message: "Impossible de charger les détails de cette salle.",
      });
    } finally {
      if (detailSeqRef.current === mySeq) {
        setRoomLoading(false);
      }
    }
  }, [appMode, currentUser, fetchApiRoomDetail, id, cancelPendingDetail]);

  useEffect(() => {
    if (appMode !== "api" || !currentUser) {
      return;
    }
    void loadRoomDetail();
    return () => {
      cancelPendingDetail();
    };
  }, [appMode, currentUser, loadRoomDetail, cancelPendingDetail]);

  // Efface immédiatement l'ancien résultat de disponibilité ou d'erreur si la salle, la date, l'heure ou le fuseau change
  useEffect(() => {
    cancelPendingAvailability();
    cancelPendingBooking();
    setApiAvailability(null);
    setAvailabilityError(null);
    setAvailabilityLoading(false);
    setBookingError(null);
    setBookingConfirmIso(null);
    setBookingSubmitting(false);
    setCreatedReservation(null);
  }, [id, dateValue, timeValue, timezoneOffset, cancelPendingAvailability, cancelPendingBooking]);

  useEffect(() => {
    return () => {
      cancelPendingDetail();
      cancelPendingAvailability();
      cancelPendingBooking();
    };
  }, [cancelPendingDetail, cancelPendingAvailability, cancelPendingBooking]);

  const room = appMode === "api" ? apiRoom : getRoomById(id) ?? null;

  const slotPreview = useMemo(() => {
    const startIso = buildAvailabilityStartAtIso(dateValue, timeValue, timezoneOffset);
    if (!startIso) {
      return null;
    }
    return {
      startIso,
      endIso: addReservationDuration(startIso),
    };
  }, [dateValue, timeValue, timezoneOffset]);

  // Mode démo : résultat calculé en mémoire (compatibilité UI-01)
  const demoAvailability = useMemo(() => {
    if (appMode !== "demo" || !room) {
      return null;
    }
    const { iso } = validateAvailabilityStartInput(dateValue, timeValue, timezoneOffset, now);
    if (!iso) {
      return null;
    }
    return checkRoomAvailability(room.id, iso);
  }, [appMode, room, dateValue, timeValue, timezoneOffset, now, checkRoomAvailability]);

  const runAvailabilityLookup = useCallback(
    async (roomId: string, startIso: string) => {
      cancelPendingAvailability();
      const controller = new AbortController();
      availabilityAbortRef.current = controller;
      const mySeq = availabilitySeqRef.current;

      setAvailabilityLoading(true);
      setAvailabilityError(null);
      setApiAvailability(null);

      try {
        const result = await fetchApiRoomAvailability(roomId, startIso, controller.signal);
        if (availabilitySeqRef.current !== mySeq) {
          return;
        }
        availabilityAbortRef.current = null;
        setApiAvailability(result);
      } catch (err) {
        if (isAbortError(err) || availabilitySeqRef.current !== mySeq) {
          return;
        }
        availabilityAbortRef.current = null;
        if (err instanceof ApiBoundaryError) {
          if (err.status === 401 || err.code === "SESSION_EXPIRED") {
            return;
          }
          setAvailabilityError(err.message);
          return;
        }
        setAvailabilityError("Impossible de consulter la disponibilité pour le moment.");
      } finally {
        if (availabilitySeqRef.current === mySeq) {
          setAvailabilityLoading(false);
        }
      }
    },
    [cancelPendingAvailability, fetchApiRoomAvailability]
  );

  const handleCheckAvailability = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!room || appMode !== "api") {
      return;
    }

    const checkNow = new Date();
    const { iso, error } = validateAvailabilityStartInput(
      dateValue,
      timeValue,
      timezoneOffset,
      checkNow
    );
    if (error || !iso) {
      cancelPendingAvailability();
      setAvailabilityLoading(false);
      setApiAvailability(null);
      setAvailabilityError(error ?? "Date de début invalide.");
      return;
    }

    setBookingError(null);
    await runAvailabilityLookup(room.id, iso);
  };

  const handleOpenBookingConfirm = () => {
    if (!room || appMode !== "api" || !currentUser || !room.active || !currentUser.active) {
      return;
    }
    if (bookingInFlightRef.current || bookingSubmitting) {
      return;
    }

    const checkNow = new Date();
    const { iso, error } = validateAvailabilityStartInput(
      dateValue,
      timeValue,
      timezoneOffset,
      checkNow
    );
    if (error || !iso) {
      setAvailabilityError(error ?? "Date de début invalide.");
      return;
    }

    setAvailabilityError(null);
    setBookingError(null);
    setBookingConfirmIso(iso);
  };

  const handleConfirmBooking = async () => {
    if (!room || appMode !== "api" || !bookingConfirmIso) {
      return;
    }
    // Verrou synchrone empêchant toute double soumission avant le re-rendu React
    if (bookingInFlightRef.current || bookingSubmitting) {
      return;
    }

    cancelPendingBooking();
    bookingInFlightRef.current = true;
    const controller = new AbortController();
    bookingAbortRef.current = controller;
    const mySeq = bookingSeqRef.current;

    setBookingSubmitting(true);
    setBookingError(null);

    try {
      const created = await createApiReservation(room.id, bookingConfirmIso, controller.signal);
      if (bookingSeqRef.current !== mySeq) {
        return;
      }
      bookingAbortRef.current = null;
      bookingInFlightRef.current = false;
      setBookingSubmitting(false);
      setBookingConfirmIso(null);
      setCreatedReservation(created);

      // Actualise la disponibilité réelle du créneau nouvellement réservé
      void runAvailabilityLookup(room.id, bookingConfirmIso);
    } catch (err) {
      if (isAbortError(err) || bookingSeqRef.current !== mySeq) {
        return;
      }
      bookingAbortRef.current = null;
      bookingInFlightRef.current = false;
      setBookingSubmitting(false);
      setBookingConfirmIso(null);

      if (err instanceof ApiBoundaryError) {
        if (err.status === 401 || err.code === "SESSION_EXPIRED") {
          return;
        }
        setBookingError(err.message);
        if (err.status === 409) {
          // Conflit concurrent (409) : rafraîchit immédiatement l'état de disponibilité du créneau
          void runAvailabilityLookup(room.id, bookingConfirmIso);
        } else if (
          err.status === 400 &&
          err.message.toLowerCase().includes("désactivée")
        ) {
          void loadRoomDetail();
        }
        return;
      }
      setBookingError("Impossible de finaliser la réservation pour le moment. Réessaie.");
    }
  };

  const activeAvailability = appMode === "api" ? apiAvailability : demoAvailability;
  const bookingBlockedByAvailability =
    apiAvailability?.status === "OCCUPIED" || apiAvailability?.status === "UNAVAILABLE";
  const canAttemptBooking =
    appMode === "api" &&
    Boolean(currentUser?.active) &&
    Boolean(room?.active) &&
    !bookingBlockedByAvailability;

  return (
    <AppShell pageTitle="Fiche de salle">
      <div>
        <Link href={returnHref} className="text-link" data-testid="back-to-catalogue">
          <ArrowLeft size={16} aria-hidden="true" />
          <span>Retour au catalogue des salles</span>
        </Link>
      </div>

      {appMode === "api" && roomLoading ? (
        <section className="card card-pad" role="status" aria-busy="true">
          <p style={{ fontWeight: 600 }}>Chargement de la fiche de salle…</p>
          <div style={{ marginTop: 14, display: "flex", flexDirection: "column", gap: 10 }}>
            <div className="skeleton-line" style={{ width: "40%" }} />
            <div className="skeleton-line" style={{ width: "85%" }} />
            <div className="skeleton-line" style={{ width: "65%" }} />
          </div>
        </section>
      ) : appMode === "api" && roomError?.kind === "forbidden" ? (
        <AccessDeniedState
          roleLabel={currentUser ? getRoleLabel(currentUser.role) : "Membre"}
          serverMessage={roomError.message}
        />
      ) : appMode === "api" && roomError?.kind === "error" ? (
        <ErrorState
          title="Chargement de la salle impossible"
          description={roomError.message}
          onRetry={() => void loadRoomDetail()}
        />
      ) : !room || (appMode === "api" && roomError?.kind === "not_found") ? (
        <div className="card">
          <EmptyState
            title="Salle introuvable"
            description="La salle demandée n'existe pas ou n'est plus accessible."
            actionLabel="Revenir au catalogue"
            actionHref={returnHref}
          />
        </div>
      ) : (
        <div className="detail-grid">
          <section
            className="card card-pad"
            style={{ display: "flex", flexDirection: "column", gap: 20 }}
            data-testid="room-detail-card"
          >
            <div className="card-header-row">
              <span className="badge badge-demo">{room.code}</span>
              <RoomActiveBadge active={room.active} />
            </div>

            {!room.active ? (
              <div className="alert alert-error" role="status" data-testid="room-inactive-banner">
                <AlertCircle
                  size={18}
                  aria-hidden="true"
                  style={{ flexShrink: 0, marginTop: 1 }}
                />
                <span>
                  Cette salle est actuellement <strong>désactivée</strong> et n&apos;est plus
                  réservable (statut <code>UNAVAILABLE</code>).
                </span>
              </div>
            ) : null}

            <div>
              <h1 className="page-title" style={{ fontSize: 28 }}>
                {room.name}
              </h1>
              <p className="page-subtitle" style={{ marginTop: 6 }}>
                Bâtiment {room.building}
              </p>
            </div>

            <div className="meta-stats-grid">
              <div className="meta-stat">
                <p className="timeline-label">Code salle</p>
                <p className="timeline-value">{room.code}</p>
              </div>
              <div className="meta-stat">
                <p className="timeline-label">Bâtiment</p>
                <p
                  className="timeline-value"
                  style={{ display: "inline-flex", alignItems: "center", gap: 6 }}
                >
                  <Building2 size={15} aria-hidden="true" />
                  <span>{room.building}</span>
                </p>
              </div>
              <div className="meta-stat">
                <p className="timeline-label">Capacité</p>
                <p
                  className="timeline-value"
                  style={{ display: "inline-flex", alignItems: "center", gap: 6 }}
                >
                  <Users size={15} aria-hidden="true" />
                  <span>{room.capacity} places</span>
                </p>
              </div>
            </div>

            <div>
              <h2 style={{ fontSize: 16, fontWeight: 700, marginBottom: 10 }}>
                Équipements inclus
              </h2>
              <div className="chips-list" data-testid="room-detail-equipments">
                {room.equipments.length > 0 ? (
                  room.equipments.map((eq) => (
                    <span key={eq.id} className="chip">
                      {eq.name}
                    </span>
                  ))
                ) : (
                  <p className="cell-secondary">Aucun équipement déclaré pour cette salle.</p>
                )}
              </div>
            </div>
          </section>

          <section
            className="card card-pad"
            style={{ display: "flex", flexDirection: "column", gap: 18 }}
            aria-labelledby="availability-heading"
          >
            <div style={{ display: "flex", alignItems: "center", gap: 10 }}>
              <span className="icon-tile" aria-hidden="true">
                <CalendarClock size={20} />
              </span>
              <div>
                <h2 id="availability-heading" style={{ fontSize: 18, fontWeight: 700 }}>
                  Disponibilité sur {RESERVATION_DURATION_HOURS} h
                </h2>
                <p className="cell-secondary">
                  Intervalle semi-ouvert [début, fin) de 168 heures écoulées (7 jours).
                </p>
              </div>
            </div>

            <div className="alert alert-info" role="note">
              <Info size={17} aria-hidden="true" style={{ flexShrink: 0, marginTop: 1 }} />
              <span>
                La consultation de disponibilité est en lecture seule et{" "}
                <strong>ne bloque pas le créneau</strong>. Le serveur valide de manière atomique
                chaque confirmation.
              </span>
            </div>

            {createdReservation ? (
              <div
                className="alert alert-success"
                role="status"
                aria-live="polite"
                data-testid="booking-success-banner"
                style={{ flexDirection: "column", gap: 10 }}
              >
                <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
                  <CheckCircle2 size={18} aria-hidden="true" style={{ flexShrink: 0 }} />
                  <strong>Réservation confirmée pour {createdReservation.roomCode}</strong>
                  <ReservationStatusBadge status={createdReservation.displayStatus} />
                </div>
                <p style={{ fontSize: 13.5 }}>
                  Du{" "}
                  <strong>
                    {formatDateTimeInExplicitZone(createdReservation.startAt, timezoneOffset)}
                  </strong>{" "}
                  au{" "}
                  <strong>
                    {formatDateTimeInExplicitZone(createdReservation.endAt, timezoneOffset)}
                  </strong>{" "}
                  (168 h).
                </p>
                <div style={{ display: "flex", gap: 10, flexWrap: "wrap" }}>
                  <Link
                    href={`/reservations?selected=${encodeURIComponent(createdReservation.id)}`}
                    className="btn btn-primary btn-sm"
                    data-testid="booking-success-link"
                  >
                    Voir mes réservations
                  </Link>
                </div>
              </div>
            ) : null}

            {bookingError ? (
              <div
                className="alert alert-error"
                role="alert"
                data-testid="booking-error-banner"
              >
                <AlertCircle
                  size={17}
                  aria-hidden="true"
                  style={{ flexShrink: 0, marginTop: 1 }}
                />
                <span>{bookingError}</span>
              </div>
            ) : null}

            <form
              onSubmit={handleCheckAvailability}
              style={{ display: "flex", flexDirection: "column", gap: 14 }}
              noValidate
            >
              <div className="dashboard-grid-2">
                <div className="field">
                  <label htmlFor={dateInputId} className="field-label">
                    Date de début
                  </label>
                  <input
                    id={dateInputId}
                    type="date"
                    className="input"
                    value={dateValue}
                    onChange={(event) => setDateValue(event.target.value)}
                  />
                </div>

                <div className="field">
                  <label htmlFor={timeInputId} className="field-label">
                    Heure de début
                  </label>
                  <input
                    id={timeInputId}
                    type="time"
                    className="input"
                    value={timeValue}
                    onChange={(event) => setTimeValue(event.target.value)}
                  />
                </div>
              </div>

              <div className="field">
                <label htmlFor={tzSelectId} className="field-label">
                  Fuseau horaire explicite
                </label>
                <select
                  id={tzSelectId}
                  className="select"
                  value={timezoneOffset}
                  onChange={(event) => setTimezoneOffset(event.target.value)}
                >
                  {EXPLICIT_TIMEZONE_OPTIONS.map((option) => (
                    <option key={option.value} value={option.value}>
                      {option.label}
                    </option>
                  ))}
                </select>
              </div>

              {slotPreview ? (
                <div className="modal-summary-box" data-testid="slot-preview-box">
                  <div className="timeline-row">
                    <div>
                      <p className="timeline-label">Début choisi [</p>
                      <p className="timeline-value" data-testid="preview-start">
                        {formatDateTimeInExplicitZone(slotPreview.startIso, timezoneOffset)}
                      </p>
                    </div>
                    <ArrowRight
                      size={16}
                      aria-hidden="true"
                      className="timeline-arrow"
                      style={{ color: "var(--sc-text-secondary)" }}
                    />
                    <div>
                      <p className="timeline-label">Fin obligatoire (+168 h) )</p>
                      <p className="timeline-value" data-testid="preview-end">
                        {formatDateTimeInExplicitZone(slotPreview.endIso, timezoneOffset)}
                      </p>
                    </div>
                  </div>
                </div>
              ) : null}

              {appMode === "api" ? (
                <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
                  <button
                    type="submit"
                    className="btn btn-secondary btn-full"
                    disabled={availabilityLoading || bookingSubmitting}
                    aria-busy={availabilityLoading}
                    data-testid="check-availability-btn"
                  >
                    <span>
                      {availabilityLoading ? "Vérification en cours…" : "Vérifier la disponibilité"}
                    </span>
                  </button>

                  <button
                    type="button"
                    className="btn btn-primary btn-full"
                    disabled={!canAttemptBooking || availabilityLoading || bookingSubmitting}
                    aria-busy={bookingSubmitting}
                    onClick={handleOpenBookingConfirm}
                    data-testid="open-booking-modal-btn"
                  >
                    <CalendarCheck2 size={16} aria-hidden="true" />
                    <span>
                      {!room.active
                        ? "Salle désactivée — réservation impossible"
                        : bookingBlockedByAvailability
                          ? "Créneau indisponible pour réservation"
                          : bookingSubmitting
                            ? "Réservation en cours…"
                            : "Réserver cette salle (168 h)"}
                    </span>
                  </button>
                </div>
              ) : null}
            </form>

            {availabilityError ? (
              <div
                className="alert alert-error"
                role="alert"
                data-testid="availability-error-banner"
              >
                <AlertCircle
                  size={17}
                  aria-hidden="true"
                  style={{ flexShrink: 0, marginTop: 1 }}
                />
                <span>{availabilityError}</span>
              </div>
            ) : null}

            {activeAvailability ? (
              <div
                className="modal-summary-box"
                role="status"
                aria-live="polite"
                data-testid="availability-result-box"
              >
                <div className="card-header-row">
                  <span style={{ fontWeight: 600, fontSize: 13.5 }}>
                    {appMode === "api" ? "Résultat serveur" : "Résultat simulé"}
                  </span>
                  <RoomAvailabilityBadge status={activeAvailability.status} />
                </div>

                <div className="timeline-row" style={{ marginTop: 4 }}>
                  <div>
                    <p className="timeline-label">Début inclus [</p>
                    <p className="timeline-value" data-testid="availability-start">
                      {formatDateTimeInExplicitZone(activeAvailability.startAt, timezoneOffset)}
                    </p>
                  </div>
                  <ArrowRight
                    size={16}
                    aria-hidden="true"
                    className="timeline-arrow"
                    style={{ color: "var(--sc-text-secondary)" }}
                  />
                  <div>
                    <p className="timeline-label">Fin (+168 h) exclue )</p>
                    <p className="timeline-value" data-testid="availability-end">
                      {formatDateTimeInExplicitZone(activeAvailability.endAt, timezoneOffset)}
                    </p>
                  </div>
                </div>

                <p style={{ fontSize: 13, color: "var(--sc-text-secondary)", marginTop: 4 }}>
                  {getAvailabilityMeta(activeAvailability.status).description}
                </p>
              </div>
            ) : null}
          </section>
        </div>
      )}

      <ModalDialog
        open={bookingConfirmIso !== null && room !== null}
        title="Confirmer la réservation"
        description="Vérifie le récapitulatif de ton créneau de 168 heures avant validation serveur."
        onClose={() => {
          if (!bookingSubmitting) {
            setBookingConfirmIso(null);
          }
        }}
      >
        {room && bookingConfirmIso ? (
          <>
            <div className="modal-summary-box" data-testid="booking-confirm-summary">
              <div className="modal-summary-row">
                <span className="cell-secondary">Salle</span>
                <strong>
                  {room.code} · {room.name}
                </strong>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">Localisation</span>
                <span>
                  Bâtiment {room.building} ({room.capacity} places)
                </span>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">Début inclus [</span>
                <strong>{formatDateTimeInExplicitZone(bookingConfirmIso, timezoneOffset)}</strong>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">Fin (+168 h) exclue )</span>
                <strong>
                  {formatDateTimeInExplicitZone(
                    addReservationDuration(bookingConfirmIso),
                    timezoneOffset
                  )}
                </strong>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">Durée réglementaire</span>
                <span>168 heures écoulées (7 jours)</span>
              </div>
              {apiAvailability ? (
                <div className="modal-summary-row">
                  <span className="cell-secondary">Dernière disponibilité vérifiée</span>
                  <RoomAvailabilityBadge status={apiAvailability.status} />
                </div>
              ) : null}
            </div>

            <div className="alert alert-info" role="note">
              <Info size={16} aria-hidden="true" style={{ flexShrink: 0, marginTop: 1 }} />
              <span>
                Une disponibilité positive ne garantit pas la réussite en cas de réservation
                simultanée : le serveur tranche et calcule la date de fin définitive.
              </span>
            </div>

            <div className="modal-actions">
              <button
                type="button"
                className="btn btn-secondary"
                disabled={bookingSubmitting}
                onClick={() => setBookingConfirmIso(null)}
              >
                Annuler
              </button>
              <button
                type="button"
                className="btn btn-primary"
                disabled={bookingSubmitting}
                aria-busy={bookingSubmitting}
                onClick={() => void handleConfirmBooking()}
                data-testid="confirm-booking-btn"
              >
                <CalendarCheck2 size={15} aria-hidden="true" />
                <span>
                  {bookingSubmitting ? "Réservation en cours…" : "Confirmer la réservation"}
                </span>
              </button>
            </div>
          </>
        ) : null}
      </ModalDialog>
    </AppShell>
  );
}

function RoomDetailPageInner({ params }: { params: Promise<{ id: string }> }) {
  const { id } = use(params);
  return <RoomDetailContent id={id} />;
}

export default function RoomDetailPage({
  params,
}: {
  params: Promise<{ id: string }>;
}) {
  return (
    <Suspense fallback={<LoadingPageSkeleton label="Chargement de la fiche de salle…" />}>
      <RoomDetailPageInner params={params} />
    </Suspense>
  );
}
