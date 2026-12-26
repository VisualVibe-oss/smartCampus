-- ============================================================
-- V9 - Familles et générations de Refresh Tokens opaques (SC-187)
--
-- Séparation explicite :
--   1. auth_sessions           : session authentifiée identifiée par session_id (sid)
--   2. refresh_token_families  : famille de Refresh Tokens et durée maximale absolue
--   3. refresh_tokens          : générations successives (empreinte SHA-256 uniquement)
--
-- Les tokens consommés sont conservés (consumed_at + replaced_by) pour permettre
-- la détection de réutilisation (replay attack) et la révocation de toute la famille.
-- ============================================================

CREATE TABLE refresh_token_families (
    id         UUID        PRIMARY KEY,
    user_id    UUID        NOT NULL,
    session_id UUID        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    version    BIGINT      NOT NULL DEFAULT 0,

    CONSTRAINT uq_refresh_token_families_session
        UNIQUE (session_id),
    CONSTRAINT uq_refresh_token_families_identity
        UNIQUE (id, session_id, user_id),
    CONSTRAINT fk_refresh_token_families_user
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT fk_refresh_token_families_session
        FOREIGN KEY (session_id, user_id) REFERENCES auth_sessions (session_id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_refresh_token_families_expiry
        CHECK (expires_at > created_at),
    CONSTRAINT ck_refresh_token_families_revoked_at
        CHECK (revoked_at IS NULL OR revoked_at >= created_at),
    CONSTRAINT ck_refresh_token_families_version
        CHECK (version >= 0)
);

CREATE INDEX idx_refresh_token_families_user
    ON refresh_token_families (user_id);

CREATE INDEX idx_refresh_token_families_active
    ON refresh_token_families (user_id)
    WHERE revoked_at IS NULL;

CREATE INDEX idx_refresh_token_families_expires_at
    ON refresh_token_families (expires_at);

CREATE TABLE refresh_tokens (
    id                UUID        PRIMARY KEY,
    user_id           UUID        NOT NULL,
    session_id        UUID        NOT NULL,
    family_id         UUID        NOT NULL,
    generation        INTEGER     NOT NULL,
    token_hash        VARCHAR(64) NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL,
    expires_at        TIMESTAMPTZ NOT NULL,
    family_expires_at TIMESTAMPTZ NOT NULL,
    consumed_at       TIMESTAMPTZ,
    revoked_at        TIMESTAMPTZ,
    replaced_by       UUID,
    version           BIGINT      NOT NULL DEFAULT 0,

    CONSTRAINT fk_refresh_tokens_user
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT fk_refresh_tokens_session
        FOREIGN KEY (session_id) REFERENCES auth_sessions (session_id) ON DELETE CASCADE,
    CONSTRAINT fk_refresh_tokens_family
        FOREIGN KEY (family_id) REFERENCES refresh_token_families (id) ON DELETE CASCADE,
    CONSTRAINT fk_refresh_tokens_family_identity
        FOREIGN KEY (family_id, session_id, user_id)
            REFERENCES refresh_token_families (id, session_id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_refresh_tokens_replaced_by
        FOREIGN KEY (replaced_by) REFERENCES refresh_tokens (id) ON DELETE SET NULL,
    CONSTRAINT uq_refresh_tokens_token_hash
        UNIQUE (token_hash),
    CONSTRAINT uq_refresh_tokens_family_generation
        UNIQUE (family_id, generation),
    CONSTRAINT ck_refresh_tokens_hash_sha256
        CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_refresh_tokens_generation_positive
        CHECK (generation >= 1),
    CONSTRAINT ck_refresh_tokens_expiry_after_creation
        CHECK (expires_at > created_at),
    CONSTRAINT ck_refresh_tokens_family_expiry
        CHECK (family_expires_at >= expires_at AND family_expires_at > created_at),
    CONSTRAINT ck_refresh_tokens_consumed_at
        CHECK (consumed_at IS NULL OR consumed_at >= created_at),
    CONSTRAINT ck_refresh_tokens_revoked_at
        CHECK (revoked_at IS NULL OR revoked_at >= created_at),
    CONSTRAINT ck_refresh_tokens_replaced_by
        CHECK (replaced_by IS NULL OR (consumed_at IS NOT NULL AND replaced_by <> id)),
    CONSTRAINT ck_refresh_tokens_version
        CHECK (version >= 0)
);

CREATE INDEX idx_refresh_tokens_user
    ON refresh_tokens (user_id);

CREATE INDEX idx_refresh_tokens_session
    ON refresh_tokens (session_id);

CREATE INDEX idx_refresh_tokens_active_family
    ON refresh_tokens (family_id)
    WHERE revoked_at IS NULL;

CREATE INDEX idx_refresh_tokens_expires_at
    ON refresh_tokens (expires_at);

CREATE UNIQUE INDEX uq_refresh_tokens_replaced_by
    ON refresh_tokens (replaced_by)
    WHERE replaced_by IS NOT NULL;
