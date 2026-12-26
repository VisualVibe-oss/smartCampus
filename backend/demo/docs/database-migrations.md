# Migrations PostgreSQL versionnées (Flyway)

Ticket : **SC-196**. Les tests associés sont décrits dans [`postgresql-integration-tests.md`](postgresql-integration-tests.md).

## Principe

| Environnement | Schéma piloté par | Flyway | `ddl-auto` |
| --- | --- | --- | --- |
| Tests rapides et lancement local par défaut (H2) | Hibernate | désactivé | `update` / `create-drop` |
| **PostgreSQL, profil Spring `postgres`** | **Flyway** | **activé** | **`validate`** |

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

## Trois situations de démarrage

### 1. Base neuve et vide

Rien à faire : Flyway applique V1 → V6, puis Hibernate valide.

### 2. Base existante créée par Hibernate (`ddl-auto=update`)

Cette base contient déjà V1 (et en général `auth_sessions`) mais **aucune** contrainte d'unicité d'e-mail, de durée ni d'anti-chevauchement. Flyway **refuse volontairement** de démarrer dessus (`Found non-empty schema(s) ... but no schema history table`).

### 3. Base existante créée avec `docs/schema.sql`

Cette base contient V1 et la plupart des contraintes de V4/V5, mais pas `auth_sessions`. Même refus par défaut.

### Adoption sécurisée d'une base existante (cas 2 et 3)

> Toujours sur une **copie restaurée** de la base, jamais en premier sur la production. Faire une sauvegarde (`pg_dump`) avant la production. Rien dans cette procédure ne supprime de donnée.

1. **Pré-vérification en lecture seule** : [`precheck-existing-database.sql`](../src/main/resources/db/adoption/precheck-existing-database.sql).

   ```bash
   psql -v ON_ERROR_STOP=1 -f src/main/resources/db/adoption/precheck-existing-database.sql "<chaîne de connexion>"
   ```

   Résultat attendu : **aucune ligne**. Sinon chaque ligne est un problème (`problème | détail`) : table ou colonne manquante ou incompatible, `btree_gist` indisponible, e-mails en doublon (hors casse), rôle ou statut inconnu, capacité ≤ 0, doublon bâtiment/code, nom d'équipement en doublon, durée ≠ 168 h, états incohérents, **réservations `CONFIRMED` qui se chevauchent**, sessions au condensat invalide. Les corrections de données sont une décision métier manuelle (le script n'en fait aucune) et seuls des identifiants sont affichés, pas d'e-mail.

2. **Baseline explicite à la version 1**, une seule fois, avec le CLI Flyway ou une exécution ponctuelle de l'application :

   ```bash
   # CLI Flyway (même version que le projet : 12.x)
   flyway -url=jdbc:postgresql://<hôte>/<base> -user=<utilisateur> -password=<…> \
          -locations=filesystem:src/main/resources/db/migration \
          -baselineVersion=1 -baselineDescription="Adoption base existante" baseline
   ```

   ou, pour un démarrage unique de l'application (variables d'environnement, jamais commitées) :

   ```bash
   SPRING_PROFILES_ACTIVE=postgres SPRING_FLYWAY_BASELINE_ON_MIGRATE=true SPRING_FLYWAY_BASELINE_VERSION=1
   ```

   Retirer ensuite `SPRING_FLYWAY_BASELINE_ON_MIGRATE`. Le baseline à la version 1 déclare que la structure V1 est déjà présente : V1 n'est pas rejouée, V2 → V6 le sont.

3. **Migrate** : V2 crée `auth_sessions` si absente, V3 installe `btree_gist`, V4/V5 ajoutent uniquement les contraintes manquantes (ajouts idempotents : une contrainte ou un index équivalent déjà présent n'est pas dupliqué), V6 ajoute les index.
   - Chaque migration est transactionnelle sur PostgreSQL : si une donnée viole encore une règle, la migration concernée est annulée en bloc, sans modification partielle de ses objets. Les migrations déjà réussies restent appliquées (le test d'adoption le vérifie).
   - V5 pose brièvement un verrou exclusif sur `reservations` pendant la construction de l'index GiST.

4. **Vérifier** : `SELECT version, type, success FROM flyway_schema_history ORDER BY installed_rank;` doit montrer `1 BASELINE` puis `2…6 SQL` en succès ; démarrer l'application (profil `postgres`) : Hibernate valide le schéma.

Sur une base issue de `docs/schema.sql`, les contraintes de table non nommées par PostgreSQL (`reservations_check`, `reservations_check1`…) cohabitent avec les contraintes nommées de V4 : redondantes mais équivalentes. Elles peuvent être supprimées plus tard par une migration dédiée, après revue.

Ces trois parcours sont couverts par `FlywayMigrationPostgresIT` et `ExistingDatabaseAdoptionPostgresIT` sur des bases PostgreSQL 17 jetables.

## Coexistence entre `compose.yaml`, `docs/schema.sql` et Flyway

État actuel (volontairement conservé inchangé pendant la phase d'intégration) :

- `compose.yaml` monte `./backend/demo/docs/schema.sql:/docker-entrypoint-initdb.d/01-schema.sql:ro` dans le service `postgres` et lance le service `api` **sans** le profil `postgres` (donc avec `spring.flyway.enabled=false` et `spring.jpa.hibernate.ddl-auto=update`).
- `docs/schema.sql` ne crée pas `auth_sessions` ; c'est actuellement Hibernate (`ddl-auto=update`) qui la crée au premier démarrage de `api`.
- **Attention** : si l'on active `SPRING_PROFILES_ACTIVE=postgres` sur `api` tout en laissant le montage `01-schema.sql` dans `compose.yaml`, PostgreSQL initialise les 5 tables avant le démarrage de l'API et Flyway **refuse volontairement** de démarrer sur un schéma non vide sans `flyway_schema_history` (`baseline-on-migrate=false`).

### Changements requis pour un futur déploiement Docker piloté par Flyway

1. **Nouvel environnement / nouveau volume `postgres_data`** :
   - Retirer le montage `./backend/demo/docs/schema.sql:/docker-entrypoint-initdb.d/01-schema.sql:ro` de `compose.yaml`.
   - Ajouter `SPRING_PROFILES_ACTIVE: postgres` dans l'environnement du service `api` (combinable avec `demo` en développement local : `SPRING_PROFILES_ACTIVE: postgres,demo`).
   - Laisser Flyway créer le schéma complet (V1 → V6) sur la base vide puis Hibernate valider (`ddl-auto=validate`).
2. **Volume `postgres_data` existant (ne jamais supprimer le volume ni exécuter `flyway clean`)** :
   - Sauvegarder le volume (`pg_dump`).
   - Exécuter `precheck-existing-database.sql` en lecture seule sur une copie restaurée, puis corriger toute anomalie signalée.
   - Effectuer le **baseline explicite à la version 1** une seule fois (CLI Flyway ou démarrage ponctuel dédié), puis activer durablement `SPRING_PROFILES_ACTIVE=postgres` sans `baseline-on-migrate`.
3. **`docs/schema.sql`** : conserver uniquement comme documentation lisible de référence (ou le générer depuis un schéma migré par Flyway lors des mises à jour majeures), et ne plus l'utiliser comme script d'initialisation automatique une fois Flyway activé en Compose/Kubernetes.

## Limites restantes

- Les migrations n'ont pas de scripts « undo » (édition Flyway Community) : revenir en arrière = restaurer la sauvegarde ou écrire une migration corrective.
- Hibernate valide la structure mais pas les contraintes `CHECK`/`EXCLUDE` : elles sont couvertes par les tests PostgreSQL.
- `compose.yaml`, Kubernetes et Terraform ne sont pas encore basculés sur le profil `postgres` ; le plan de bascule ci-dessus reste à planifier dans une mission dédiée.
