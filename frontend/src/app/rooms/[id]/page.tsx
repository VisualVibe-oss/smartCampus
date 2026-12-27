"use client";

import React, { use, useId, useMemo, useState } from "react";
import Link from "next/link";
import { ArrowLeft, ArrowRight, Building2, CalendarClock, Users } from "lucide-react";
import { AppShell } from "@/components/AppShell";
import { ApiUnavailableState, EmptyState } from "@/components/StateView";
import { RoomActiveBadge, RoomAvailabilityBadge } from "@/components/StatusBadge";
import { useSmartCampus } from "@/context/SmartCampusContext";
import {
  formatDateTime,
  getAvailabilityMeta,
  RESERVATION_DURATION_HOURS,
} from "@/lib/format";

function toDateTimeLocalValue(date: Date): string {
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${date.getUTCFullYear()}-${pad(date.getUTCMonth() + 1)}-${pad(date.getUTCDate())}T${pad(
    date.getUTCHours()
  )}:${pad(date.getUTCMinutes())}`;
}

export default function RoomDetailPage({
  params,
}: {
  params: Promise<{ id: string }>;
}) {
  const { id } = use(params);
  const { appMode, getRoomById, checkRoomAvailability, now } = useSmartCampus();

  const defaultStart = useMemo(() => {
    const tomorrow = new Date(now.getTime() + 25 * 60 * 60 * 1000);
    tomorrow.setUTCMinutes(0, 0, 0);
    return toDateTimeLocalValue(tomorrow);
  }, [now]);

  const [selectedStartLocal, setSelectedStartLocal] = useState<string>(defaultStart);
  const startInputId = useId();

  const room = appMode === "demo" ? getRoomById(id) : undefined;

  const availability = useMemo(() => {
    if (appMode !== "demo" || !room || !selectedStartLocal) {
      return null;
    }
    const isoCandidate = selectedStartLocal.endsWith("Z")
      ? selectedStartLocal
      : `${selectedStartLocal}:00.000Z`;
    return checkRoomAvailability(room.id, isoCandidate);
  }, [appMode, room, selectedStartLocal, checkRoomAvailability]);

  return (
    <AppShell pageTitle="Fiche de salle">
      <div>
        <Link href="/rooms" className="text-link">
          <ArrowLeft size={16} aria-hidden="true" />
          <span>Retour au catalogue des salles</span>
        </Link>
      </div>

      {appMode === "api" ? (
        <ApiUnavailableState
          title="Fiche de salle indisponible en mode API"
          description="Le chargement d'une salle et sa disponibilité sur 168 heures seront raccordés à Spring Boot dans la prochaine mission."
          endpointHint="GET /api/rooms/{id} · GET /api/rooms/{id}/availability"
          actionLabel="Retour au catalogue"
          actionHref="/rooms"
        />
      ) : !room ? (
        <div className="card">
          <EmptyState
            title="Salle introuvable"
            description="La salle demandée n'existe pas ou n'est plus accessible dans ce jeu de données."
            actionLabel="Revenir au catalogue"
            actionHref="/rooms"
          />
        </div>
      ) : (
        <div className="detail-grid">
          <section
            className="card card-pad"
            style={{ display: "flex", flexDirection: "column", gap: 20 }}
          >
            <div className="card-header-row">
              <span className="badge badge-demo">{room.code}</span>
              <RoomActiveBadge active={room.active} />
            </div>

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
              <div className="chips-list">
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
          >
            <div style={{ display: "flex", alignItems: "center", gap: 10 }}>
              <span className="icon-tile" aria-hidden="true">
                <CalendarClock size={20} />
              </span>
              <div>
                <h2 style={{ fontSize: 18, fontWeight: 700 }}>
                  Disponibilité sur {RESERVATION_DURATION_HOURS} h
                </h2>
                <p className="cell-secondary">
                  Règle RG-01 : durée fixe de 168 heures écoulées (7 jours).
                </p>
              </div>
            </div>

            <div className="field">
              <label htmlFor={startInputId} className="field-label">
                Date et heure de début souhaitées (UTC)
              </label>
              <input
                id={startInputId}
                type="datetime-local"
                className="input"
                value={selectedStartLocal}
                onChange={(event) => setSelectedStartLocal(event.target.value)}
              />
            </div>

            {availability ? (
              <div className="modal-summary-box" role="status" aria-live="polite">
                <div className="card-header-row">
                  <span style={{ fontWeight: 600, fontSize: 13.5 }}>Résultat simulé</span>
                  <RoomAvailabilityBadge status={availability.status} />
                </div>

                <div className="timeline-row" style={{ marginTop: 4 }}>
                  <div>
                    <p className="timeline-label">Début</p>
                    <p className="timeline-value">{formatDateTime(availability.startAt)}</p>
                  </div>
                  <ArrowRight
                    size={16}
                    aria-hidden="true"
                    className="timeline-arrow"
                    style={{ color: "var(--sc-text-secondary)" }}
                  />
                  <div>
                    <p className="timeline-label">Fin (+168 h)</p>
                    <p className="timeline-value">{formatDateTime(availability.endAt)}</p>
                  </div>
                </div>

                <p style={{ fontSize: 13, color: "var(--sc-text-secondary)", marginTop: 4 }}>
                  {getAvailabilityMeta(availability.status).description}
                </p>
              </div>
            ) : null}

            <p className="field-hint">
              En mode démonstration, la vérification s&apos;appuie sur les réservations en mémoire.
              La création réelle via <code>POST /api/reservations</code> sera raccordée avec le
              backend Spring Boot.
            </p>
          </section>
        </div>
      )}
    </AppShell>
  );
}
