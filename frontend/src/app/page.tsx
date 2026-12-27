"use client";

import React, { useEffect, useMemo, useState } from "react";
import Link from "next/link";
import {
  ArrowRight,
  Building2,
  CalendarDays,
  CheckCircle2,
  ChevronRight,
  DoorOpen,
  RefreshCw,
  Search,
  ShieldCheck,
} from "lucide-react";
import { AppShell } from "@/components/AppShell";
import { ErrorState } from "@/components/StateView";
import { ReservationStatusBadge } from "@/components/StatusBadge";
import { useSmartCampus } from "@/context/SmartCampusContext";
import { ApiBoundaryError } from "@/lib/api-boundary";
import {
  formatDateRange,
  formatDateTime,
  formatUpcomingSentence,
  getFirstName,
  getRoleLabel,
  resolveReservationEndAt,
} from "@/lib/format";
import {
  classifyReservation,
  computePersonalReservationStats,
  getTemporalPhaseLabel,
  resolveEffectiveDisplayStatus,
} from "@/lib/reservations-api";

export default function HomePage() {
  const {
    appMode,
    authProtocol,
    currentUser,
    myReservations,
    myReservationsLoaded,
    myReservationsLoading,
    myReservationsError,
    now,
    sessionExpiresAt,
    refreshCurrentUser,
    fetchApiMyReservations,
  } = useSmartCampus();

  const [checkingMe, setCheckingMe] = useState(false);
  const [meFeedback, setMeFeedback] = useState<{
    type: "success" | "error";
    text: string;
  } | null>(null);

  // Charge les réservations réelles de l'utilisateur connecté sur le tableau de bord
  useEffect(() => {
    if (appMode !== "api" || !currentUser) {
      return;
    }
    const controller = new AbortController();
    void fetchApiMyReservations(controller.signal).catch(() => {
      // Erreur portée par myReservationsError (ou 401 -> redirection login)
    });
    return () => controller.abort();
  }, [appMode, currentUser, fetchApiMyReservations]);

  const stats = useMemo(
    () => computePersonalReservationStats(myReservations, now),
    [myReservations, now]
  );

  const { nextReservation, recentReservations } = useMemo(() => {
    if (appMode === "demo") {
      const activeConfirmed = myReservations
        .filter((res) => res.displayStatus === "CONFIRMED")
        .sort((a, b) => Date.parse(a.startAt) - Date.parse(b.startAt));

      const history = myReservations
        .filter((res) => res.displayStatus !== "CONFIRMED")
        .sort((a, b) => Date.parse(b.startAt) - Date.parse(a.startAt));

      return {
        nextReservation: activeConfirmed[0] ?? null,
        recentReservations: history.slice(0, 3),
      };
    }

    return {
      nextReservation: stats.nextReservation,
      recentReservations: stats.recentHistory.slice(0, 4),
    };
  }, [appMode, myReservations, stats]);

  const handleVerifySession = async () => {
    if (checkingMe) {
      return;
    }
    setCheckingMe(true);
    setMeFeedback(null);
    try {
      const verified = await refreshCurrentUser();
      setMeFeedback({
        type: "success",
        text: `Session confirmée par GET /api/auth/me : ${verified.fullName} (${getRoleLabel(verified.role)}).`,
      });
    } catch (error) {
      setMeFeedback({
        type: "error",
        text:
          error instanceof ApiBoundaryError
            ? error.message
            : "Impossible de vérifier la session auprès du serveur.",
      });
    } finally {
      setCheckingMe(false);
    }
  };

  const firstName = currentUser ? getFirstName(currentUser.fullName) : "";
  const heroSubtitle =
    appMode === "api" && myReservationsLoading && !myReservationsLoaded
      ? "Chargement de tes réservations personnelles en cours…"
      : nextReservation
        ? formatUpcomingSentence(nextReservation.startAt, now)
        : "Tu n'as aucune réservation confirmée à venir pour le moment.";

  const nextCategory = nextReservation ? classifyReservation(nextReservation, now) : null;

  return (
    <AppShell pageTitle="Accueil">
      <section className="hero-banner" aria-labelledby="home-greeting">
        <div className="hero-banner-body">
          <h1 id="home-greeting" className="hero-banner-title">
            Bonjour, {firstName}
          </h1>
          <p className="hero-banner-text">{heroSubtitle}</p>
          <div style={{ display: "flex", gap: 10, flexWrap: "wrap", marginTop: 6 }}>
            <Link href="/rooms" className="btn btn-primary">
              <Search size={16} aria-hidden="true" />
              <span>Trouver une salle</span>
            </Link>
            <Link href="/reservations" className="btn btn-secondary">
              <CalendarDays size={16} aria-hidden="true" />
              <span>Mes réservations</span>
            </Link>
          </div>
        </div>

        <div className="hero-banner-art" aria-hidden="true">
          <img src="/images/campus.svg" alt="" />
        </div>
      </section>

      {appMode === "api" && !myReservationsError ? (
        <section
          className="stats-kpi-grid"
          aria-label="Statistiques personnelles"
          data-testid="dashboard-personal-stats"
        >
          <div className="kpi-tile">
            <span className="kpi-label">Réservations actives</span>
            <span className="kpi-value" data-testid="dash-stat-active">
              {myReservationsLoading && !myReservationsLoaded ? "…" : stats.activeConfirmed}
            </span>
          </div>
          <div className="kpi-tile">
            <span className="kpi-label">À venir</span>
            <span className="kpi-value" data-testid="dash-stat-upcoming">
              {myReservationsLoading && !myReservationsLoaded ? "…" : stats.upcoming}
            </span>
          </div>
          <div className="kpi-tile">
            <span className="kpi-label">Terminées</span>
            <span className="kpi-value" data-testid="dash-stat-completed">
              {myReservationsLoading && !myReservationsLoaded ? "…" : stats.completed}
            </span>
          </div>
          <div className="kpi-tile">
            <span className="kpi-label">Total historique</span>
            <span className="kpi-value" data-testid="dash-stat-total">
              {myReservationsLoading && !myReservationsLoaded ? "…" : stats.total}
            </span>
          </div>
        </section>
      ) : null}

      {appMode === "api" && myReservationsError ? (
        <ErrorState
          title="Impossible de charger tes réservations"
          description={myReservationsError.message}
          onRetry={() => void fetchApiMyReservations().catch(() => {})}
          retryLabel="Réessayer"
        />
      ) : appMode === "api" && myReservationsLoading && !myReservationsLoaded ? (
        <div
          className="dashboard-grid-2"
          role="status"
          aria-busy="true"
          aria-label="Chargement du tableau de bord"
        >
          <section className="card card-pad" style={{ display: "flex", flexDirection: "column", gap: 12 }}>
            <div className="skeleton-line" style={{ width: "45%" }} />
            <div className="skeleton-line" style={{ width: "80%" }} />
            <div className="skeleton-line" style={{ width: "60%" }} />
          </section>
          <section className="card card-pad" style={{ display: "flex", flexDirection: "column", gap: 12 }}>
            <div className="skeleton-line" style={{ width: "45%" }} />
            <div className="skeleton-line" style={{ width: "90%" }} />
            <div className="skeleton-line" style={{ width: "70%" }} />
          </section>
        </div>
      ) : (
        <div className="dashboard-grid-2">
          <section
            className="card card-pad"
            aria-labelledby="next-res-title"
            data-testid="dashboard-next-reservation"
          >
            <div className="card-header-row">
              <h2 id="next-res-title" className="card-title">
                {nextCategory === "ONGOING" ? "Réservation en cours" : "Prochaine réservation"}
              </h2>
              {nextReservation ? (
                <div style={{ display: "flex", alignItems: "center", gap: 6 }}>
                  <ReservationStatusBadge
                    status={resolveEffectiveDisplayStatus(nextReservation, now)}
                  />
                  {nextCategory === "ONGOING" ? (
                    <span className="badge-phase">{getTemporalPhaseLabel(nextCategory)}</span>
                  ) : null}
                </div>
              ) : null}
            </div>

            {nextReservation ? (
              <>
                <div className="next-res-room">
                  <div className="icon-tile" aria-hidden="true">
                    <DoorOpen size={22} />
                  </div>
                  <div style={{ minWidth: 0 }}>
                    <p className="room-title-lg">Salle {nextReservation.roomCode}</p>
                    <p className="room-subtitle">
                      {nextReservation.roomName} · Bâtiment {nextReservation.roomBuilding}
                    </p>
                  </div>
                </div>

                <hr className="divider" />

                <div className="timeline-row">
                  <div>
                    <p className="timeline-label">Début</p>
                    <p className="timeline-value">{formatDateTime(nextReservation.startAt)}</p>
                  </div>
                  <ArrowRight
                    size={18}
                    aria-hidden="true"
                    className="timeline-arrow"
                    style={{ color: "var(--sc-text-secondary)" }}
                  />
                  <div>
                    <p className="timeline-label">Fin après 168 h</p>
                    <p className="timeline-value">
                      {formatDateTime(
                        resolveReservationEndAt(nextReservation.startAt, nextReservation.endAt)
                      )}
                    </p>
                  </div>
                </div>

                <div style={{ marginTop: 18, display: "flex", gap: 14, flexWrap: "wrap" }}>
                  <Link
                    href={`/reservations?selected=${encodeURIComponent(nextReservation.id)}`}
                    className="text-link"
                  >
                    <span>Voir les détails ou gérer cette réservation</span>
                    <ChevronRight size={15} aria-hidden="true" />
                  </Link>
                </div>
              </>
            ) : (
              <div style={{ marginTop: 18, display: "flex", flexDirection: "column", gap: 12 }}>
                <p style={{ fontWeight: 600, color: "var(--sc-ink)" }}>
                  Aucune réservation à venir
                </p>
                <p style={{ fontSize: 14, color: "var(--sc-text-secondary)" }}>
                  Explore le catalogue des salles actives pour consulter les capacités, les
                  équipements et réserver sur une période de 168 heures.
                </p>
                <div>
                  <Link href="/rooms" className="btn btn-secondary btn-sm">
                    Explorer le catalogue
                  </Link>
                </div>
              </div>
            )}
          </section>

          <section
            className="card card-pad"
            aria-labelledby="past-res-title"
            data-testid="dashboard-recent-reservations"
          >
            <div className="card-header-row">
              <h2 id="past-res-title" className="card-title">
                {appMode === "demo" ? "Réservations passées" : "Réservations récentes"}
              </h2>
              <Link href="/reservations" className="text-link">
                <span>Tout voir</span>
                <ChevronRight size={15} aria-hidden="true" />
              </Link>
            </div>

            {recentReservations.length > 0 ? (
              <div className="past-list">
                {recentReservations.map((reservation) => {
                  const resolvedEnd = resolveReservationEndAt(
                    reservation.startAt,
                    reservation.endAt
                  );
                  return (
                    <div key={reservation.id} className="past-item">
                      <div style={{ minWidth: 0 }}>
                        <Link
                          href={`/reservations?selected=${encodeURIComponent(reservation.id)}`}
                          className="cell-primary"
                        >
                          Salle {reservation.roomCode} · {reservation.roomName}
                        </Link>
                        <p className="cell-secondary">
                          {formatDateRange(reservation.startAt, resolvedEnd)}
                        </p>
                      </div>
                      <ReservationStatusBadge
                        status={resolveEffectiveDisplayStatus(reservation, now)}
                      />
                    </div>
                  );
                })}
              </div>
            ) : (
              <p style={{ marginTop: 20, fontSize: 14, color: "var(--sc-text-secondary)" }}>
                Aucune réservation passée ou clôturée pour ce profil.
              </p>
            )}
          </section>
        </div>
      )}

      <div className="dashboard-grid-2">
        <Link href="/rooms" className="card shortcut-card">
          <div className="shortcut-left">
            <span className="icon-tile" aria-hidden="true">
              <Building2 size={21} />
            </span>
            <div style={{ minWidth: 0 }}>
              <p className="cell-primary" style={{ fontSize: 16 }}>
                Catalogue des salles
              </p>
              <p className="cell-secondary" style={{ fontSize: 13.5 }}>
                Consulter les capacités, équipements et réserver
              </p>
            </div>
          </div>
          <ChevronRight
            size={18}
            aria-hidden="true"
            style={{ color: "var(--sc-text-secondary)", flexShrink: 0 }}
          />
        </Link>

        <Link href="/reservations" className="card shortcut-card">
          <div className="shortcut-left">
            <span className="icon-tile" aria-hidden="true">
              <CalendarDays size={21} />
            </span>
            <div style={{ minWidth: 0 }}>
              <p className="cell-primary" style={{ fontSize: 16 }}>
                Mes réservations
              </p>
              <p className="cell-secondary" style={{ fontSize: 13.5 }}>
                Voir les détails, l&apos;historique ou annuler une réservation
              </p>
            </div>
          </div>
          <ChevronRight
            size={18}
            aria-hidden="true"
            style={{ color: "var(--sc-text-secondary)", flexShrink: 0 }}
          />
        </Link>
      </div>

      {appMode === "api" && currentUser ? (
        <section className="card card-pad" aria-labelledby="session-card-title">
          <div className="card-header-row">
            <h2 id="session-card-title" className="card-title">
              Session authentifiée
            </h2>
            <span className="badge badge-confirmed">
              <span className="badge-dot" aria-hidden="true" />
              <span>Connecté</span>
            </span>
          </div>

          <div style={{ marginTop: 14, display: "flex", flexDirection: "column", gap: 12 }}>
            <div className="modal-summary-box">
              <div className="modal-summary-row">
                <span className="cell-secondary">Titulaire</span>
                <strong>{currentUser.fullName}</strong>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">Adresse e-mail</span>
                <span>{currentUser.email}</span>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">Rôle serveur</span>
                <strong>{getRoleLabel(currentUser.role)}</strong>
              </div>
              <div className="modal-summary-row">
                <span className="cell-secondary">Protocole</span>
                <span>
                  {authProtocol === "jwt" ? "JWT + Cookie HttpOnly" : "Bearer opaque (mémoire)"}
                </span>
              </div>
              {sessionExpiresAt ? (
                <div className="modal-summary-row">
                  <span className="cell-secondary">Expiration estimée</span>
                  <span>{formatDateTime(sessionExpiresAt)}</span>
                </div>
              ) : null}
            </div>

            {meFeedback ? (
              <div
                className={`alert ${meFeedback.type === "success" ? "alert-success" : "alert-error"}`}
                role={meFeedback.type === "error" ? "alert" : "status"}
                data-testid="me-verification-feedback"
              >
                <CheckCircle2
                  size={17}
                  aria-hidden="true"
                  style={{ flexShrink: 0, marginTop: 1 }}
                />
                <span>{meFeedback.text}</span>
              </div>
            ) : null}

            <div style={{ display: "flex", gap: 10, flexWrap: "wrap" }}>
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                onClick={handleVerifySession}
                disabled={checkingMe}
              >
                <RefreshCw size={15} aria-hidden="true" />
                <span>
                  {checkingMe ? "Vérification…" : "Vérifier la session (/api/auth/me)"}
                </span>
              </button>
              {currentUser.role === "ADMIN" ? (
                <Link href="/admin" className="btn btn-secondary btn-sm">
                  <ShieldCheck size={15} aria-hidden="true" />
                  <span>Administration</span>
                </Link>
              ) : null}
            </div>
          </div>
        </section>
      ) : null}
    </AppShell>
  );
}
