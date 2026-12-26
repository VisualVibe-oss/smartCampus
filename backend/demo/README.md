# SmartCampus — backend REST

API Spring Boot du projet SmartCampus : gestion des équipements, des salles et des réservations. Les contrôleurs échangent des DTO, les services portent les règles métier et les transactions, les repositories assurent la persistance.

L'API implémente l'authentification par jeton Bearer (sessions opaques historiques par défaut, ou mode **JWT RS256 + Refresh Token en cookie `HttpOnly` avec rotation atomique et révocation immédiate** activable via `smartcampus.security.jwt.enabled=true`) et un contrôle d'accès par rôles (RBAC) appliqué par Spring Security sur l'ensemble des endpoints REST avec une politique par défaut `denyAll()` ; l'interface ne constitue jamais une protection suffisante. Les mots de passe sont hachés avec BCrypt et ne sont jamais retournés, même sous forme de hash.

Le suivi persistant des échecs consécutifs de connexion (alerte sécurité au 3e échec sans fuite de secrets), l'architecture JWT RS256, la protection CORS/CSRF/cookies et le nettoyage planifié sont documentés dans [`docs/authentication-security.md`](docs/authentication-security.md).

Le modèle de données est conforme au **Rapport technique SmartCampus v1.0** : identifiants **UUID**, réservations d'une **durée fixe de 7 jours**, statuts `CONFIRMED`/`CANCELLED`/`REVOKED` et révocation administrative.

## Prérequis et commandes

- Un **JDK 21+** (le `pom.xml` cible Java 21 ; la compilation a été validée avec un JDK récent).
- Une connexion Internet au premier lancement pour télécharger Maven et les dépendances.
- Le Maven Wrapper fourni ; aucune installation globale de Maven n'est nécessaire.

Toutes les commandes suivantes s'exécutent depuis `smartCampus/backend/demo`.

Linux :

```bash
chmod +x mvnw
./mvnw -version
./mvnw clean verify
./mvnw spring-boot:run
```

Après `clean verify`, le JAR peut aussi être lancé :

```bash
java -jar target/demo-0.0.1-SNAPSHOT.jar
```

Le serveur écoute sur **http://localhost:8080**. Les contrôles de santé Kubernetes/Docker sont disponibles sans authentification sur :

- [http://localhost:8080/actuator/health](http://localhost:8080/actuator/health) (état global)
- [http://localhost:8080/actuator/health/liveness](http://localhost:8080/actuator/health/liveness) (vivacité JVM `livenessState`, indépendante de PostgreSQL)
- [http://localhost:8080/actuator/health/readiness](http://localhost:8080/actuator/health/readiness) (disponibilité `readinessState` + base de données `db`)

Seul l'endpoint Actuator `health` est exposé, sans aucun détail interne ni composant (`show-details=never`, `show-components=never`), et toute autre route `/actuator/**` reste refusée par `denyAll()`.

## Structure

```text
src/main/java/com/example/demo/
├── DemoApplication.java
├── SecurityConfig.java          # Chaîne Spring Security, RBAC explicite et denyAll par défaut
├── config/       # DemoAccountInitializer & DemoReferenceDataInitializer (seed opt-in de démonstration)
├── security/     # BearerTokenAuthenticationFilter (sessions opaques Bearer)
├── entity/       # Equipment, Room, User, AuthSession, Reservation, Role, ReservationStatus
├── repository/   # Interfaces JpaRepository (identifiants UUID)
├── service/      # Services métier : auth, utilisateurs, salles, équipements, réservations
├── controller/   # Contrôleurs REST (/api/auth, /api/admin, /api/users, /api/rooms, /api/equipment, /api/reservations)
├── dto/          # Entrées validées et réponses plates
└── exception/    # Exceptions métier et @RestControllerAdvice
src/main/resources/application.properties
src/test/java/com/example/demo/  # Tests CRUD, authentification, catalogue et sécurité RBAC
docs/schema.sql                  # Schéma PostgreSQL de référence
```

## Base de données

Neuf tables métier et sécurité (plus `flyway_schema_history` sous PostgreSQL / Flyway) :

| Table | Rôle |
| --- | --- |
| `users` | Comptes et rôles (`STUDENT`, `STAFF`, `ADMIN`) |
| `rooms` | Salles (`code`, `name`, `building`, `capacity`, `is_active`) |
| `equipments` | Référentiel des équipements (`VARCHAR(255)`, V10) |
| `room_equipments` | Association salle ↔ équipement |
| `reservations` | Réservations et historique (annulation, révocation) |
| `auth_sessions` | Sessions opaques et sessions JWT (`session_id`, `session_type`, `revoked_at`, V2/V8) |
| `login_attempts` | Suivi persistant des échecs consécutifs de connexion (V7) |
| `refresh_token_families` | Familles de Refresh Tokens et durée maximale absolue (V9) |
| `refresh_tokens` | Générations de Refresh Tokens avec détection de rejeu (V9) |

Par défaut, H2 utilise le fichier `./data/smartcampus`, relatif au répertoire de lancement. Hibernate utilise `spring.jpa.hibernate.ddl-auto=update` ; `spring.jpa.open-in-view=false` oblige les services à lire les relations dans leurs transactions.

Les tests activent le profil `test`, utilisent une **base H2 en mémoire** (`jdbc:h2:mem:smartcampus-test`) et recréent leur schéma avec `create-drop`.

Spring Boot accepte les variables standard pour pointer vers PostgreSQL :

| Variable | Exemple |
| --- | --- |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5432/smartcampus` |
| `SPRING_DATASOURCE_USERNAME` | `smartcampus` |
| `SPRING_DATASOURCE_PASSWORD` | Mot de passe de la base |

Le schéma PostgreSQL complet, avec la contrainte d'exclusion `no_overlapping_reservations` (anti double-réservation), se trouve dans `docs/schema.sql`.

### PostgreSQL : migrations Flyway (SC-196, SC-4, SC-187)

Avec le profil Spring `postgres`, le schéma est piloté **uniquement par Flyway** (`src/main/resources/db/migration/`, **V1 à V10**) et Hibernate passe en `ddl-auto=validate`. Flyway est désactivé par défaut, donc H2 et les tests rapides ne changent pas. Les migrations couvrent les tables métier, `auth_sessions` (évoluée en V8 avec `session_id`, `session_type`, `revoked_at`), `login_attempts` (V7), `refresh_token_families` et `refresh_tokens` (V9), l'alignement de `equipments.name` à `VARCHAR(255)` (V10), ainsi que les contraintes d'unicité, de rôles, de capacité, de durée exacte de 168 h et la contrainte d'exclusion `no_overlapping_reservations` (`btree_gist`, intervalles semi-ouverts `[début, fin[`, uniquement pour les réservations `CONFIRMED`).

```bash
SPRING_PROFILES_ACTIVE=postgres
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/smartcampus
SPRING_DATASOURCE_USERNAME=<utilisateur>
SPRING_DATASOURCE_PASSWORD=<mot de passe>
```

Une base PostgreSQL existante (créée par Hibernate ou par `docs/schema.sql`) est **refusée** par Flyway tant qu'elle n'a pas été adoptée explicitement (pré-vérification en lecture seule via `precheck-existing-database.sql`, puis baseline à la version 1 pour les bases compatibles, ou sauvegarde/restauration logique pour un schéma Hibernate post-V7). Il n'y a aucun `baseline-on-migrate` implicite et `flyway clean` est désactivé. Procédure complète (base vide, adoption, sauvegarde/restauration et diagnostic) : [`docs/database-migrations.md`](docs/database-migrations.md). `docs/schema.sql` est conservé uniquement comme schéma de référence documentaire et n'est plus monté dans `/docker-entrypoint-initdb.d/`.

### Tests : H2 et PostgreSQL 17

```powershell
.\mvnw.cmd -B clean verify                  # tests H2 uniquement, sans Docker
.\mvnw.cmd -B clean verify -Ppostgres-it    # + tests PostgreSQL 17 (Testcontainers, Docker requis)
```

Les classes `*PostgresIT` (Failsafe, profil `postgres-it`) valident les migrations, l'adoption d'une base existante, l'authentification, le catalogue et les réservations (durée, chevauchement, concurrence) sur un vrai PostgreSQL 17 jetable. Sans Docker, ce profil échoue explicitement. Détails : [`docs/postgresql-integration-tests.md`](docs/postgresql-integration-tests.md).

## Docker et Docker Compose

Le build Docker est **multi-stage et 100 % autonome depuis les sources** (`backend/Dockerfile`, JDK 21 pour la compilation et les 232 tests H2, JRE 21 Alpine non-root `10001:10001` en lecture seule pour l'exécution) : aucun JAR précompilé sur le poste n'est requis.

Depuis la racine du dépôt (PowerShell) :

```powershell
Copy-Item .env.example .env   # puis renseigner POSTGRES_PASSWORD
$env:DOCKER_BUILDKIT = '1'
$env:VCS_REF = (git rev-parse --short HEAD)
$env:BUILD_DATE = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
$env:SMARTCAMPUS_IMAGE_TAG = "sha-$($env:VCS_REF)"

docker compose build
docker compose up -d
docker compose logs -f api
```

Contrôle automatisé de sécurité et de conformité de l'image :

```powershell
.\backend\scripts\verify-docker-image.ps1 -Image "smartcampus-backend:sha-$(git rev-parse --short HEAD)"
```

`compose.yaml` démarre **PostgreSQL 17** (volume persistant `postgres_data`, sans montage `schema.sql`) et l'**API** (`read_only: true`, `tmpfs /tmp`, `cap_drop: [ALL]`, `no-new-privileges:true`) exposée sur `http://localhost:8080` avec **`SPRING_PROFILES_ACTIVE=${SPRING_PROFILES_ACTIVE:-postgres}`** :
- Sur une base vide, Flyway applique automatiquement les migrations **V1 à V10** (extension `btree_gist`, contrainte anti-chevauchement `no_overlapping_reservations`, 9 tables métier/sécurité) puis Hibernate valide le schéma (`ddl-auto=validate`).
- Le profil `demo` et le mode JWT restent **désactivés par défaut** (pour charger volontairement les données de démonstration en local : définir `SPRING_PROFILES_ACTIVE=postgres,demo` dans `.env`).
- Le service `api` attend que PostgreSQL soit `healthy` (`pg_isready -h 127.0.0.1`) et expose son propre healthcheck sur `/actuator/health/readiness` (via `wget` natif, sans paquet OS additionnel).
- Si un volume `postgres_data` historique existait avant l'activation de Flyway, **ne jamais le supprimer** : suivre la procédure de sauvegarde et d'adoption de [`docs/database-migrations.md`](docs/database-migrations.md).
- Guide complet (architecture multi-stage, contexte Docker, stratégie de tags Git SHA, durcissement et dépannage) : [`docs/docker/README.md`](../../docs/docker/README.md).

## Données et comptes de démonstration (`SC-26`)

Des comptes de test (`STUDENT`, `STAFF`, `ADMIN`) et un jeu de données de référence universitaire réaliste (**4 bâtiments**, **12 salles** dont **10 actives** et **2 désactivées**, **9 équipements** et leurs associations, **sans réservation artificielle**) peuvent être initialisés au démarrage de manière strictement opt-in, transactionnelle, idempotente et non destructive :

- Activation H2 locale : profil `demo` (`.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=demo"`).
- Activation PostgreSQL 17 + Flyway : profils conjoints `postgres,demo` (`SPRING_PROFILES_ACTIVE=postgres,demo`). Le schéma reste piloté exclusivement par Flyway (`V1` à `V10`) et `ddl-auto=validate` ; les données de démonstration ne modifient jamais les migrations structurelles et ne sont jamais chargées en production.
- Activation par variable : `SMARTCAMPUS_DEMO_SEED=true` est l'**interrupteur global** (`false` désactive toujours comptes **et** données de référence, même sous le profil `demo`) ; `SMARTCAMPUS_DEMO_REFERENCE_DATA_SEED=false` est une option secondaire permettant de désactiver uniquement les salles/équipements.
- Comportement au redémarrage : idempotent par clés naturelles (`equipments.name`, `(rooms.building, rooms.code)`), aucune donnée supprimée, aucune modification manuelle écrasée (les limites en cas de renommage de clé naturelle sont documentées dans [`docs/demo-comptes.md`](docs/demo-comptes.md)).
- Détail complet (bâtiments, salles, équipements, variables et garanties d'idempotence) : [`docs/demo-comptes.md`](docs/demo-comptes.md).

## Endpoints et matrice des autorisations (RBAC)

Les collections retournent des tableaux JSON sans pagination. `{id}` est un **UUID**.

Toutes les règles ci-dessous sont appliquées côté serveur dans `SecurityConfig.java` avec des sessions opaques (`Authorization: Bearer <jeton>` obtenu via `POST /api/auth/login`) et une politique **refus par défaut (`anyRequest().denyAll()`)** pour toute route ou méthode HTTP non explicitement autorisée. Les dispatches internes Spring (`DispatcherType.ERROR`) restent autorisés afin de préserver les réponses d'erreur standard sans exposer `/error` en accès direct.

| Ressource / Route | Méthodes HTTP | Accès autorisé | Anonyme | `STUDENT` / `STAFF` | `ADMIN` |
| --- | --- | --- | --- | --- | --- |
| `/api/auth/login` | `POST` | Public *(CSRF en mode JWT)* | `200` / `400` / `401` / `403` | `200` | `200` |
| `/api/auth/csrf` *(mode JWT)* | `GET` | Public *(refusé en mode opaque)* | `200` | `200` | `200` |
| `/api/auth/refresh` *(mode JWT)* | `POST` | Cookie `HttpOnly` + CSRF *(refusé en mode opaque)* | `200` / `401` / `403` | `200` / `401` | `200` / `401` |
| `/actuator/health`, `/actuator/health/liveness`, `/actuator/health/readiness` | `GET`, `HEAD` | Public *(statut minimal uniquement, jamais `/actuator/**`)* | `200` / `503` | `200` / `503` | `200` / `503` |
| `/api/auth/me` | `GET` | Authentifié | `401` | `200` | `200` |
| `/api/auth/logout` | `POST` | Authentifié *(ou cookie refresh + CSRF en mode JWT)* | `401` / `204` | `204` | `204` |
| `/api/admin/**` (dont `/api/admin/users`) | Toutes | `ROLE_ADMIN` | `401` | `403` | `200` |
| `/api/admin/rooms` | `GET`, `HEAD` | `ROLE_ADMIN` | `401` | `403` | `200` / `400` |
| `/api/admin/rooms` | `POST` | `ROLE_ADMIN` | `401` *(ou `403` sans CSRF en mode JWT)* | `403` | `201` / `400` / `404` / `409` |
| `/api/admin/rooms/{id}` | `PATCH` | `ROLE_ADMIN` | `401` *(ou `403` sans CSRF en mode JWT)* | `403` | `200` / `400` / `404` / `409` |
| `/api/admin/reservations` | `GET`, `HEAD` | `ROLE_ADMIN` | `401` | `403` | `200` / `400` |
| `/api/users`, `/api/users/{id}` | `GET`, `HEAD` | `ROLE_ADMIN` | `401` | `403` | `200` / `404` |
| `/api/users` | `POST` | `ROLE_ADMIN` | `401` | `403` | `201` / `400` / `409` |
| `/api/users/{id}` | `PUT` | `ROLE_ADMIN` | `401` | `403` | `200` / `400` / `404` / `409` |
| `/api/users/{id}` | `DELETE` | `ROLE_ADMIN` | `401` | `403` | `204` / `404` / `409` |
| `/api/rooms`, `/api/rooms/{id}`, `/api/rooms/{id}/availability` | `GET`, `HEAD` | Authentifié | `401` | `200` / `400` / `404` | `200` / `400` / `404` |
| `/api/rooms` | `POST` | `ROLE_ADMIN` | `401` | `403` | `201` / `400` / `404` / `409` |
| `/api/rooms/{id}` | `PUT` | `ROLE_ADMIN` | `401` | `403` | `200` / `400` / `404` / `409` |
| `/api/rooms/{id}` | `DELETE` | `ROLE_ADMIN` | `401` | `403` | `204` / `404` / `409` |
| `/api/equipment`, `/api/equipment/{id}` | `GET`, `HEAD` | Authentifié | `401` | `200` / `404` | `200` / `404` |
| `/api/equipment` | `POST` | `ROLE_ADMIN` | `401` | `403` | `201` / `400` / `409` |
| `/api/equipment/{id}` | `PUT` | `ROLE_ADMIN` | `401` | `403` | `200` / `400` / `404` / `409` |
| `/api/equipment/{id}` | `DELETE` | `ROLE_ADMIN` | `401` | `403` | `204` / `404` / `409` |
| `/api/reservations`, `/api/reservations/{id}` | `GET`, `HEAD` | Authentifié (propres réservations ou `ADMIN`) | `401` | `200` / `403` / `404` | `200` / `404` |
| `/api/reservations/me` | `GET`, `HEAD` | Authentifié (propres réservations, y compris `ADMIN`) | `401` | `200` | `200` |
| `/api/reservations` | `POST` | Authentifié (titulaire déduit du jeton) | `401` | `201` / `400` / `409` | `201` / `400` / `409` |
| `/api/reservations/{id}/cancel` | `PATCH` | Titulaire uniquement (avant fin) | `401` | `200` / `403` / `409` | `200` (si titulaire) / `403` |
| `/api/admin/reservations/{id}/revoke` | `PATCH` | `ROLE_ADMIN` (avant fin) | `401` | `403` | `200` / `400` / `404` / `409` |
| `/api/reservations/{id}` *(supprimé)* | `PUT`, `DELETE` | `denyAll()` | `401` | `403` | `403` |
| Toute autre route ou méthode HTTP | Toutes | `denyAll()` | `401` | `403` | `403` |

### Réponses de sécurité (`401` et `403`)

Les refus de sécurité retournent le format JSON standard (`timestamp`, `status`, `error`, `message`, `path`, `details`) sans jamais exposer `passwordHash`, les jetons ni la pile d'exécution :

- **`401 Unauthorized`** :
  - Jeton absent sur une route protégée (`Authentification requise : fournissez un jeton Bearer valide.`).
  - En-tête `Authorization` mal formé, par exemple `Basic ...` (`Format d'authentification invalide : utilisez « Authorization: Bearer <jeton> ».`).
  - Jeton inconnu, expiré ou révoqué via `POST /api/auth/logout` (`Session invalide ou expirée. Veuillez vous reconnecter.`).
  - Identifiants incorrects sur `POST /api/auth/login`.
- **`403 Forbidden`** :
  - Utilisateur authentifié (`STUDENT` ou `STAFF`) appelant une route réservée à `ADMIN` (`Accès refusé : vous n'avez pas les droits nécessaires pour cette opération.`).
  - Compte désactivé (`Ce compte est désactivé. Contactez l'administration.`).
  - Utilisateur authentifié appelant une route ou méthode refusée par la politique par défaut `denyAll()`.

### Cycle de vie et sécurité des réservations (`SC-192`, `SC-29` à `SC-43`)

Le contrôle de propriété côté serveur, la déduction exclusive du titulaire (`userId`) et du révocateur (`revokedBy`) depuis le principal authentifié, le statut dérivé `COMPLETED`, la conservation de l'historique (suppression de `PUT` et `DELETE` sur `/api/reservations/{id}`) et le verrouillage pessimiste transactionnel sont détaillés dans [`docs/reservations-security.md`](docs/reservations-security.md).

### Catalogue, recherche avancée, fiche détaillée et disponibilité des salles (`SC-22`, `SC-24`, `SC-25`)

#### Catalogue et recherche filtrée (`GET /api/rooms` — `SC-22`, `SC-24`)

`GET /api/rooms` (**DTO de liste**, `RoomCatalogueResponse`) retourne uniquement les salles **actives**, triées de façon déterministe par bâtiment puis code (`building ASC, code ASC`), avec `id`, `code`, `name`, `building`, `capacity` et `equipment` (liste triée de `{id, name}`, `[]` si la salle n'a aucun équipement). Il n'expose ni `active` ni `equipmentIds`. Un résultat vide retourne HTTP `200` avec `[]`.

Paramètres de requête optionnels, combinables en logique **AND** et évalués directement en base (JPA `Specification` + sous-requête `EXISTS` pour l'équipement + `@EntityGraph` en une seule requête SQL, sans doublon ni N+1) :

| Paramètre | Type | Règle d'évaluation | Validation |
| --- | --- | --- | --- |
| `name` | `String` | Recherche partielle insensible à la casse sur `room.name` (`LIKE ... ESCAPE '\'`, jokers `%`/`_`/`\` échappés). | `trim()`, vide/blanc ignoré, max 120 car. (`400` au-delà). |
| `building` | `String` | Correspondance exacte insensible à la casse sur `room.building`. | `trim()`, vide/blanc ignoré, max 120 car. (`400` au-delà). |
| `minCapacity` | `Integer` | Capacité minimale inclusive (`capacity >= minCapacity`). | Entier strictement positif (`>= 1`, `400` sinon). |
| `equipmentId` | `UUID` | Présence de l'équipement via `EXISTS` ; **tous** les équipements de chaque salle retenue restent retournés. | UUID valide (`400` si mal formé ; UUID inconnu → `200 []`). |

Exemple de requête combinée :

```http
GET /api/rooms?name=lab&building=A&minCapacity=30&equipmentId=6d2b6c20-8a5c-4c0f-9a21-6c8f3c6a7d10
Authorization: Bearer <jeton>
```

Exemple de réponse (`200 OK`) :

```json
[
  {
    "id": "a07d627e-b812-4d24-868a-974d8ee6dbbf",
    "code": "A101",
    "name": "Labo IA",
    "building": "A",
    "capacity": 30,
    "equipment": [
      { "id": "6d2b6c20-8a5c-4c0f-9a21-6c8f3c6a7d10", "name": "HDMI" },
      { "id": "2c8d1f45-1a11-4d4a-9b30-881234567890", "name": "Projecteur" }
    ]
  }
]
```

#### Fiche détaillée d'une salle (`GET /api/rooms/{id}` — `SC-25` / `SC-87`)

`GET /api/rooms/{id}` (**DTO de détail**, `RoomResponse`) reste disponible y compris pour une salle désactivée (`active: false`) et conserve `equipmentIds` (rétro-compatibilité stricte) tout en exposant `equipments` (liste triée de `{id, name}` `EquipmentSummary`, `[]` si aucun équipement) chargée en une seule requête SQL via `@EntityGraph`.

Exemple de réponse (`200 OK`) :

```json
{
  "id": "a07d627e-b812-4d24-868a-974d8ee6dbbf",
  "code": "A101",
  "name": "Labo IA",
  "building": "A",
  "capacity": 30,
  "active": true,
  "equipmentIds": [
    "2c8d1f45-1a11-4d4a-9b30-881234567890",
    "6d2b6c20-8a5c-4c0f-9a21-6c8f3c6a7d10"
  ],
  "equipments": [
    { "id": "6d2b6c20-8a5c-4c0f-9a21-6c8f3c6a7d10", "name": "HDMI" },
    { "id": "2c8d1f45-1a11-4d4a-9b30-881234567890", "name": "Projecteur" }
  ]
}
```

#### Consultation de disponibilité sur 168 h (`GET /api/rooms/{id}/availability?startAt={ISO-8601}` — `SC-25` / `SC-88`)

Opération strictement en **lecture seule** (ne crée aucune réservation et ne garantit pas l'acceptation d'une réservation ultérieure en cas de concurrence ; les verrous pessimistes et la contrainte PostgreSQL `no_overlapping_reservations` restent appliqués lors de `POST /api/reservations`).

- Paramètre obligatoire `startAt` : date ISO 8601 avec fuseau horaire (`Z`, `+02:00`, `-05:00`, etc.), normalisée en UTC (`Instant`). Retourne `400 Bad Request` si absent, mal formé, sans fuseau horaire ou strictement antérieur à `Instant.now(clock)`.
- Fenêtre vérifiée : intervalle semi-ouvert `[startAt, endAt)` avec `endAt = startAt + 168 heures` exactes.
- Seules les réservations `CONFIRMED` chevauchant `[startAt, endAt)` bloquent la salle ; les réservations `CANCELLED` ou `REVOKED` et les intervalles exactement adjacents (`endAt == nextStartAt`) laissent la salle libre.
- États retournés (`RoomAvailabilityStatus`) :
  - `AVAILABLE` (`available: true`) : salle active sans chevauchement `CONFIRMED`.
  - `OCCUPIED` (`available: false`) : salle active avec au moins une réservation `CONFIRMED` qui chevauche (aucune donnée personnelle ni identifiant de réservation exposé).
  - `UNAVAILABLE` (`available: false`) : salle désactivée (`active: false`), non réservable.
- Retourne `404 Not Found` si la salle n'existe pas, `401 Unauthorized` si anonyme.

Exemple de requête :

```http
GET /api/rooms/a07d627e-b812-4d24-868a-974d8ee6dbbf/availability?startAt=2027-01-10T08:00:00Z
Authorization: Bearer <jeton>
```

Exemple de réponse (`200 OK`) :

```json
{
  "roomId": "a07d627e-b812-4d24-868a-974d8ee6dbbf",
  "startAt": "2027-01-10T08:00:00Z",
  "endAt": "2027-01-17T08:00:00Z",
  "available": true,
  "status": "AVAILABLE"
}
```

### Administration sécurisée des salles (`SC-40`, `SC-41`, `SC-197`)

Les routes d'administration dédiées des salles sont exposées sous `/api/admin/rooms` (protégées exclusivement pour `ROLE_ADMIN` par `/api/admin/**`) et réutilisent la logique métier transactionnelle de `RoomService` sans duplication. Les routes historiques `/api/rooms` (`POST`), `/api/rooms/{id}` (`PUT`, `DELETE`) restent conservées et strictement rétro-compatibles (avec le même verrouillage pessimiste sur `PUT` et `DELETE`).

#### Consultation administrative de toutes les salles (`GET /api/admin/rooms` — `SC-197`)

Permet aux administrateurs de lister et filtrer **toutes** les salles (actives **et** désactivées) afin de retrouver, modifier ou réactiver une salle, sans jamais modifier le catalogue utilisateur (`GET /api/rooms` retourne toujours exclusivement les salles actives et ignore tout paramètre `active`).

- **Accès** : `ADMIN` uniquement (`401 Unauthorized` si anonyme, `403 Forbidden` pour `STUDENT` et `STAFF`, `200 OK` pour `ADMIN` ; `HEAD` autorisé pour `ADMIN`).
- **Paramètres optionnels combinables en logique AND** (évalués directement en base via `RoomSpecifications.adminRoomsMatching` + `@EntityGraph(attributePaths = "equipment")`, sans N+1 ni doublon) :

| Paramètre | Type | Règle d'évaluation | Validation |
| --- | --- | --- | --- |
| `active` | `Boolean` | Absent : actives et inactives ; `true` : actives uniquement ; `false` : désactivées uniquement. | Booléen valide (`true`/`false`), `400` sinon. |
| `name` | `String` | Recherche partielle insensible à la casse sur `room.name` (`LIKE ... ESCAPE '\'`, jokers `%`/`_`/`\` échappés). | `trim()`, vide/blanc ignoré, max 120 car. (`400` au-delà). |
| `building` | `String` | Correspondance exacte insensible à la casse sur `room.building`. | `trim()`, vide/blanc ignoré, max 120 car. (`400` au-delà). |

- **Tri déterministe** : `building ASC, code ASC, id ASC`.
- **Réponse (`List<RoomResponse>`)** : inclut `active`, `equipmentIds` et `equipments` triés de façon déterministe (`[]` si la salle n'a aucun équipement ou si aucun résultat ne correspond).

Exemples de requêtes :

```http
GET /api/admin/rooms
GET /api/admin/rooms?active=false
GET /api/admin/rooms?active=false&building=A
GET /api/admin/rooms?name=lab
Authorization: Bearer <jeton-admin>
```

Exemple de réponse (`200 OK`) :

```json
[
  {
    "id": "a07d627e-b812-4d24-868a-974d8ee6dbbf",
    "code": "A999",
    "name": "Labo IA Inactif",
    "building": "A",
    "capacity": 50,
    "active": false,
    "equipmentIds": [
      "6d2b6c20-8a5c-4c0f-9a21-6c8f3c6a7d10"
    ],
    "equipments": [
      { "id": "6d2b6c20-8a5c-4c0f-9a21-6c8f3c6a7d10", "name": "HDMI" }
    ]
  }
]
```

#### Création administrative (`POST /api/admin/rooms` — `SC-40`)

- **Accès** : `ADMIN` uniquement (`401 Unauthorized` si anonyme en mode opaque ou avec CSRF valide / Bearer invalide en mode JWT ; `403 Forbidden` pour `STUDENT` et `STAFF`).
- **DTO d'entrée (`RoomRequest`)** :
  - `code` : obligatoire, normalisé (`trim`), non vide, 1 à 30 caractères.
  - `name` : obligatoire, normalisé (`trim`), non vide, 1 à 120 caractères.
  - `building` : obligatoire, normalisé (`trim`), non vide, 1 à 120 caractères.
  - `capacity` : entier obligatoire strictement positif (`> 0`).
  - `equipmentIds` : tableau JSON d'UUID obligatoire (utiliser `[]` pour aucun équipement ; un élément `null` renvoie `400`, un UUID inexistant renvoie `404`).
  - `active` : booléen optionnel, **`true` par défaut** à la création (correspond à la colonne SQL `rooms.is_active`).
- **Unicité & atomicité** : le couple `(building, code)` est unique (`409 Conflict` sur doublon, y compris après `trim`, garanti en PostgreSQL par `uq_rooms_building_code`) ; un même `code` est autorisé dans deux bâtiments distincts. Toute erreur (`400`, `404`, `409`) annule intégralement la transaction sans aucune persistance partielle dans `rooms` ni `room_equipments`.
- **Réponse** : HTTP `201 Created`, en-tête `Location: /api/rooms/{id}` et corps `RoomResponse` (`id`, `code`, `name`, `building`, `capacity`, `active`, `equipmentIds`, `equipments` triés de manière déterministe). La salle active créée est immédiatement visible dans `GET /api/rooms`.

Exemple de requête (`POST /api/admin/rooms`) :

```json
{
  "code": "A101",
  "name": "Laboratoire informatique",
  "building": "A",
  "capacity": 30,
  "equipmentIds": []
}
```

#### Modification partielle, désactivation et réactivation (`PATCH /api/admin/rooms/{id}` — `SC-41`)

- **Accès** : `ADMIN` uniquement (`401` anonyme, `403` `STUDENT` / `STAFF`).
- **DTO dédié (`RoomPatchRequest`)** : modification partielle véritable basée sur le suivi explicite de présence de chaque champ JSON :
  - **Champ absent** : la valeur existante en base est conservée intacte.
  - **Champ explicitement `null`** (ex. `{"name": null}`, `{"active": null}`, `{"equipmentIds": null}`) : **rejeté en HTTP `400 Bad Request`**, car aucune colonne métier de `rooms` n'est nullable en base. Pour retirer tous les équipements, envoyer `{"equipmentIds": []}`.
  - **Corps vide `{}`** : rejeté en HTTP `400 Bad Request` (au moins un champ doit être fourni).
  - **Propriété inconnue** (ex. `id`, `is_active`, champ non déclaré) : rejetée en HTTP `400 Bad Request` (`spring.jackson.deserialization.fail-on-unknown-properties=true`).
  - **Convention JSON / SQL** : le champ JSON est `active` (cohérent avec `RoomRequest` et `RoomResponse`) et correspond à la colonne SQL `rooms.is_active`.
- **Validation & codes HTTP** :
  - `200 OK` : salle mise à jour (`RoomResponse`).
  - `400 Bad Request` : corps vide, valeur `null` explicite, champ texte vide ou dépassant sa longueur maximale (`code ≤ 30`, `name ≤ 120`, `building ≤ 120`), `capacity ≤ 0`, `equipmentIds` contenant `null`, UUID mal formé ou propriété inconnue.
  - `404 Not Found` : salle `{id}` inexistante ou identifiant d'équipement inexistant (transaction annulée sans modification partielle).
  - `409 Conflict` : doublon `(building, code)` avec une autre salle après modification (conserver son propre `(building, code)` est autorisé).
- **Exemples JSON (`PATCH /api/admin/rooms/{id}`)** :

```json
// Modification de capacité seule (code, name, building, active et equipmentIds préservés)
{ "capacity": 50 }

// Suppression de toutes les associations d'équipements
{ "equipmentIds": [] }

// Désactivation (met rooms.is_active = false)
{ "active": false }

// Réactivation (met rooms.is_active = true)
{ "active": true }
```

- **Règles métier de désactivation (`active: false`)** :
  - La salle disparaît immédiatement du catalogue actif (`GET /api/rooms`) et de tous les résultats de recherche filtrée.
  - Sa fiche détaillée (`GET /api/rooms/{id}`) reste consultable et retourne `active: false`.
  - Sa disponibilité (`GET /api/rooms/{id}/availability`) retourne `UNAVAILABLE` (`available: false`).
  - Toute nouvelle tentative de réservation (`POST /api/reservations`) est refusée en HTTP `400 Bad Request`.
  - **Préservation stricte de l'existant** : les réservations `CONFIRMED` déjà en place restent confirmées, l'historique (`CANCELLED`, `REVOKED`) reste intact ; aucune annulation automatique, aucune révocation automatique et aucune suppression physique n'est effectuée.
- **Règles métier de réactivation (`active: true`)** :
  - La salle réapparaît immédiatement dans le catalogue actif et les recherches filtrées.
  - Sa disponibilité est recalculée normalement (`OCCUPIED` sur toute période chevauchée par une réservation `CONFIRMED` conservée, `AVAILABLE` ailleurs).
  - Les réservations `CONFIRMED` existantes continuent de bloquer leurs périodes (`409 Conflict` sur chevauchement).
- **Cohérence transactionnelle et concurrence (`SELECT ... FOR UPDATE`)** :
  - `RoomService.patch`, `RoomService.update` et `RoomService.delete` acquièrent le même verrou pessimiste de ligne PostgreSQL (`RoomRepository.findByIdForUpdate`) que `ReservationService.create`.
  - Deux `PATCH` concurrents sur des champs distincts sont sérialisés sans perte de mise à jour (lost update).
  - Une désactivation et une création de réservation simultanées sont strictement ordonnées : si la réservation valide avant la désactivation, elle est conservée (`201` + `200`) ; si la désactivation valide avant la réservation, la réservation relit `is_active = false` et est refusée (`200` + `400`).

### Consultation administrative des réservations (`SC-42`, `SC-126`, `SC-128`)

`GET /api/admin/reservations` offre aux administrateurs une vue globale, filtrable et déterministe de toutes les réservations de tous les utilisateurs, y compris les réservations anciennes (`COMPLETED`), annulées (`CANCELLED`) et révoquées (`REVOKED`). Les endpoints historiques `GET /api/reservations`, `GET /api/reservations/me` et `GET /api/reservations/{id}` conservent strictement leurs contrats `ReservationResponse` existants.

- **Accès** : `ADMIN` uniquement (`401 Unauthorized` si anonyme, `403 Forbidden` pour `STUDENT` et `STAFF`, `200 OK` pour `ADMIN` ; `HEAD` autorisé pour `ADMIN`). Compatibilité complète avec les sessions opaques et JWT RS256.
- **DTO dédié (`AdminReservationResponse`)** : limite les informations personnelles du titulaire aux données nécessaires à l'administration (`userId`, `userFullName`, `userEmail`) et n'expose jamais de mot de passe, `passwordHash`, jetons, secrets de session ni entités JPA sérialisées.
- **Paramètres optionnels combinables en logique AND** (filtrage exécuté directement en SQL via `ReservationSpecifications.adminMatching` avec `@EntityGraph(attributePaths = {"room", "user", "revokedBy"})` en une seule requête SQL constante sans N+1 ni doublon) :

| Paramètre | Type | Règle d'évaluation | Validation |
| --- | --- | --- | --- |
| `roomId` | `UUID` | Réservations de la salle donnée (`room.id = roomId`). | UUID valide (`400` sinon ; inconnu → `200 []`). |
| `userId` | `UUID` | Réservations du titulaire donné (`user.id = userId`). | UUID valide (`400` sinon ; inconnu → `200 []`). |
| `status` | `ReservationStatus` | Statut persisté en base (`CONFIRMED`, `CANCELLED`, `REVOKED`). | Valeur d'énumération valide (`COMPLETED` rejeté en `400`). |
| `displayStatus` | `ReservationDisplayStatus` | Statut dérivé (`CONFIRMED`, `COMPLETED`, `CANCELLED`, `REVOKED`) calculé avec une unique capture `Instant.now(clock)` par requête. | Valeur d'énumération valide (`400` sinon). |
| `from` | `String` (ISO 8601 UTC/offset) | Borne inférieure incluse de la fenêtre semi-ouverte `[from, to)` : chevauchement `endAt > from`. | Date ISO 8601 avec fuseau horaire (`400` sinon). |
| `to` | `String` (ISO 8601 UTC/offset) | Borne supérieure exclue de la fenêtre semi-ouverte `[from, to)` : chevauchement `startAt < to`. | Date ISO 8601 avec fuseau horaire ; si `from` et `to` sont fournis, exige `from < to` (`400` si `from >= to`). |

- **Règles des statuts dérivés** : `COMPLETED` n'est jamais persisté en base ; une réservation `CONFIRMED` avec `endAt <= now` a `status: "CONFIRMED"` et `displayStatus: "COMPLETED"`, tandis qu'une réservation `CONFIRMED` avec `endAt > now` a `displayStatus: "CONFIRMED"`. `CANCELLED` et `REVOKED` conservent leur statut.
- **Tri déterministe** : `startAt DESC, createdAt DESC, id ASC`. Un ensemble vide retourne HTTP `200` avec `[]`.

Exemples de requêtes :

```http
GET /api/admin/reservations
GET /api/admin/reservations?status=CONFIRMED
GET /api/admin/reservations?displayStatus=COMPLETED
GET /api/admin/reservations?roomId=a07d627e-b812-4d24-868a-974d8ee6dbbf&from=2027-01-01T00:00:00Z&to=2027-02-01T00:00:00Z
Authorization: Bearer <jeton-admin>
```

Exemple de réponse (`200 OK`) :

```json
[
  {
    "id": "e1b9c8d2-3f4a-4b5c-8d6e-7f8a9b0c1d2e",
    "roomId": "a07d627e-b812-4d24-868a-974d8ee6dbbf",
    "roomCode": "A101",
    "roomName": "Labo IA",
    "roomBuilding": "Sciences",
    "userId": "11111111-2222-3333-4444-555555555555",
    "userFullName": "Alice Martin",
    "userEmail": "alice.martin@univ.test",
    "startAt": "2027-01-10T09:00:00Z",
    "endAt": "2027-01-17T09:00:00Z",
    "status": "CONFIRMED",
    "displayStatus": "COMPLETED",
    "createdAt": "2027-01-05T08:00:00Z",
    "cancelledAt": null,
    "revokedAt": null,
    "revokedBy": null,
    "revocationReason": null
  }
]
```

### Administration sécurisée des utilisateurs et des équipements (`SC-193`, `SC-194`)

#### Utilisateurs (`/api/users`, `/api/users/{id}`, `/api/admin/users` — `SC-193`)

- **Autorisations** : accès réservé exclusivement au rôle `ADMIN` (`401` si anonyme, `403` pour `STUDENT` et `STAFF`, y compris pour lire, modifier ou supprimer leur propre compte via `/api/users/{id}`). La consultation du profil personnel reste disponible via `GET /api/auth/me`.
- **DTO** :
  - Entrée création (`UserCreateRequest`) : `email`, `password`, `fullName`, `role`, `active` (optionnel, défaut `true`).
  - Entrée mise à jour (`UserUpdateRequest`) : `email`, `password` (optionnel ; omis ou `null` conserve le mot de passe courant), `fullName`, `role`, `active` (optionnel).
  - Sortie (`UserResponse`) : `id`, `email`, `fullName`, `role`, `active`, `createdAt`. `passwordHash` et `password` ne sont jamais exposés dans les réponses JSON et sont masqués dans `toString()`.
- **Validation & unicité** : `email` et `fullName` sont normalisés par suppression des espaces en bordure (`trim`) avant validation (`email` valide ≤ 255 car., `fullName` non vide ≤ 150 car., `role` ∈ `{STUDENT, STAFF, ADMIN}`, `password` non blanc de 8 caractères à 72 octets UTF-8). L'unicité de l'e-mail est **insensible à la casse** (`409 Conflict` sur doublon en création ou mise à jour, garanti en base par `uq_users_email_ci`).
- **Révocation immédiate et désactivation** : la désactivation (`active: false`), le changement de mot de passe ou le changement de rôle via `PUT /api/users/{id}` révoquent immédiatement et définitivement toutes les sessions actives du compte (mode sessions opaques **et** mode JWT RS256 + familles/Refresh Tokens) sans affecter les sessions des autres utilisateurs (détail dans [`docs/authentication-security.md`](docs/authentication-security.md)). Après désactivation, toute nouvelle connexion est refusée en `403 Forbidden` et une réactivation ultérieure ne ressuscite pas les jetons révoqués.
- **Intégrité de suppression** : `DELETE /api/users/{id}` retourne `409 Conflict` sans altérer la base ni les sessions si l'utilisateur est référencé par au moins une réservation comme titulaire (`user_id`) ou comme administrateur révocateur (`revoked_by`). Dans le cas contraire, ses sessions et Refresh Tokens sont révoqués puis purgés avant la suppression (`204 No Content`).

#### Équipements (`/api/equipment`, `/api/equipment/{id}` — `SC-194`)

- **Autorisations** : lecture (`GET`, `HEAD`) ouverte à tout utilisateur authentifié (`STUDENT`, `STAFF`, `ADMIN`) ; mutations (`POST`, `PUT`, `DELETE`) réservées au rôle `ADMIN` (`401` si anonyme, `403` pour `STUDENT`/`STAFF`).
- **DTO** : `EquipmentRequest` (`name`) en entrée, `EquipmentResponse` (`id`, `name`) en sortie — aligné avec `EquipmentSummary` (`id`, `name`) du catalogue `SC-22` et son tri déterministe `SC-83` (tri insensible à la casse puis sensible à la casse puis UUID : `HDMI` précède toujours `hdmi`).
- **Validation & unicité** : `name` est normalisé par suppression des espaces en bordure (`trim`) avant validation ; il est obligatoire (non vide) et limité à **255 caractères** (`400 Bad Request` si vide ou > 255 car., aligné en base PostgreSQL via la migration `V10`). L'unicité s'applique **après normalisation des espaces** et est **sensible à la casse** (`uq_equipments_name`) : `HDMI` et `hdmi` coexistent, tandis que `"  HDMI  "` et `"HDMI"` déclenchent `409 Conflict` sans modification en base.
- **Intégrité de suppression** : `DELETE /api/equipment/{id}` retourne `409 Conflict` sans modification en base lorsqu'un équipement est encore associé à au moins une salle (`room_equipments` / `existsByEquipment_Id`), et `204 No Content` sinon.

| Statut HTTP | Signification |
| --- | --- |
| `200` | Lecture, connexion ou modification réussie |
| `201` | Création réussie ; l'en-tête `Location` indique la ressource |
| `204` | Suppression ou déconnexion réussie, sans corps |
| `400` | Entrée invalide, JSON illisible, début dans le passé ou salle/compte désactivé |
| `401` | Authentification absente, mal formée, invalide, expirée ou révoquée |
| `403` | Rôle insuffisant, compte désactivé ou route/méthode interdite |
| `404` | Ressource ou identifiant de relation inexistant (pour un utilisateur autorisé) |
| `409` | Unicité en conflit, chevauchement de réservation, ou suppression empêchée par une relation |

## Règles métier

- Une réservation dure **exactement 7 jours** : `endAt` est calculé à partir de `startAt` (+168 h).
- La date de début ne peut pas être dans le passé.
- Seules une **salle active** et un **compte actif** peuvent être réservés.
- Une salle ne peut pas avoir deux réservations `CONFIRMED` qui se chevauchent (réponse `409`).
- Une annulation passe le statut à `CANCELLED` et renseigne `cancelledAt`.
- Une révocation passe le statut à `REVOKED`, exige `revokedBy` et renseigne `revokedAt` (+ `revocationReason` facultatif).

## Contrat JSON

Les identifiants et `createdAt` sont gérés par le serveur. Les entrées ne contiennent pas de graphe d'entités imbriquées. Les champs inconnus (notamment `id`, `createdAt`, relations imbriquées) sont refusés avec `400`.

Champs obligatoires :

- Équipement : `name`, non vide, normalisé (espaces en bordure retirés), borné à 255 caractères et unique (sensible à la casse : `HDMI` ≠ `hdmi`).
- Salle : `code`, `name`, `building`, `capacity` strictement positive et `equipmentIds` (tableau, éventuellement vide). Le `code` est unique par bâtiment.
- Utilisateur : `email` valide (≤ 255 car., normalisé) et unique (insensible à la casse), `fullName` (≤ 150 car., normalisé), `role` et, à la création, `password` (non blanc, 8 caractères à 72 octets UTF-8 ; optionnel en mise à jour).
- Réservation : `roomId` et `startAt` uniquement (`userId` est déduit du jeton Bearer et rejeté en `400` s'il est envoyé par le client). `endAt` est calculé par le serveur (+168 h).

Valeurs de `role` : `STUDENT`, `STAFF`, `ADMIN`. Valeurs de `status` : `CONFIRMED`, `CANCELLED`, `REVOKED` (`displayStatus` ajoute `COMPLETED` à la lecture uniquement lorsque `CONFIRMED` et `endAt <= maintenant`).

Les dates utilisent `Instant` : chaînes **ISO 8601 avec fuseau horaire**, par exemple `2027-01-10T09:00:00Z`.

Exemple de création d'une réservation :

```json
{
  "roomId": "a07d627e-b812-4d24-868a-974d8ee6dbbf",
  "startAt": "2027-01-10T09:00:00Z"
}
```

La réponse ajoute `id`, `roomCode`, `roomName`, `roomBuilding`, `userId`, `endAt` (= `startAt` + 168 h), `status`, `displayStatus`, `createdAt` et les champs de révocation/annulation.

## Parcours de démonstration

Avec l'API démarrée avec le profil `demo` (voir [`docs/demo-comptes.md`](docs/demo-comptes.md)) :

```bash
B=http://localhost:8080/api
TOKEN_ADMIN=$(curl -s -X POST $B/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"admin.demo@smartcampus.test","password":"DemoAdmin123!"}' | jq -r .token)
AUTH="Authorization: Bearer $TOKEN_ADMIN"

EQ=$(curl -s -X POST $B/equipment -H "$AUTH" -H 'Content-Type: application/json' \
  -d '{"name":"Projecteur"}' | jq -r .id)
RM=$(curl -s -X POST $B/rooms -H "$AUTH" -H 'Content-Type: application/json' \
  -d "{\"code\":\"A101\",\"name\":\"A101\",\"building\":\"B1\",\"capacity\":30,\"equipmentIds\":[\"$EQ\"]}" | jq -r .id)
curl -s -X POST $B/reservations -H "$AUTH" -H 'Content-Type: application/json' \
  -d "{\"roomId\":\"$RM\",\"startAt\":\"2027-01-10T09:00:00Z\"}" | jq
```

## Vérification automatisée

- `.\mvnw.cmd -B clean verify` : compile, exécute toute la suite rapide H2 (CRUD, authentification opaque et JWT RS256, seed comptes et données de référence `SC-26`, catalogue/recherche/disponibilité, administration salles/réservations/utilisateurs/équipements, matrice RBAC globale, hash BCrypt et sondes Actuator `SC-48` via `ActuatorHealthProbesTests` et `ActuatorHealthProbesJwtTests`) et produit le JAR exécutable.
- `.\mvnw.cmd -B clean verify -Ppostgres-it` : exécute en plus la suite complète d'intégration PostgreSQL 17 (Testcontainers, Flyway `V1`–`V10`, `ddl-auto=validate`), incluant les sondes Actuator face à une coupure/reprise PostgreSQL `SC-48` (`ActuatorHealthProbesPostgresIT`), les données de référence `SC-26` (`DemoReferenceDataPostgresIT`), le parcours complet multi-utilisateurs `SC-38` (`FullUserJourneyPostgresIT`, `FullUserJourneyJwtPostgresIT`), les scénarios de régression temporels et administratifs `SC-45` (`BusinessRegressionPostgresIT`) et la robustesse au redémarrage, à l'indisponibilité temporaire de l'API, aux requêtes invalides et aux tentatives répétées `SC-59` (`ResilienceAndRobustnessPostgresIT`). Détails et garanties démontrées : [`docs/postgresql-integration-tests.md`](docs/postgresql-integration-tests.md).
- Intégration continue Jenkins (`SC-27`, `SC-28`) : pipeline déclaratif unique [`backend/demo/Jenkinsfile`](Jenkinsfile) et documentation complète (jobs, Script Path, politique de qualité PR, scénario d'échec contrôlé) dans [`docs/ci/README.md`](../../docs/ci/README.md).
