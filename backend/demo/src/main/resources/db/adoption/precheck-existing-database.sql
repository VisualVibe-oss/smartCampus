-- ============================================================
-- SmartCampus - Pré-vérification avant adoption d'une base existante
--
-- Ne modifie AUCUNE donnée ni aucun objet de l'application : seule une table
-- TEMPORAIRE de session (precheck_problems) est créée, puis détruite à la
-- fermeture de la connexion.
--
-- Usage (sur une copie restaurée de la base, jamais en premier sur la production) :
--   psql -v ON_ERROR_STOP=1 -f precheck-existing-database.sql "<chaîne de connexion>"
--
-- Résultat : AUCUNE ligne = la base est compatible avec un baseline V1 puis les migrations V2 à V10.
-- Chaque ligne retournée est un problème à corriger AVANT le baseline.
-- Aucun e-mail ni condensat n'est affiché : uniquement des identifiants.
-- ============================================================

DROP TABLE IF EXISTS pg_temp.precheck_problems;
CREATE TEMP TABLE precheck_problems (problem text NOT NULL, detail text NOT NULL);

DO $$
DECLARE
    structure_ok boolean;
BEGIN
    -- ---- 0. Base déjà entièrement migrée par Flyway ---------------------
    IF to_regclass(format('%I.flyway_schema_history', current_schema())) IS NOT NULL THEN
        IF EXISTS (SELECT 1 FROM flyway_schema_history WHERE version = '10' AND success = true) THEN
            INSERT INTO precheck_problems
            VALUES ('already_managed_by_flyway', 'flyway_schema_history contient deja V10 en succes : ne pas executer de baseline');
            RETURN;
        END IF;
    END IF;

    -- ---- 1. Extension requise par V3/V5 ---------------------------------
    INSERT INTO precheck_problems
    SELECT 'extension_unavailable', 'btree_gist'
    WHERE NOT EXISTS (SELECT 1 FROM pg_available_extensions WHERE name = 'btree_gist');

    -- ---- 2. Structure attendue (V1 + V2) --------------------------------
    INSERT INTO precheck_problems
    SELECT 'missing_table', t.table_name
    FROM (VALUES ('users'), ('rooms'), ('equipments'), ('room_equipments'), ('reservations'))
             AS t(table_name)
    WHERE to_regclass(format('%I.%I', current_schema(), t.table_name)) IS NULL;

    INSERT INTO precheck_problems
    SELECT 'missing_or_incompatible_column',
           e.table_name || '.' || e.column_name || ' (attendu ' || e.udt_name
               || CASE WHEN e.not_null THEN ', NOT NULL' ELSE '' END || ')'
    FROM (VALUES
        ('users', 'id', 'uuid', true), ('users', 'full_name', 'varchar', true),
        ('users', 'email', 'varchar', true), ('users', 'password_hash', 'varchar', true),
        ('users', 'role', 'varchar', true), ('users', 'is_active', 'bool', true),
        ('users', 'created_at', 'timestamptz', true),
        ('rooms', 'id', 'uuid', true), ('rooms', 'code', 'varchar', true),
        ('rooms', 'name', 'varchar', true), ('rooms', 'building', 'varchar', true),
        ('rooms', 'capacity', 'int4', true), ('rooms', 'is_active', 'bool', true),
        ('equipments', 'id', 'uuid', true), ('equipments', 'name', 'varchar', true),
        ('room_equipments', 'room_id', 'uuid', true), ('room_equipments', 'equipment_id', 'uuid', true),
        ('reservations', 'id', 'uuid', true), ('reservations', 'user_id', 'uuid', true),
        ('reservations', 'room_id', 'uuid', true), ('reservations', 'start_at', 'timestamptz', true),
        ('reservations', 'end_at', 'timestamptz', true), ('reservations', 'status', 'varchar', true),
        ('reservations', 'created_at', 'timestamptz', true),
        ('reservations', 'cancelled_at', 'timestamptz', false), ('reservations', 'revoked_by', 'uuid', false),
        ('reservations', 'revoked_at', 'timestamptz', false), ('reservations', 'revocation_reason', 'text', false)
    ) AS e(table_name, column_name, udt_name, not_null)
    LEFT JOIN information_schema.columns c
           ON c.table_schema = current_schema()
          AND c.table_name = e.table_name
          AND c.column_name = e.column_name
    WHERE to_regclass(format('%I.%I', current_schema(), e.table_name)) IS NOT NULL
      AND (c.column_name IS NULL
           OR c.udt_name <> e.udt_name
           OR (e.not_null AND c.is_nullable <> 'NO'));

    -- auth_sessions est facultative : V2 la crée si elle est absente.
    IF to_regclass(format('%I.auth_sessions', current_schema())) IS NOT NULL THEN
        INSERT INTO precheck_problems
        SELECT 'missing_or_incompatible_column',
               'auth_sessions.' || e.column_name || ' (attendu ' || e.udt_name || ', NOT NULL)'
        FROM (VALUES ('id', 'int8'), ('token_hash', 'varchar'), ('user_id', 'uuid'),
                     ('created_at', 'timestamptz'), ('expires_at', 'timestamptz')) AS e(column_name, udt_name)
        LEFT JOIN information_schema.columns c
               ON c.table_schema = current_schema()
              AND c.table_name = 'auth_sessions'
              AND c.column_name = e.column_name
        WHERE c.column_name IS NULL OR c.udt_name <> e.udt_name OR c.is_nullable <> 'NO';
    END IF;

    -- Les tables créées par V7 et V9 (CREATE TABLE sans IF NOT EXISTS) ne doivent pas préexister
    -- avant un baseline V1 : une base générée par Hibernate récent (ddl-auto=update post-V7) doit
    -- être migrée par sauvegarde logique / restauration contrôlée plutôt que par baseline aveugle.
    IF to_regclass(format('%I.flyway_schema_history', current_schema())) IS NULL THEN
        INSERT INTO precheck_problems
        SELECT 'unexpected_table_for_v1_baseline',
               t.table_name || ' (creee par V7/V9 : baseline V1 incompatible)'
        FROM (VALUES ('login_attempts'), ('refresh_token_families'), ('refresh_tokens')) AS t(table_name)
        WHERE to_regclass(format('%I.%I', current_schema(), t.table_name)) IS NOT NULL;
    END IF;

    SELECT NOT EXISTS (SELECT 1 FROM precheck_problems) INTO structure_ok;
    IF NOT structure_ok THEN
        RETURN; -- les contrôles de données supposent la structure ci-dessus.
    END IF;

    -- ---- 3. users ----------------------------------------------------------
    INSERT INTO precheck_problems
    SELECT 'duplicate_email_ignoring_case',
           count(*) || ' comptes (ids : ' || array_to_string((array_agg(id::text ORDER BY id))[1:5], ', ') || ')'
    FROM users GROUP BY lower(email) HAVING count(*) > 1;

    INSERT INTO precheck_problems
    SELECT 'invalid_user_role', id::text FROM users WHERE role NOT IN ('STUDENT', 'STAFF', 'ADMIN');

    INSERT INTO precheck_problems
    SELECT 'blank_user_field', id::text FROM users
    WHERE btrim(full_name) = '' OR btrim(email) = '' OR btrim(password_hash) = '';

    -- ---- 4. rooms / equipments ------------------------------------------
    INSERT INTO precheck_problems
    SELECT 'room_capacity_not_positive', id::text FROM rooms WHERE capacity <= 0;

    INSERT INTO precheck_problems
    SELECT 'blank_room_field', id::text FROM rooms
    WHERE btrim(code) = '' OR btrim(name) = '' OR btrim(building) = '';

    INSERT INTO precheck_problems
    SELECT 'duplicate_room_building_code',
           count(*) || ' salles (ids : ' || array_to_string((array_agg(id::text ORDER BY id))[1:5], ', ') || ')'
    FROM rooms GROUP BY building, code HAVING count(*) > 1;

    INSERT INTO precheck_problems
    SELECT 'duplicate_equipment_name',
           count(*) || ' équipements (ids : ' || array_to_string((array_agg(id::text ORDER BY id))[1:5], ', ') || ')'
    FROM equipments GROUP BY name HAVING count(*) > 1;

    INSERT INTO precheck_problems
    SELECT 'blank_equipment_name', id::text FROM equipments WHERE btrim(name) = '';

    -- ---- 5. reservations ---------------------------------------------------
    INSERT INTO precheck_problems
    SELECT 'invalid_reservation_status', id::text FROM reservations
    WHERE status NOT IN ('CONFIRMED', 'CANCELLED', 'REVOKED');

    INSERT INTO precheck_problems
    SELECT 'reservation_duration_not_168h', id::text FROM reservations
    WHERE EXTRACT(EPOCH FROM (end_at - start_at)) <> 604800;

    INSERT INTO precheck_problems
    SELECT 'reservation_inconsistent_state', id::text || ' (' || status || ')' FROM reservations
    WHERE (status = 'CONFIRMED' AND (cancelled_at IS NOT NULL OR revoked_at IS NOT NULL OR revoked_by IS NOT NULL))
       OR (status = 'CANCELLED' AND (cancelled_at IS NULL OR revoked_at IS NOT NULL OR revoked_by IS NOT NULL))
       OR (status = 'REVOKED' AND (revoked_at IS NULL OR revoked_by IS NULL OR cancelled_at IS NOT NULL));

    INSERT INTO precheck_problems
    SELECT 'overlapping_confirmed_reservations', a.id::text || ' / ' || b.id::text
    FROM reservations a
    JOIN reservations b
      ON a.room_id = b.room_id
     AND a.id < b.id
     AND a.status = 'CONFIRMED' AND b.status = 'CONFIRMED'
     AND tstzrange(a.start_at, a.end_at, '[)') && tstzrange(b.start_at, b.end_at, '[)');

    -- ---- 6. auth_sessions (si présente) -------------------------------------
    IF to_regclass(format('%I.auth_sessions', current_schema())) IS NOT NULL THEN
        INSERT INTO precheck_problems
        SELECT 'auth_session_invalid_token_hash', id::text FROM auth_sessions
        WHERE token_hash !~ '^[0-9a-f]{64}$';

        INSERT INTO precheck_problems
        SELECT 'auth_session_duplicate_token_hash',
               count(*) || ' sessions (ids : ' || array_to_string((array_agg(id::text ORDER BY id))[1:5], ', ') || ')'
        FROM auth_sessions GROUP BY token_hash HAVING count(*) > 1;

        INSERT INTO precheck_problems
        SELECT 'auth_session_expiry_not_after_creation', id::text FROM auth_sessions
        WHERE expires_at <= created_at;
    END IF;
END
$$;

SELECT problem, detail FROM precheck_problems ORDER BY problem, detail;
