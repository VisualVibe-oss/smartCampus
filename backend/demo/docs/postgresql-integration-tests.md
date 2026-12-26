# Tests d'intégration PostgreSQL 17

Ticket : **SC-195** (avec SC-196, voir [`database-migrations.md`](database-migrations.md)).

Deux suites coexistent et ne se mélangent jamais :

| Suite | Base | Docker | Plugin Maven | Classes |
| --- | --- | --- | --- | --- |
| Tests rapides | H2 en mémoire, schéma `create-drop` d'Hibernate | **non requis** | Surefire | `*Tests` |
| Tests PostgreSQL | PostgreSQL 17 réel (`postgres:17`, Testcontainers), schéma 100 % Flyway + `ddl-auto=validate` | **requis** | Failsafe, profil `postgres-it` | `*PostgresIT` |

## Prérequis

- JDK 21, Maven Wrapper (aucune installation de Maven).
- **Docker** en cours d'exécution (Docker Desktop sous Windows) et capable de télécharger l'image officielle `postgres:17` au premier lancement.
- Aucun service PostgreSQL local, aucune variable d'environnement, aucun secret : le conteneur est éphémère, avec un mot de passe aléatoire généré à chaque exécution, et ne touche jamais la base de développement ni une base distante.

## Exécution

Depuis `backend/demo`.

Tests H2 uniquement (sans Docker) :

```powershell
.\mvnw.cmd -B clean verify
```

Tests H2 **puis** tests PostgreSQL :

```powershell
.\mvnw.cmd -B clean verify -Ppostgres-it
```

Un seul test PostgreSQL :

```powershell
.\mvnw.cmd -B verify -Ppostgres-it "-Dit.test=ReservationConcurrencyPostgresIT"
```

Rapports : `target/surefire-reports/*.xml` (H2) et `target/failsafe-reports/*.xml` (PostgreSQL).

### Docker inaccessible

Avec `-Ppostgres-it`, si Docker n'est pas joignable, la suite **échoue** avec un message explicite (`Docker est inaccessible : la suite PostgreSQL (-Ppostgres-it) exige un moteur Docker…`). Rien n'est ignoré silencieusement (pas de `disabledWithoutDocker`, pas d'`Assumptions`). Sans le profil, aucune classe `*PostgresIT` n'est exécutée et Docker n'est pas nécessaire.

## Architecture des tests

Package `com.example.demo.postgres` (`src/test/java`) :

| Classe | Rôle |
| --- | --- |
| `PostgresContainerSupport` | Conteneur `postgres:17` unique par JVM, vérification de Docker avec message clair |
| `PostgresTestContainerConfiguration` | `@ServiceConnection` : branche le `DataSource` Spring sur le conteneur |
| `AbstractPostgresIT` | `@SpringBootTest` + MockMvc, profil `postgres` ; contexte partagé ; tables vidées avant chaque test |
| `IsolatedDatabase` | Base jetable (`CREATE DATABASE` / `DROP DATABASE`) dans le conteneur, pour les scénarios « base vide » et « base existante » |
| `ApplicationOnDatabase` | Démarre l'application complète sur une base jetable précise (redémarrages, validation Hibernate) |
| `DatabaseFixtures` | Fixtures SQL réutilisables (utilisateurs, salles, équipements, réservations, sessions) : indépendantes des contrôleurs et de la sécurité |
| `ReservationApiContract` | **Seul** endroit qui construit les requêtes HTTP de réservation |
| `SqlViolation` | Assertions sur `SQLSTATE` et nom de contrainte |

### Couverture

| Classe | Scénarios |
| --- | --- |
| `FlywayMigrationPostgresIT` | PostgreSQL 17 ; création complète sur base vide (V1-V10) ; validation Hibernate réussie ; la validation détecte réellement une dérive de schéma ; redémarrage sans réapplication (historique strictement identique) ; tables, contraintes, index, extension, types et borne `equipments.name` (`VARCHAR(255)`) |
| `ExistingDatabaseAdoptionPostgresIT` | Base créée par Hibernate **avec données** ; base issue de `docs/schema.sql` **avec données** ; refus de Flyway sans baseline explicite ; pré-vérification (données incompatibles détectées, e-mails jamais affichés) ; migration forcée annulée sans toucher aux données, puis réussie après correction |
| `AuthenticationPostgresIT` | Connexion réelle ; session opaque persistée (condensat SHA-256, jamais le jeton) ; déconnexion et invalidation ; mauvais mot de passe sans session ; expiration ; purge |
| `RoomCataloguePostgresIT` | Salles actives seulement, ordre bâtiment/code ; ordre déterministe des équipements (`HDMI` avant `hdmi`) ; authentification requise |
| `RoomSearchPostgresIT` | **SC-24** : filtres individuels et combinés (`name`, `building`, `minCapacity`, `equipmentId`) en logique AND sur PostgreSQL 17, échappement SQL LIKE (`%`, `_`), préservation de tous les équipements sans doublon, exclusion des salles inactives, validation `400` et refus `401` |
| `RoomAvailabilityPostgresIT` | **SC-25** : fiche enrichie `GET /api/rooms/{id}` avec `equipments` triés et `equipmentIds` préservés, disponibilité 168 h `GET /api/rooms/{id}/availability` (`AVAILABLE`/`OCCUPIED`/`UNAVAILABLE`), frontières semi-ouvertes `[startAt, endAt)` (chevauchement 1 min vs adjacence exacte), fuseaux horaires normalisés UTC, libération après révocation, zéro fuite PII, `404`/`400`/`401` |
| `RoomAdminPostgresIT` | **SC-40 / SC-41 / SC-125** : création administrative `POST /api/admin/rooms` (avec/sans équipements, `Location`, doublon `(building, code)` `409`, même code dans autre bâtiment `201`, équipement inconnu `404` atomique, RBAC `401`/`403`) ; modification partielle `PATCH /api/admin/rooms/{id}` (préservation champs absents, `equipmentIds: []`, rejet `null` explicite / propriétés inconnues `400`, doublon `409`, atomicité `404`) ; désactivation avec réservations `CONFIRMED`/`CANCELLED`/`REVOKED` intactes, disparition catalogue/recherche, `UNAVAILABLE`, refus `400` de nouvelles réservations, puis réactivation avec reprise du blocage `409`/`OCCUPIED` |
| `AdminRoomListingPostgresIT` | **SC-197** : consultation administrative `GET /api/admin/rooms` sur PostgreSQL 17 (toutes les salles actives et inactives, filtres combinables `active`, `name`, `building`, équipements préservés sans doublon, tri `building ASC, code ASC, id ASC`, RBAC `401`/`403`/`200`, validation `400`, non-régression du catalogue `GET /api/rooms?active=false`, et cycle complet création → catalogue → désactivation → disparition → `GET /api/admin/rooms?active=false` → réactivation → réapparition) |
| `RoomDeactivationConcurrencyPostgresIT` | **SC-41 / SC-125** : concurrence déterministe réelle sur PostgreSQL 17 (verrous SQL + `pg_stat_activity` + Awaitility + `CyclicBarrier`, zéro `Thread.sleep`) : (1) réservation validée avant désactivation → `201` conservée + `200` salle inactive + refus ultérieur `400` ; (2) désactivation validée avant réservation → `200` + réservation concurrente refusée `400` ; (3) deux `PATCH` concurrents sur champs distincts sans perte de mise à jour ; (4) course simultanée `CyclicBarrier` préservant toujours l'invariant métier |
| `AdminReservationPostgresIT` | **SC-42 / SC-126 / SC-128** : consultation administrative `GET /api/admin/reservations` sur PostgreSQL 17 (toutes les réservations multi-utilisateurs dont anciennes `COMPLETED`, annulées `CANCELLED` et révoquées `REVOKED` avec `userFullName`/`userEmail`, filtres combinables en base `roomId`, `userId`, `status`, `displayStatus`, `[from, to)`, non-persistance de `COMPLETED`, absence de données sensibles, RBAC `401`/`403`/`200`, validation `400` et non-régression des endpoints historiques) |
| `UserAdminPostgresIT` | **SC-193** : RBAC strict ADMIN sur `/api/users` (dont refus `403` d'auto-administration sur `/api/users/{self}`, préservation de `GET /api/auth/me`), unicité e-mail insensible à la casse (`409`), validation (`400`), absence de `passwordHash`, révocation immédiate des sessions opaques à la désactivation + refus `403` de reconnexion + préservation des autres comptes, refus `409` de suppression si référencé par `user_id` ou `revoked_by` |
| `EquipmentAdminPostgresIT` | **SC-194** : RBAC lecture authentifiée / mutations ADMIN sur `/api/equipment`, borne 255 caractères persistée en PostgreSQL (`V10`), normalisation des espaces, unicité sensible à la casse (`HDMI` ≠ `hdmi`, `409` sur doublon), refus `409` de suppression d'un équipement lié à une salle, compatibilité `EquipmentSummary` et tri déterministe `SC-22` / `SC-83` |
| `SchemaConstraintsPostgresIT` | E-mail unique hors casse, rôles, capacité, code unique par bâtiment, équipement unique, sessions, clés étrangères |
| `ReservationConstraintsPostgresIT` | Création valide ; 168 h exactes ; durées invalides refusées en SQL ; chevauchement d'une minute / d'une seconde ; créneaux adjacents ; libération après annulation et révocation ; réactivation refusée si le créneau est repris ; cohérence statut/dates |
| `ReservationApiPostgresIT` | HTTP sécurisé (comptes BCrypt réels + jetons Bearer) : 201 avec `endAt` = `startAt` + 168 h ; **409** sur chevauchement d'une minute sans fuite PII ; adjacents acceptés ; libération après `PATCH .../cancel` et `PATCH /api/admin/.../revoke` ; **SC-32** : 2 comptes authentifiés concurrents → `1×201` + `1×409` sans fuite ; **6 comptes authentifiés concurrents** → `1×201`, `5×409`, `0×500` ; annulation et révocation simultanées → `1×200` + `1×409` ; 2 salles distinctes simultanées → `2×201` |
| `ReservationSecurityPostgresIT` | Sécurité RBAC complète sur PostgreSQL 17 : anonyme refusé (`401`), accès aux réservations d'autrui refusé (`403`), rejet de `userId` et `revokedBy` (`400`), révocation interdite aux non-ADMIN (`403`), annulation réservée au titulaire (`403` même pour ADMIN), accès ADMIN, isolation de `GET /api/reservations/me` (tous rôles dont ADMIN), conservation de l'historique + refus `PUT`/`DELETE`, sessions expirées et déconnectées refusées (`401`) |
| `ReservationTemporalLockingPostgresIT` | Horloge injectable (`Clock`) + verrous pessimistes réels PostgreSQL (`SELECT ... FOR UPDATE`) : annulation et révocation rejetées en `409` si la réservation atteint `endAt` pendant l'attente du verrou, création rejetée en `400` si `startAt` passe dans le passé sous verrou, frontières exactes de 168 h et statut dérivé `COMPLETED` |
| `ReservationConcurrencyPostgresIT` | Deux transactions sur deux connexions : la seconde attend (observée dans `pg_stat_activity`) puis échoue en `23P01` après commit de la première, ou réussit après rollback ; 8 transactions brutes simultanées → une seule confirmée (les 7 autres rejetées en `23P01` ou `40P01`, distingués des conflits métier) ; 4 transactions sérialisées par `SELECT ... FOR UPDATE` sur `rooms` → 1 confirmée et 3× `23P01` sans deadlock ; créneaux adjacents simultanés → deux confirmées ; annulation concurrente d'une insertion |

### Éviter les `sleep`

Les tests de concurrence utilisent des `CyclicBarrier` pour lancer les transactions ensemble et Awaitility (avec délai maximal) pour attendre qu'une transaction soit réellement bloquée sur un verrou PostgreSQL. Aucun `Thread.sleep`.

## Contrat sécurisé intégré (SC-192 / PR #15 + PR #16)

Les tests HTTP PostgreSQL (`ReservationApiPostgresIT`, `ReservationSecurityPostgresIT`, `ReservationTemporalLockingPostgresIT`) s'exécutent avec la chaîne complète **Spring Security** active (aucun filtre désactivé, aucun rôle simulé), de véritables comptes BCrypt (`DatabaseFixtures.loginUser`) et de véritables sessions opaques obtenues via `POST /api/auth/login` et persistées dans `auth_sessions` :

- Création : `POST /api/reservations` avec `{"roomId","startAt"}` uniquement (`userId` rejeté en HTTP 400).
- Consultation : `GET /api/reservations`, `GET /api/reservations/me`, `GET /api/reservations/{id}`, et `GET /api/admin/reservations` (`ADMIN` uniquement, `SC-42`).
- Annulation : `PATCH /api/reservations/{id}/cancel` (titulaire uniquement, sans corps).
- Révocation : `PATCH /api/admin/reservations/{id}/revoke` (`ADMIN` uniquement, corps facultatif `{"reason":"..."}`).

Les conflits métier normaux retournent HTTP 409 sans exposer aucune donnée personnelle du titulaire ; les codes SQL `40P01` observés dans les courses SQL brutes sur l'index GiST sans verrou `rooms` restent explicitement distingués des conflits métier et ne sont pas masqués par un gestionnaire global aveugle.

## Limites restantes

- Un seul conteneur partagé : les classes `*PostgresIT` s'exécutent séquentiellement dans une JVM Failsafe.
- Les tests d'intégration ne sont pas encore branchés dans le `Jenkinsfile` : un agent disposant de Docker est nécessaire.
- Pas de test de montée en charge ni de reprise après redémarrage de PostgreSQL.
