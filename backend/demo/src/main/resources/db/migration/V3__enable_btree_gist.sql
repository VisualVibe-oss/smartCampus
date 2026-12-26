-- ============================================================
-- V3 - Extension btree_gist
--
-- Nécessaire pour combiner l'égalité (room_id WITH =) et le chevauchement
-- d'intervalles (WITH &&) dans une même contrainte EXCLUDE USING gist (V5).
-- Extension "trusted" depuis PostgreSQL 13 : le propriétaire de la base
-- suffit, aucun super-utilisateur n'est requis sur PostgreSQL 17.
-- ============================================================

CREATE EXTENSION IF NOT EXISTS btree_gist;
