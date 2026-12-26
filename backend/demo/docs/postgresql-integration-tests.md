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
| `FlywayMigrationPostgresIT` | PostgreSQL 17 ; création complète sur base vide (V1-V6) ; validation Hibernate réussie ; la validation détecte réellement une dérive de schéma ; redémarrage sans réapplication (historique strictement identique) ; tables, contraintes, index, extension, types |
| `ExistingDatabaseAdoptionPostgresIT` | Base créée par Hibernate **avec données** ; base issue de `docs/schema.sql` **avec données** ; refus de Flyway sans baseline explicite ; pré-vérification (données incompatibles détectées, e-mails jamais affichés) ; migration forcée annulée sans toucher aux données, puis réussie après correction |
| `AuthenticationPostgresIT` | Connexion réelle ; session opaque persistée (condensat SHA-256, jamais le jeton) ; déconnexion et invalidation ; mauvais mot de passe sans session ; expiration ; purge |
| `RoomCataloguePostgresIT` | Salles actives seulement, ordre bâtiment/code ; ordre déterministe des équipements (`HDMI` avant `hdmi`) ; authentification requise |
| `SchemaConstraintsPostgresIT` | E-mail unique hors casse, rôles, capacité, code unique par bâtiment, équipement unique, sessions, clés étrangères |
| `ReservationConstraintsPostgresIT` | Création valide ; 168 h exactes ; durées invalides refusées en SQL ; chevauchement d'une minute / d'une seconde ; créneaux adjacents ; libération après annulation et révocation ; réactivation refusée si le créneau est repris ; cohérence statut/dates |
| `ReservationApiPostgresIT` | HTTP : 201 avec `endAt` = `startAt` + 168 h ; **409** sur chevauchement d'une minute ; adjacents acceptés ; annulation et révocation libèrent ; **6 requêtes HTTP simultanées → 1×201 et 5×409** |
| `ReservationConcurrencyPostgresIT` | Deux transactions sur deux connexions : la seconde attend (observée dans `pg_stat_activity`) puis échoue en `23P01` après commit de la première, ou réussit après rollback ; 8 transactions brutes simultanées → une seule confirmée (les 7 autres rejetées en `23P01` ou `40P01`) ; 4 transactions sérialisées par `SELECT ... FOR UPDATE` sur `rooms` → 1 confirmée et 3× `23P01` sans deadlock ; créneaux adjacents simultanés → deux confirmées ; annulation concurrente d'une insertion |

### Éviter les `sleep`

Les tests de concurrence utilisent des `CyclicBarrier` pour lancer les transactions ensemble et Awaitility (avec délai maximal) pour attendre qu'une transaction soit réellement bloquée sur un verrou PostgreSQL. Aucun `Thread.sleep`.

## Adapter les tests après la mission 06 (contrat des réservations)

Les scénarios HTTP de `ReservationApiPostgresIT` passent exclusivement par `ReservationApiContract`. La branche `feat/SC-192-rbac-crud` (PR #15, commit `c258dae`) fait évoluer le contrat comme suit :

- Création (`POST /api/reservations`) : `ReservationCreateRequest` n'accepte plus que `{"roomId","startAt"}` (`userId` est rejeté en HTTP 400 ; le titulaire est déduit du jeton Bearer).
- Annulation : `PATCH /api/reservations/{id}/cancel` sans corps, authentifié avec le jeton Bearer du titulaire (suppression de `PUT /api/reservations/{id}`).
- Révocation : `PATCH /api/admin/reservations/{id}/revoke` avec `{"reason":"..."}`, authentifié avec un jeton Bearer `ADMIN`.
- Réponse (`ReservationResponse`) : ajout de `roomCode`, `roomName`, `roomBuilding` et `displayStatus` (`id`, `status`, `endAt`, `revokedBy` restent inchangés).
- Concurrence service : `ReservationService.create` verrouille désormais la salle via `RoomRepository.findByIdForUpdate` (`PESSIMISTIC_WRITE`), ce qui élimine les `40P01` GiST côté API.

Lors de l'intégration, seuls `ReservationApiContract` (`create`, `cancel`, `revoke`) et la fourniture des jetons Bearer (`student` / `admin`) dans `ReservationApiPostgresIT` seront à adapter. Les tests SQL (`ReservationConstraintsPostgresIT`, `ReservationConcurrencyPostgresIT`) ne dépendent pas du contrat HTTP.

> Note d'intégration : sur `main`, `GlobalExceptionHandler` traduit `DataIntegrityViolationException` (`23P01`) en HTTP 409 mais ne capture pas encore `ConcurrencyFailureException` (`40P01`). Avec le verrou `findByIdForUpdate` de la PR #15 ce cas est éliminé au niveau service ; ajouter un handler `ConcurrencyFailureException -> 409` reste recommandé en défense en profondeur.

## Limites restantes

- Les tests HTTP appellent les endpoints de réservation sans jeton (état actuel de `main`, où `anyRequest().permitAll()`) ; ils devront s'authentifier après les missions 05/06.
- Un seul conteneur partagé : les classes `*PostgresIT` s'exécutent séquentiellement dans une JVM Failsafe.
- Les tests d'intégration ne sont pas branchés dans le `Jenkinsfile` (il n'a pas été modifié) : un agent Docker est nécessaire.
- Pas de test de montée en charge ni de reprise après redémarrage de PostgreSQL.
