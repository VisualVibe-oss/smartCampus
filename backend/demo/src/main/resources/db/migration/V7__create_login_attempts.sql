-- ============================================================
-- V7 - Suivi persistant des échecs consécutifs de connexion (SC-4, SC-8, SC-9)
--
-- Seul le condensat SHA-256 hexadécimal minuscule de l'identifiant normalisé
-- (trim + minuscules) est stocké : aucun mot de passe ni e-mail en clair.
-- Les colonnes updated_at et expires_at permettent l'expiration et la purge
-- bornée contre la croissance incontrôlée.
-- ============================================================

CREATE TABLE login_attempts (
    identifier_hash      VARCHAR(64) PRIMARY KEY,
    consecutive_failures INTEGER     NOT NULL DEFAULT 0,
    last_failed_at       TIMESTAMPTZ NOT NULL,
    updated_at           TIMESTAMPTZ NOT NULL,
    expires_at           TIMESTAMPTZ NOT NULL,

    CONSTRAINT ck_login_attempts_hash_sha256
        CHECK (identifier_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_login_attempts_failures_non_negative
        CHECK (consecutive_failures >= 0),
    CONSTRAINT ck_login_attempts_expiry_after_update
        CHECK (expires_at > updated_at)
);

CREATE INDEX idx_login_attempts_expires_at ON login_attempts (expires_at);
CREATE INDEX idx_login_attempts_updated_at ON login_attempts (updated_at);
