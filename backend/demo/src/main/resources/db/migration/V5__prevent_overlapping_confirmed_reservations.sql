-- ============================================================
-- V5 - Anti double-réservation
--
-- Deux réservations CONFIRMED d'une même salle ne peuvent pas se chevaucher.
-- Les intervalles sont semi-ouverts [start_at, end_at[ : deux créneaux
-- adjacents (fin = début suivant) sont acceptés. Les réservations
-- CANCELLED ou REVOKED sont exclues par la clause WHERE et libèrent donc
-- le créneau.
--
-- Même nom que docs/schema.sql : ignoré si la contrainte existe déjà.
-- Attention sur une base adoptée : ADD CONSTRAINT pose un verrou exclusif
-- sur reservations le temps de la construction de l'index GiST.
-- ============================================================

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                   WHERE conrelid = 'reservations'::regclass
                     AND conname = 'no_overlapping_reservations') THEN
        ALTER TABLE reservations
            ADD CONSTRAINT no_overlapping_reservations
            EXCLUDE USING gist (
                room_id WITH =,
                tstzrange(start_at, end_at, '[)') WITH &&
            ) WHERE (status = 'CONFIRMED');
    END IF;
END
$$;
