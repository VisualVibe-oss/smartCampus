package com.example.demo.dto;

import com.example.demo.exception.InvalidRequestException;
import java.util.UUID;

/**
 * Critères validés et normalisés de recherche et filtrage du catalogue des salles (SC-24 / SC-84).
 *
 * <p>Décisions contractuelles :
 * <ul>
 *   <li>{@code name} et {@code building} sont nettoyés par {@code trim()} ; une chaîne vide ou blanche
 *       est ignorée (équivalente à l'absence de filtre) et une longueur &gt; 120 caractères est rejetée en 400.</li>
 *   <li>{@code minCapacity}, lorsqu'il est fourni, doit être strictement positif (&ge; 1, 400 sinon).</li>
 *   <li>{@code equipmentId} est un UUID optionnel (format invalide rejeté en 400 par Spring MVC).</li>
 * </ul>
 */
public record RoomSearchCriteria(String name, String building, Integer minCapacity, UUID equipmentId) {

    public static final int MAX_TEXT_FILTER_LENGTH = 120;

    public static RoomSearchCriteria empty() {
        return new RoomSearchCriteria(null, null, null, null);
    }

    public static RoomSearchCriteria of(String rawName, String rawBuilding,
            Integer minCapacity, UUID equipmentId) {
        String name = normalizeOptionalText(rawName, "Le filtre de nom");
        String building = normalizeOptionalText(rawBuilding, "Le filtre de bâtiment");
        if (minCapacity != null && minCapacity < 1) {
            throw new InvalidRequestException("La capacité minimale doit être strictement positive.");
        }
        return new RoomSearchCriteria(name, building, minCapacity, equipmentId);
    }

    private static String normalizeOptionalText(String raw, String fieldLabel) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_TEXT_FILTER_LENGTH) {
            throw new InvalidRequestException(
                    fieldLabel + " ne doit pas dépasser " + MAX_TEXT_FILTER_LENGTH + " caractères.");
        }
        return trimmed;
    }
}
