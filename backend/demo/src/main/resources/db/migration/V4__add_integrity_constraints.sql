-- ============================================================
-- V4 - Contraintes d'intégrité (unicité, domaines, cohérence des états)
--
-- Chaque ajout est idempotent : il est ignoré si une contrainte ou un index
-- équivalent existe déjà (bases adoptées depuis Hibernate ou docs/schema.sql).
-- Sur une base adoptée, un ADD CONSTRAINT échoue si des données existantes
-- violent la règle ; la migration est transactionnelle et est alors annulée
-- en bloc. Exécuter db/adoption/precheck-existing-database.sql avant adoption.
-- Les fonctions utilitaires sont temporaires (schéma pg_temp) et supprimées
-- en fin de migration.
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

-- ---- users -----------------------------------------------------------------
SELECT pg_temp.add_check('users', 'users_role_check', 'role IN (''STUDENT'', ''STAFF'', ''ADMIN'')');
SELECT pg_temp.add_check('users', 'ck_users_full_name_not_blank', 'btrim(full_name) <> ''''');
SELECT pg_temp.add_check('users', 'ck_users_email_not_blank', 'btrim(email) <> ''''');
SELECT pg_temp.add_check('users', 'ck_users_password_hash_not_blank', 'btrim(password_hash) <> ''''');
-- Unicité des e-mails insensible à la casse (même nom que docs/schema.sql).
CREATE UNIQUE INDEX IF NOT EXISTS uq_users_email_ci ON users (LOWER(email));

-- ---- rooms -----------------------------------------------------------------
SELECT pg_temp.add_check('rooms', 'rooms_capacity_check', 'capacity > 0');
SELECT pg_temp.add_check('rooms', 'ck_rooms_code_not_blank', 'btrim(code) <> ''''');
SELECT pg_temp.add_check('rooms', 'ck_rooms_name_not_blank', 'btrim(name) <> ''''');
SELECT pg_temp.add_check('rooms', 'ck_rooms_building_not_blank', 'btrim(building) <> ''''');
-- Un code de salle est unique dans un bâtiment.
SELECT pg_temp.add_unique('rooms', 'uq_rooms_building_code', ARRAY['building', 'code']);

-- ---- equipments ------------------------------------------------------------
-- Unicité sensible à la casse, comme l'entité JPA (« HDMI » et « hdmi » coexistent).
SELECT pg_temp.add_unique('equipments', 'uq_equipments_name', ARRAY['name']);
SELECT pg_temp.add_check('equipments', 'ck_equipments_name_not_blank', 'btrim(name) <> ''''');

-- ---- reservations ----------------------------------------------------------
SELECT pg_temp.add_check('reservations', 'reservations_status_check',
                         'status IN (''CONFIRMED'', ''CANCELLED'', ''REVOKED'')');
-- RG-01 : durée exacte de 168 heures (7 jours).
SELECT pg_temp.add_check('reservations', 'ck_reservations_duration_168h',
                         'EXTRACT(EPOCH FROM (end_at - start_at)) = 604800');
SELECT pg_temp.add_check('reservations', 'ck_reservations_confirmed_state',
                         'status <> ''CONFIRMED'' OR (cancelled_at IS NULL AND revoked_at IS NULL AND revoked_by IS NULL)');
SELECT pg_temp.add_check('reservations', 'ck_reservations_cancelled_state',
                         'status <> ''CANCELLED'' OR (cancelled_at IS NOT NULL AND revoked_at IS NULL AND revoked_by IS NULL)');
SELECT pg_temp.add_check('reservations', 'ck_reservations_revoked_state',
                         'status <> ''REVOKED'' OR (revoked_at IS NOT NULL AND revoked_by IS NOT NULL AND cancelled_at IS NULL)');

-- ---- auth_sessions ---------------------------------------------------------
SELECT pg_temp.add_unique('auth_sessions', 'uq_auth_sessions_token_hash', ARRAY['token_hash']);
-- Condensat SHA-256 en hexadécimal minuscule : jamais le jeton en clair.
SELECT pg_temp.add_check('auth_sessions', 'ck_auth_sessions_token_hash_sha256', 'token_hash ~ ''^[0-9a-f]{64}$''');
SELECT pg_temp.add_check('auth_sessions', 'ck_auth_sessions_expiry_after_creation', 'expires_at > created_at');

DROP FUNCTION pg_temp.add_check(regclass, text, text);
DROP FUNCTION pg_temp.add_unique(regclass, text, text[]);
DROP FUNCTION pg_temp.has_plain_unique_index(regclass, text[]);
