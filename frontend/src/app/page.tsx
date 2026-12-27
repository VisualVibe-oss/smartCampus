"use client";

import React, { useMemo } from "react";
import Link from "next/link";
import {
  ArrowRight,
  Building2,
  CalendarDays,
  ChevronRight,
  DoorOpen,
  Search,
} from "lucide-react";
import { AppShell } from "@/components/AppShell";
import { ReservationStatusBadge } from "@/components/StatusBadge";
import { useSmartCampus } from "@/context/SmartCampusContext";
import {
  formatDateRange,
  formatDateTime,
  formatUpcomingSentence,
  getFirstName,
  resolveReservationEndAt,
} from "@/lib/format";

export default function HomePage() {
  const { currentUser, myReservations, now } = useSmartCampus();

  const { nextReservation, pastReservations } = useMemo(() => {
    const activeConfirmed = myReservations
      .filter((res) => res.displayStatus === "CONFIRMED")
      .sort((a, b) => Date.parse(a.startAt) - Date.parse(b.startAt));

    const history = myReservations
      .filter((res) => res.displayStatus !== "CONFIRMED")
      .sort((a, b) => Date.parse(b.startAt) - Date.parse(a.startAt));

    return {
      nextReservation: activeConfirmed[0] ?? null,
      pastReservations: history.slice(0, 3),
    };
  }, [myReservations]);

  const firstName = currentUser ? getFirstName(currentUser.fullName) : "";
  const heroSubtitle = nextReservation
    ? formatUpcomingSentence(nextReservation.startAt, now)
    : "Tu n'as aucune réservation confirmée à venir pour le moment.";

  return (
    <AppShell pageTitle="Accueil">
      <section className="hero-banner" aria-labelledby="home-greeting">
        <div className="hero-banner-body">
          <h1 id="home-greeting" className="hero-banner-title">
            Bonjour, {firstName}
          </h1>
          <p className="hero-banner-text">{heroSubtitle}</p>
          <Link href="/rooms" className="btn btn-primary" style={{ marginTop: 6 }}>
            <Search size={16} aria-hidden="true" />
            <span>Trouver une salle</span>
          </Link>
        </div>

        <div className="hero-banner-art" aria-hidden="true">
          <img src="/images/campus.svg" alt="" />
        </div>
      </section>

      <div className="dashboard-grid-2">
        <section className="card card-pad" aria-labelledby="next-res-title">
          <div className="card-header-row">
            <h2 id="next-res-title" className="card-title">
              Prochaine réservation
            </h2>
            {nextReservation ? (
              <ReservationStatusBadge status={nextReservation.displayStatus} />
            ) : null}
          </div>

          {nextReservation ? (
            <>
              <div className="next-res-room">
                <div className="icon-tile" aria-hidden="true">
                  <DoorOpen size={22} />
                </div>
                <div style={{ minWidth: 0 }}>
                  <p className="room-title-lg">
                    Salle {nextReservation.roomCode}
                  </p>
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

              <div style={{ marginTop: 18 }}>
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
                équipements et la disponibilité sur une période de 168 heures.
              </p>
              <div>
                <Link href="/rooms" className="btn btn-secondary btn-sm">
                  Explorer le catalogue
                </Link>
              </div>
            </div>
          )}
        </section>

        <section className="card card-pad" aria-labelledby="past-res-title">
          <div className="card-header-row">
            <h2 id="past-res-title" className="card-title">
              Réservations passées
            </h2>
            <Link href="/reservations" className="text-link">
              <span>Tout voir</span>
              <ChevronRight size={15} aria-hidden="true" />
            </Link>
          </div>

          {pastReservations.length > 0 ? (
            <div className="past-list">
              {pastReservations.map((reservation) => {
                const resolvedEnd = resolveReservationEndAt(
                  reservation.startAt,
                  reservation.endAt
                );
                return (
                  <div key={reservation.id} className="past-item">
                    <div style={{ minWidth: 0 }}>
                      <p className="cell-primary">
                        Salle {reservation.roomCode} · {reservation.roomName}
                      </p>
                      <p className="cell-secondary">
                        {formatDateRange(reservation.startAt, resolvedEnd)}
                      </p>
                    </div>
                    <ReservationStatusBadge status={reservation.displayStatus} />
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
                Consulter les capacités et les équipements
              </p>
            </div>
          </div>
          <ChevronRight size={18} aria-hidden="true" style={{ color: "var(--sc-text-secondary)", flexShrink: 0 }} />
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
                Voir les détails ou annuler une réservation
              </p>
            </div>
          </div>
          <ChevronRight size={18} aria-hidden="true" style={{ color: "var(--sc-text-secondary)", flexShrink: 0 }} />
        </Link>
      </div>
    </AppShell>
  );
}
