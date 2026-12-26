-- ============================================================
-- V1 - Structure de base (tables, clés primaires, clés étrangères)
--
-- Cette version décrit la structure COMMUNE aux trois origines possibles
-- d'une base SmartCampus :
--   1. base vide créée par Flyway ;
--   2. base existante créée par Hibernate (ddl-auto=update) ;
--   3. base existante créée avec docs/schema.sql.
-- Les bases existantes sont adoptées par un baseline explicite à la
-- version 1 (voir docs/database-migrations.md) : V1 n'est donc jamais
-- rejouée sur elles, et les versions suivantes y ajoutent, de façon
-- idempotente, tout ce qui manque (contraintes, index, auth_sessions).
--
-- Les unicités, CHECK et exclusions sont volontairement posées par V4 et V5.
-- ============================================================

CREATE TABLE users (
    id            UUID PRIMARY KEY,
    full_name     VARCHAR(150) NOT NULL,
    email         VARCHAR(255) NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    role          VARCHAR(20)  NOT NULL,
    is_active     BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE rooms (
    id        UUID PRIMARY KEY,
    code      VARCHAR(30)  NOT NULL,
    name      VARCHAR(120) NOT NULL,
    building  VARCHAR(120) NOT NULL,
    capacity  INTEGER      NOT NULL,
    is_active BOOLEAN      NOT NULL DEFAULT TRUE
);

CREATE TABLE equipments (
    id   UUID PRIMARY KEY,
    name VARCHAR(100) NOT NULL
);

CREATE TABLE room_equipments (
    room_id      UUID NOT NULL REFERENCES rooms (id),
    equipment_id UUID NOT NULL REFERENCES equipments (id),
    PRIMARY KEY (room_id, equipment_id)
);

CREATE TABLE reservations (
    id                UUID PRIMARY KEY,
    user_id           UUID        NOT NULL REFERENCES users (id),
    room_id           UUID        NOT NULL REFERENCES rooms (id),
    start_at          TIMESTAMPTZ NOT NULL,
    end_at            TIMESTAMPTZ NOT NULL,
    status            VARCHAR(20) NOT NULL DEFAULT 'CONFIRMED',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    cancelled_at      TIMESTAMPTZ,
    revoked_by        UUID REFERENCES users (id),
    revoked_at        TIMESTAMPTZ,
    revocation_reason TEXT
);
