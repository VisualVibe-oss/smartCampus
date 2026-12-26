-- ============================================================
-- V8 - Évolution additive de auth_sessions pour les sessions JWT / sid (SC-187)
--
-- Préserve intégralement les sessions opaques existantes (V2/V4) :
--   - session_id (sid) est rétro-rempli par gen_random_uuid() pour les lignes existantes ;
--   - session_type est rétro-rempli à 'OPAQUE' pour les lignes existantes ;
--   - token_hash reste obligatoire et unique (SHA-256) pour session_type = 'OPAQUE',
--     et strictement NULL pour session_type = 'JWT' (aucun fallback ambigu).
--   - revoked_at prépare la révocation immédiate par sid (SC-189).
-- ============================================================

CREATE FUNCTION pg_temp.has_plain_unique_index(p_table regclass, p_columns text[])
RETURNS boolean
LANGUAGE sql
AS $$
    SELECT EXISTS (
        SELECT 1
        FROM pg_index i
        WHERE i.indrelid = p_table
          AND i.indisunique
          AND i.indpred IS NULL
          AND i.indexprs IS NULL
          AND (SELECT array_agg(a.attname::text ORDER BY k.ord)
               FROM unnest(i.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
               JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = k.attnum) = p_columns
    )
$$;

CREATE FUNCTION pg_temp.add_unique(p_table regclass, p_name text, p_columns text[])
RETURNS void
LANGUAGE plpgsql
AS $$
BEGIN
    IF NOT pg_temp.has_plain_unique_index(p_table, p_columns) THEN
        EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I UNIQUE (%s)', p_table, p_name,
                       (SELECT string_agg(quote_ident(c), ', ') FROM unnest(p_columns) AS c));
    END IF;
END
$$;

CREATE FUNCTION pg_temp.add_check(p_table regclass, p_name text, p_expression text)
RETURNS void
LANGUAGE plpgsql
AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = p_table AND conname = p_name) THEN
        EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I CHECK (%s)', p_table, p_name, p_expression);
    END IF;
END
$$;

ALTER TABLE auth_sessions ADD COLUMN IF NOT EXISTS session_id UUID;
UPDATE auth_sessions SET session_id = gen_random_uuid() WHERE session_id IS NULL;
ALTER TABLE auth_sessions ALTER COLUMN session_id SET DEFAULT gen_random_uuid();
ALTER TABLE auth_sessions ALTER COLUMN session_id SET NOT NULL;

ALTER TABLE auth_sessions ADD COLUMN IF NOT EXISTS session_type VARCHAR(20);
UPDATE auth_sessions SET session_type = 'OPAQUE' WHERE session_type IS NULL;
ALTER TABLE auth_sessions ALTER COLUMN session_type SET DEFAULT 'OPAQUE';
ALTER TABLE auth_sessions ALTER COLUMN session_type SET NOT NULL;

ALTER TABLE auth_sessions ADD COLUMN IF NOT EXISTS revoked_at TIMESTAMPTZ;

ALTER TABLE auth_sessions ALTER COLUMN token_hash DROP NOT NULL;

SELECT pg_temp.add_unique('auth_sessions', 'uq_auth_sessions_session_id', ARRAY['session_id']);
SELECT pg_temp.add_unique('auth_sessions', 'uq_auth_sessions_sid_user', ARRAY['session_id', 'user_id']);
SELECT pg_temp.add_check('auth_sessions', 'ck_auth_sessions_type', 'session_type IN (''OPAQUE'', ''JWT'')');
SELECT pg_temp.add_check(
    'auth_sessions',
    'ck_auth_sessions_type_token_hash',
    '(session_type = ''OPAQUE'' AND token_hash IS NOT NULL) OR (session_type = ''JWT'' AND token_hash IS NULL)'
);
SELECT pg_temp.add_check(
    'auth_sessions',
    'ck_auth_sessions_revoked_at',
    'revoked_at IS NULL OR revoked_at >= created_at'
);

CREATE INDEX IF NOT EXISTS idx_auth_sessions_active_sid
    ON auth_sessions (session_id)
    WHERE revoked_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_auth_sessions_user_active
    ON auth_sessions (user_id)
    WHERE revoked_at IS NULL;

DROP FUNCTION pg_temp.add_check(regclass, text, text);
DROP FUNCTION pg_temp.add_unique(regclass, text, text[]);
DROP FUNCTION pg_temp.has_plain_unique_index(regclass, text[]);
