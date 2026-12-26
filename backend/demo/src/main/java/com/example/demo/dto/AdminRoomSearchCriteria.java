package com.example.demo.dto;

/**
 * Critères validés et normalisés de consultation administrative des salles (SC-197).
 *
 * <p>Décisions contractuelles :
 * <ul>
 *   <li>{@code active} absent retourne toutes les salles (actives et inactives) ; {@code true} ou
 *       {@code false} restreint à l'état demandé (une valeur booléenne invalide retourne HTTP 400).</li>
 *   <li>{@code name} et {@code building} suivent la même normalisation que {@link RoomSearchCriteria}
 *       ({@code trim()}, vide/blanc ignoré, longueur &gt; 120 rejetée en HTTP 400).</li>
 * </ul>
 */
public record AdminRoomSearchCriteria(Boolean active, String name, String building) {

    public static AdminRoomSearchCriteria empty() {
        return new AdminRoomSearchCriteria(null, null, null);
    }

    public static AdminRoomSearchCriteria of(Boolean active, String rawName, String rawBuilding) {
        String name = RoomSearchCriteria.normalizeOptionalText(rawName, "Le filtre de nom");
        String building = RoomSearchCriteria.normalizeOptionalText(rawBuilding, "Le filtre de bâtiment");
        return new AdminRoomSearchCriteria(active, name, building);
    }
}
