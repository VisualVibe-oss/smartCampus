"use client";

import React, { useId, useMemo, useState } from "react";
import Link from "next/link";
import { Building2, ChevronRight, RotateCcw, Search, Users } from "lucide-react";
import { AppShell } from "@/components/AppShell";
import { ApiUnavailableState, EmptyState } from "@/components/StateView";
import { useSmartCampus } from "@/context/SmartCampusContext";

export default function RoomsCataloguePage() {
  const { appMode, publicRooms, equipments } = useSmartCampus();

  const [query, setQuery] = useState("");
  const [building, setBuilding] = useState("ALL");
  const [minCapacity, setMinCapacity] = useState("");
  const [equipmentId, setEquipmentId] = useState("ALL");

  const searchId = useId();
  const buildingId = useId();
  const capacityId = useId();
  const equipmentSelectId = useId();

  const buildings = useMemo(() => {
    const unique = new Set(publicRooms.map((room) => room.building));
    return Array.from(unique).sort((a, b) => a.localeCompare(b, "fr"));
  }, [publicRooms]);

  const filteredRooms = useMemo(() => {
    const normalizedQuery = query.trim().toLowerCase();
    const minCapNumber = minCapacity.trim() ? Number(minCapacity) : null;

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
      if (building !== "ALL" && room.building !== building) {
        return false;
      }
      if (minCapNumber !== null && !Number.isNaN(minCapNumber) && room.capacity < minCapNumber) {
        return false;
      }
      if (equipmentId !== "ALL" && !room.equipment.some((item) => item.id === equipmentId)) {
        return false;
      }
      return true;
    });
  }, [publicRooms, query, building, minCapacity, equipmentId]);

  const hasActiveFilters =
    query.trim().length > 0 ||
    building !== "ALL" ||
    minCapacity.trim().length > 0 ||
    equipmentId !== "ALL";

  const resetFilters = () => {
    setQuery("");
    setBuilding("ALL");
    setMinCapacity("");
    setEquipmentId("ALL");
  };

  return (
    <AppShell pageTitle="Catalogue des salles">
      <div className="page-header">
        <h1 className="page-title">Catalogue des salles</h1>
        <p className="page-subtitle">
          Consulte les salles actives du campus, filtre par capacité ou équipement et vérifie une
          fenêtre de 168 heures.
        </p>
      </div>

      {appMode === "api" ? (
        <ApiUnavailableState
          title="Catalogue des salles indisponible en mode API"
          description="Le raccordement du catalogue public des salles à Spring Boot (SC-82) sera livré dans la mission suivante. Aucune salle fictive n'est affichée sous une session réelle."
          endpointHint="GET /api/rooms"
        />
      ) : (
        <>
          <section className="card" aria-label="Filtres du catalogue des salles">
            <div className="filter-grid">
              <div className="field">
                <label htmlFor={searchId} className="field-label">
                  Recherche
                </label>
                <div className="input-wrap">
                  <span className="input-icon" aria-hidden="true">
                    <Search size={16} />
                  </span>
                  <input
                    id={searchId}
                    type="search"
                    className="input has-left-icon"
                    placeholder="Nom, code ou bâtiment"
                    value={query}
                    onChange={(event) => setQuery(event.target.value)}
                  />
                </div>
              </div>

              <div className="field">
                <label htmlFor={buildingId} className="field-label">
                  Bâtiment
                </label>
                <select
                  id={buildingId}
                  className="select"
                  value={building}
                  onChange={(event) => setBuilding(event.target.value)}
                >
                  <option value="ALL">Tous les bâtiments</option>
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
                  min={1}
                  step={1}
                  className="input"
                  placeholder="Ex. 25"
                  value={minCapacity}
                  onChange={(event) => setMinCapacity(event.target.value)}
                />
              </div>

              <div className="field">
                <label htmlFor={equipmentSelectId} className="field-label">
                  Équipement
                </label>
                <select
                  id={equipmentSelectId}
                  className="select"
                  value={equipmentId}
                  onChange={(event) => setEquipmentId(event.target.value)}
                >
                  <option value="ALL">Tous les équipements</option>
                  {equipments.map((item) => (
                    <option key={item.id} value={item.id}>
                      {item.name}
                    </option>
                  ))}
                </select>
              </div>
            </div>

            <div className="table-footer">
              <span role="status" aria-live="polite">
                {filteredRooms.length} salle{filteredRooms.length > 1 ? "s" : ""} active
                {filteredRooms.length > 1 ? "s" : ""} affichée
                {filteredRooms.length > 1 ? "s" : ""} sur {publicRooms.length}
              </span>
              {hasActiveFilters ? (
                <button type="button" className="btn btn-ghost btn-sm" onClick={resetFilters}>
                  <RotateCcw size={14} aria-hidden="true" />
                  <span>Réinitialiser les filtres</span>
                </button>
              ) : null}
            </div>
          </section>

          {filteredRooms.length === 0 ? (
            <div className="card">
              <EmptyState
                title="Aucune salle ne correspond à ces critères"
                description="Ajuste la capacité minimale, le bâtiment ou l'équipement sélectionné pour afficher d'autres salles actives."
                actionLabel={hasActiveFilters ? "Réinitialiser les filtres" : undefined}
                onAction={hasActiveFilters ? resetFilters : undefined}
              />
            </div>
          ) : (
            <section className="rooms-grid" aria-label="Liste des salles actives">
              {filteredRooms.map((room) => (
                <article key={room.id} className="card room-card">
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
                    <Link href={`/rooms/${room.id}`} className="btn btn-secondary btn-full">
                      <span>Voir la fiche et la disponibilité</span>
                      <ChevronRight size={16} aria-hidden="true" />
                    </Link>
                  </div>
                </article>
              ))}
            </section>
          )}
        </>
      )}
    </AppShell>
  );
}
