import React from "react";
import { getAvailabilityMeta, getReservationStatusMeta } from "@/lib/format";
import type { ReservationDisplayStatus, RoomAvailabilityStatus } from "@/types/contracts";

export function ReservationStatusBadge({ status }: { status: ReservationDisplayStatus }) {
  const meta = getReservationStatusMeta(status);
  return (
    <span className={`badge badge-${meta.tone}`}>
      <span className="badge-dot" aria-hidden="true" />
      <span>{meta.label}</span>
    </span>
  );
}

export function RoomActiveBadge({ active }: { active: boolean }) {
  return (
    <span className={`badge ${active ? "badge-confirmed" : "badge-cancelled"}`}>
      <span className="badge-dot" aria-hidden="true" />
      <span>{active ? "Active" : "Désactivée"}</span>
    </span>
  );
}

export function UserActiveBadge({ active }: { active: boolean }) {
  return (
    <span className={`badge ${active ? "badge-confirmed" : "badge-cancelled"}`}>
      <span className="badge-dot" aria-hidden="true" />
      <span>{active ? "Actif" : "Désactivé"}</span>
    </span>
  );
}

export function RoomAvailabilityBadge({ status }: { status: RoomAvailabilityStatus }) {
  const meta = getAvailabilityMeta(status);
  return (
    <span className={`badge badge-${meta.tone}`}>
      <span className="badge-dot" aria-hidden="true" />
      <span>{meta.label}</span>
    </span>
  );
}
