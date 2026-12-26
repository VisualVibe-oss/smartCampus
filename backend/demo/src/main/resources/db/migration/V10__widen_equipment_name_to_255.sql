-- ============================================================
-- V10 - Alignement de la longueur maximale de equipments.name sur le contrat API (255 caractères, SC-194)
--
-- Opération strictement additive (élargissement VARCHAR(100) -> VARCHAR(255)) :
--   - sans réécriture ni perte de données ;
--   - préserve NOT NULL, uq_equipments_name (unicité sensible à la casse : HDMI != hdmi)
--     et ck_equipments_name_not_blank.
-- ============================================================

ALTER TABLE equipments
    ALTER COLUMN name TYPE VARCHAR(255);
