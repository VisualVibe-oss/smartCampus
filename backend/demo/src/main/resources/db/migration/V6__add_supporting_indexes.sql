-- ============================================================
-- V6 - Index de support (clés étrangères et requêtes applicatives)
--
-- PostgreSQL n'indexe pas automatiquement les colonnes référencantes.
-- Les index d'unicité (V4) et l'index GiST (V5) couvrent déjà les lectures
-- par e-mail, par bâtiment/code, par nom d'équipement, par token_hash
-- et par salle/créneau confirmé.
-- ============================================================

-- Historique d'un utilisateur (même nom que docs/schema.sql).
CREATE INDEX IF NOT EXISTS idx_reservations_user ON reservations (user_id, start_at DESC);
-- Lecture des réservations d'une salle, tous statuts confondus.
CREATE INDEX IF NOT EXISTS idx_reservations_room_start ON reservations (room_id, start_at);
-- Administrateurs référencés par une révocation (FK nullable).
CREATE INDEX IF NOT EXISTS idx_reservations_revoked_by ON reservations (revoked_by) WHERE revoked_by IS NOT NULL;
-- existsByEquipment_Id et suppression d'équipement.
CREATE INDEX IF NOT EXISTS idx_room_equipments_equipment ON room_equipments (equipment_id);
-- Invalidation des sessions d'un compte (deleteByUser_Id).
CREATE INDEX IF NOT EXISTS idx_auth_sessions_user ON auth_sessions (user_id);
-- Purge des sessions expirées (deleteByExpiresAtBefore).
CREATE INDEX IF NOT EXISTS idx_auth_sessions_expires_at ON auth_sessions (expires_at);
