package com.example.demo.entity;

/**
 * Type d'une session persistée dans {@code auth_sessions}.
 * Sépare strictement les sessions opaques historiques ({@link #OPAQUE}) des sessions
 * adossées aux JWT RS256 et Refresh Tokens ({@link #JWT}) sans fallback ambigu.
 */
public enum AuthSessionType {
    OPAQUE,
    JWT
}
