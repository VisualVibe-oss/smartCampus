# Migrations PostgreSQL versionnées (Flyway)

Ticket : **SC-196** (implémentation Flyway V1–V10) et **SC-198** (activation opérationnelle dans Docker Compose et Kubernetes). Les tests associés sont décrits dans [`postgresql-integration-tests.md`](postgresql-integration-tests.md).

## Principe

| Environnement | Profil Spring | Schéma piloté par | Flyway | `ddl-auto` |
| --- | --- | --- | --- | --- |
| Lancement local par défaut (H2 fichier) | *(défaut)* | Hibernate | désactivé | `update` |
| Tests rapides Surefire (H2 mémoire) | `test` | Hibernate | désactivé | `create-drop` |
| Tests d'intégration Failsafe (PostgreSQL 17) | `postgres` | **Flyway (V1–V10)** | **activé** | **`validate`** |
| **Docker Compose (`compose.yaml`)** | **`postgres`** *(par défaut)* | **Flyway (V1–V10)** | **activé** | **`validate`** |
| **Kubernetes (`k8s/configmap.yaml`)** | **`postgres`** | **Flyway (V1–V10)** | **activé** | **`validate`** |

- Les migrations sont **spécifiques à PostgreSQL** (`btree_gist`, `EXCLUDE USING gist`, `tstzrange`). Elles ne sont jamais exécutées sur H2 : `spring.flyway.enabled=false` par défaut, et le profil `postgres` ([`application-postgres.properties`](../src/main/resources/application-postgres.properties)) l'active.
- Hibernate ne modifie plus le schéma : en `validate`, un écart entre les entités JPA et la base fait échouer le démarrage (colonne manquante, type incompatible).
- `spring.flyway.baseline-on-migrate=false` et `spring.flyway.clean-disabled=true` sont fixés dans le profil. **Ne jamais exécuter `flyway clean` sur une base réelle.**

Activation (aucun secret dans le dépôt, uniquement des variables d'environnement) :

```bash
SPRING_PROFILES_ACTIVE=postgres
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/smartcampus
SPRING_DATASOURCE_USERNAME=<utilisateur>
SPRING_DATASOURCE_PASSWORD=<mot de passe>
```

## Migrations

Emplacement : `src/main/resources/db/migration/`.

| Version | Fichier | Contenu |
| --- | --- | --- |
| V1 | `V1__baseline_core_schema.sql` | Tables `users`, `rooms`, `equipments`, `room_equipments`, `reservations` : colonnes, types, `NOT NULL`, valeurs par défaut, clés primaires et étrangères. Structure commune à Hibernate et à `docs/schema.sql`. |
| V2 | `V2__create_auth_sessions.sql` | Table `auth_sessions` (`CREATE TABLE IF NOT EXISTS`). |
| V3 | `V3__enable_btree_gist.sql` | Extension `btree_gist`. |
| V4 | `V4__add_integrity_constraints.sql` | Unicités, `CHECK` de domaine et de cohérence des états (idempotent). |
| V5 | `V5__prevent_overlapping_confirmed_reservations.sql` | `EXCLUDE USING gist` anti double-réservation (idempotent). |
| V6 | `V6__add_supporting_indexes.sql` | Index de clés étrangères et de requêtes (`IF NOT EXISTS`). |
| V7 | `V7__create_login_attempts.sql` | Table `login_attempts` : suivi persistant des échecs consécutifs de connexion (SC-4/SC-8/SC-9). |
| V8 | `V8__evolve_auth_sessions_for_jwt_sessions.sql` | Évolution additive de `auth_sessions` (`session_id`, `session_type`, `revoked_at`) pour JWT RS256 et révocation immédiate (SC-187). |
| V9 | `V9__create_refresh_tokens.sql` | Tables `refresh_token_families` et `refresh_tokens` avec contraintes anti-rejeu et clés étrangères composées (SC-187). |
| V10 | `V10__widen_equipment_name_to_255.sql` | Élargissement additif de `equipments.name` de `VARCHAR(100)` à `VARCHAR(255)` pour alignement sur le contrat API `EquipmentRequest` (SC-194). |

### Contraintes garanties par PostgreSQL

| Règle | Mécanisme |
| --- | --- |
| UUID et horodatages | `UUID`, `TIMESTAMPTZ` (mappé sur `Instant`), `auth_sessions.id BIGINT IDENTITY` |
| E-mail unique, insensible à la casse | index unique `uq_users_email_ci` sur `LOWER(email)` |
| Rôles | `users_role_check` : `STUDENT`, `STAFF`, `ADMIN` |
| Capacité d'une salle | `rooms_capacity_check` : `capacity > 0` |
| Un code par bâtiment | `uq_rooms_building_code` sur `(building, code)` (même code autorisé dans deux bâtiments) |
| Nom d'équipement unique (sensible à la casse, ≤ 255 car.) | `uq_equipments_name`, `VARCHAR(255)` (V10) |
| Champs texte non vides | `ck_users_*_not_blank`, `ck_rooms_*_not_blank`, `ck_equipments_name_not_blank` |
| Statuts | `reservations_status_check` : `CONFIRMED`, `CANCELLED`, `REVOKED` |
| Durée de 168 h exactement | `ck_reservations_duration_168h` : `EXTRACT(EPOCH FROM end_at - start_at) = 604800` |
| Cohérence statut / dates | `ck_reservations_confirmed_state`, `ck_reservations_cancelled_state` (`cancelled_at` requis), `ck_reservations_revoked_state` (`revoked_at` **et** `revoked_by` requis) |
| Pas de chevauchement | `no_overlapping_reservations` : `EXCLUDE USING gist (room_id WITH =, tstzrange(start_at, end_at, '[)') WITH &&) WHERE (status = 'CONFIRMED')` |
| Sessions opaques | `uq_auth_sessions_token_hash`, `ck_auth_sessions_token_hash_sha256` (64 caractères hexadécimaux minuscules), `ck_auth_sessions_expiry_after_creation` |

L'intervalle est **semi-ouvert** `[début, fin[` : deux créneaux adjacents (fin = début suivant) sont acceptés ; un chevauchement d'une seule seconde est refusé. Les réservations `CANCELLED` et `REVOKED` sortent de la contrainte (`WHERE status = 'CONFIRMED'`) et libèrent le créneau.

La contrainte d'exclusion est la **vraie** garantie base de données contre les doubles réservations : même si une transaction contourne le contrôle applicatif `existsOverlap`, PostgreSQL rejette tout chevauchement (`SQLSTATE 23P01` ou, en cas d'insertions SQL brutes simultanées dans l'index GiST sans verrou sur `rooms`, `SQLSTATE 40P01` `deadlock_detected`). Côté API, `ReservationService.create` acquiert un verrou pessimiste `SELECT ... FOR UPDATE` sur la salle (`RoomRepository.findByIdForUpdate`), ce qui sérialise les demandes par salle et permet de traduire les conflits métier en **HTTP 409** sans masquer aveuglément d'éventuelles erreurs SQL ou deadlocks inattendus.

## Créer une nouvelle migration

1. Créer `V<n+1>__description_courte.sql` dans `src/main/resources/db/migration/` (numéro strictement croissant, deux underscores).
2. **Ne jamais modifier une migration déjà fusionnée dans `main`** : Flyway contrôle son checksum et refuserait de démarrer. Corriger par une nouvelle version.
3. Préférer des instructions transactionnelles ; sur une table volumineuse, prévoir le verrou (voir V5) et l'index `CONCURRENTLY` dans une migration dédiée non transactionnelle.
4. Adapter les entités JPA : `ddl-auto=validate` échoue si elles divergent du schéma.
5. Ajouter ou mettre à jour un test `*PostgresIT` et lancer `./mvnw -B clean verify -Ppostgres-it`.
6. Si la structure change, mettre aussi à jour [`schema.sql`](schema.sql) (schéma de référence lisible) ou noter l'écart dans la PR.

## Quatre situations de démarrage

### 1. Base neuve et vide (scénario A)

Rien à faire : Flyway crée `flyway_schema_history`, applique **V1 → V10**, puis Hibernate valide (`ddl-auto=validate`). Au redémarrage, aucune migration n'est réexécutée.

### 2. Base déjà gérée par Flyway (scénario B)

Flyway vérifie les checksums des migrations déjà appliquées (`validate-on-migrate=true`), n'exécute que les éventuelles nouvelles versions (`> version courante`) et préserve intégralement les données. Si la base est déjà à V10, `precheck-existing-database.sql` le signale (`already_managed_by_flyway`) pour éviter tout baseline accidentel.

### 3. Base historique créée par Hibernate (`ddl-auto=update`, scénario C)

Deux sous-cas existent :
- **Schéma Hibernate pré-V7** (5 tables métier + `auth_sessions` historique à 5 colonnes, sans `login_attempts` ni `refresh_token_*`) : ne contient ni garde-fou d'e-mail ni anti-chevauchement. Flyway **refuse volontairement** de démarrer sans baseline (`Found non-empty schema(s) ... but no schema history table`). Adoptable via la procédure ci-dessous (`precheck` → `baselineVersion=1` → `migrate` V2–V10).
- **Schéma Hibernate post-V7** (généré par `ddl-auto=update` avec les entités actuelles incluant `login_attempts`, `refresh_token_families`, `refresh_tokens`) : un baseline V1 est **incompatible** car V7 et V9 créent ces tables sans `IF NOT EXISTS`. `precheck-existing-database.sql` détecte et signale explicitement `unexpected_table_for_v1_baseline`. Dans ce cas, **ne pas forcer de baseline** : utiliser la procédure de sauvegarde logique (`pg_dump --data-only`) et restauration sur une base neuve migrée par Flyway (section *Sauvegarde et restauration*).

### 4. Base historique créée avec `docs/schema.sql` (scénario D)

Cette base contient V1 et la plupart des contraintes de V4/V5, mais pas `auth_sessions`, `login_attempts`, `refresh_token_families` ni `refresh_tokens`. Même refus par défaut sans baseline ; adoptable via `precheck` → `baselineVersion=1` → `migrate` V2–V10 sans perte de données.

### Sauvegarde, adoption sécurisée et restauration

> Toujours exécuter d'abord sur une **copie restaurée** de la base, jamais en premier sur la base réelle. **Ne jamais supprimer un volume PostgreSQL existant, ne jamais activer `baseline-on-migrate=true` de façon permanente et ne jamais exécuter `flyway clean`.**

#### Étape 0 — Sauvegarde préalable obligatoire (`pg_dump`)

```bash
# Sauvegarde complète (schéma + données, format binaire compressé)
pg_dump --format=custom --no-owner --no-privileges \
  --host=<hôte> --port=5432 --username=<utilisateur> --dbname=<base> \
  --file=smartcampus-backup-$(date +%Y%m%d-%H%M%S).dump

# Alternative depuis un conteneur Docker Compose existant (sans toucher au volume) :
docker compose exec -T postgres pg_dump -Fc -U smartcampus smartcampus > smartcampus-backup.dump
```

#### Étape 1 — Pré-vérification en lecture seule

Exécuter [`precheck-existing-database.sql`](../src/main/resources/db/adoption/precheck-existing-database.sql) sur la copie restaurée :

```bash
psql -v ON_ERROR_STOP=1 -f src/main/resources/db/adoption/precheck-existing-database.sql "<chaîne de connexion>"
```

Résultat attendu pour une adoption par baseline V1 : **aucune ligne**. Sinon chaque ligne indique un problème (`problème | détail`) :
- `already_managed_by_flyway` : la base contient déjà V10 en succès (aucun baseline à faire).
- `unexpected_table_for_v1_baseline` : présence de `login_attempts` / `refresh_token_families` / `refresh_tokens` sans historique Flyway (passer par sauvegarde logique + base neuve Flyway).
- Table ou colonne manquante/incompatible, `btree_gist` indisponible, e-mails en doublon (hors casse), rôle ou statut inconnu, capacité ≤ 0, doublon bâtiment/code, nom d'équipement en doublon, durée ≠ 168 h, états incohérents, **réservations `CONFIRMED` qui se chevauchent**, sessions au condensat invalide. Les corrections de données sont une décision métier manuelle (le script ne modifie rien et n'affiche aucun e-mail).

#### Étape 2 — Baseline explicite à la version 1 (uniquement après pré-vérification vierge)

Exécuter une seule fois avec le CLI Flyway ou un démarrage ponctuel isolé :

```bash
# CLI Flyway (version 12.x)
flyway -url=jdbc:postgresql://<hôte>/<base> -user=<utilisateur> -password=<…> \
       -locations=filesystem:src/main/resources/db/migration \
       -baselineVersion=1 -baselineDescription="Adoption base existante" baseline
```

ou, pour un démarrage unique ponctuel (variables d'environnement temporaires, jamais commitées) :

```bash
SPRING_PROFILES_ACTIVE=postgres SPRING_FLYWAY_BASELINE_ON_MIGRATE=true SPRING_FLYWAY_BASELINE_VERSION=1
```

Retirer immédiatement `SPRING_FLYWAY_BASELINE_ON_MIGRATE` après ce démarrage unique. Le baseline à la version 1 déclare que la structure V1 est déjà présente : V1 n'est pas rejouée, **V2 → V10** le sont.

#### Étape 3 — Migration (`V2 → V10`) et validation

- V2 crée `auth_sessions` si absente, V3 installe `btree_gist`, V4/V5 ajoutent uniquement les contraintes manquantes (idempotent), V6 ajoute les index, V7 crée `login_attempts`, V8 enrichit `auth_sessions` en conservant les sessions opaques existantes, V9 crée `refresh_token_families`/`refresh_tokens`, V10 élargit `equipments.name` à `VARCHAR(255)`.
- Chaque migration est transactionnelle sur PostgreSQL : si une donnée viole encore une règle, la migration échoue en bloc sans corruption partielle ; après correction, relancer `precheck-existing-database.sql` puis reprendre `migrate`.
- V5 pose brièvement un verrou exclusif sur `reservations` pendant la construction de l'index GiST.
- Vérifier : `SELECT version, type, success FROM flyway_schema_history ORDER BY installed_rank;` doit afficher `1 BASELINE` puis `2…10 SQL` en succès (`t`), puis démarrer l'application avec le profil `postgres` (Hibernate `validate`).

#### Étape 4 — Procédure de restauration en cas d'échec ou de schéma post-V7 incompatible

```bash
# Restauration complète dans une base cible propre
pg_restore --clean --if-exists --no-owner --no-privileges \
  --host=<hôte> --port=5432 --username=<utilisateur> --dbname=<base_cible> \
  smartcampus-backup.dump
```

Pour migrer les données métier d'une base Hibernate post-V7 (sans historique Flyway) vers une base neuve gérée par Flyway :
1. Démarrer l'application (`SPRING_PROFILES_ACTIVE=postgres`) sur une **nouvelle base PostgreSQL vide** afin que Flyway crée le schéma propre V1–V10.
2. Exporter uniquement les données métier compatibles (`users`, `rooms`, `equipments`, `room_equipments`, `reservations`) depuis l'ancienne base via `pg_dump --data-only --table=...`.
3. Importer dans la nouvelle base (en respectant l'ordre des clés étrangères) et valider les comptages et contraintes ; les sessions éphémères (`auth_sessions`, `login_attempts`, `refresh_tokens`) sont recréées naturellement à la reconnexion des utilisateurs.

Sur une base issue de `docs/schema.sql`, les contraintes non nommées (`reservations_check`, `reservations_check1`…) cohabitent avec les contraintes nommées de V4 : redondantes mais équivalentes.

Tous ces parcours sont couverts par `FlywayMigrationPostgresIT` et `ExistingDatabaseAdoptionPostgresIT` sur des bases PostgreSQL 17 jetables.

## Fonctionnement dans Docker Compose et Kubernetes (`SC-198`)

- **`compose.yaml`** : le service `api` active **`SPRING_PROFILES_ACTIVE=${SPRING_PROFILES_ACTIVE:-postgres}`** et le montage `./backend/demo/docs/schema.sql:/docker-entrypoint-initdb.d/01-schema.sql:ro` est supprimé afin d'éliminer toute double initialisation du schéma. Le volume persistant `postgres_data` est conservé sans renommage ni suppression.
- **`k8s/configmap.yaml`** : définit explicitement **`SPRING_PROFILES_ACTIVE: "postgres"`**. Au démarrage simultané des 3 réplicas backend sur une base PostgreSQL 17 vide, Flyway sérialise les migrations via le verrou PostgreSQL sur `flyway_schema_history` (un réplica exécute V1–V10, les deux autres constatent `Schema "public" is up to date` et valident le schéma avec Hibernate).
- **`docs/schema.sql`** : conservé uniquement comme documentation lisible de référence (non monté automatiquement).
- **Profil `demo` et mode JWT** : restent **désactivés par défaut** dans Docker Compose et Kubernetes.

## Diagnostic des erreurs fréquentes

| Symptôme | Cause probable | Action corrective |
| --- | --- | --- |
| `Found non-empty schema(s) "public" but no schema history table` | Base existante créée par Hibernate ou `docs/schema.sql` sans historique Flyway | **Ne pas supprimer le volume.** Sauvegarder (`pg_dump`), exécuter `precheck-existing-database.sql` sur une copie, puis adopter explicitement (`baselineVersion=1`) ou migrer par export/import logique. |
| `Schema-validation: missing column [...]` | Écart entre les entités JPA et la base (ex. migration non appliquée ou modification manuelle) | Vérifier `flyway_schema_history` (V1–V10 toutes en `success = true`) et que `SPRING_PROFILES_ACTIVE=postgres` est actif. |
| `Validate failed: Migrations have failed validation` | Modification d'un fichier `V1..V10` déjà appliqué | Restaurer la migration d'origine ; toute évolution passe par une nouvelle migration `V<n+1>`. |
| `unexpected_table_for_v1_baseline` dans le precheck | Base créée par Hibernate récent (`ddl-auto=update` post-V7) | Ne pas lancer de baseline V1 ; utiliser la migration par base neuve Flyway + export/import des tables métier. |

## Limites restantes

- Les migrations n'ont pas de scripts « undo » (édition Flyway Community) : revenir en arrière = restaurer la sauvegarde `pg_dump` ou écrire une migration corrective.
- Hibernate valide la structure mais pas les contraintes `CHECK`/`EXCLUDE` : elles sont couvertes par les tests d'intégration PostgreSQL 17 (`-Ppostgres-it`).
