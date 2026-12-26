# SmartCampus — Authentification JWT RS256, Refresh Tokens et Sécurité Navigateur

Ce document décrit l'architecture complète d'authentification de SmartCampus (`SC-15`, `SC-186` à `SC-191`, `SC-193`), son activation contrôlée, ses contrats REST, sa protection CORS/CSRF/Cookie, son intégration future avec Next.js et sa procédure de migration depuis les sessions opaques historiques.

---

## 1. Architecture JWT RS256 & Modèle de sessions

SmartCampus supporte deux modes **mutuellement exclusifs** pilotés par `smartcampus.security.jwt.enabled` (aucun fallback silencieux entre les deux modes) :

- **Mode historique (`smartcampus.security.jwt.enabled=false`, défaut actuel)** :
  - Sessions opaques (`auth_sessions.session_type = 'OPAQUE'`, condensat SHA-256 non nul).
  - Endpoints actifs : `POST /api/auth/login`, `GET /api/auth/me`, `POST /api/auth/logout`.
  - `POST /api/auth/refresh` et `GET /api/auth/csrf` sont refusés par `denyAll()`.
- **Mode JWT RS256 (`smartcampus.security.jwt.enabled=true`)** :
  - **Access Token JWT** signé **RS256 exclusivement** (courte durée, `PT15M` par défaut), transporté via `Authorization: Bearer <jwt>`.
  - **Refresh Token opaque** généré via `SecureRandom` (256 bits d'entropie, préfixe `rt_`), stocké exclusivement sous forme d'empreinte **SHA-256** en base et transmis exclusivement par **cookie `HttpOnly`** (`sc_refresh_token`, `Path=/api/auth`).
  - **Contrôle obligatoire de session (`sid`)** : `DatabaseSessionStatusChecker` vérifie à chaque requête authentifiée que le claim `sid` correspond à une session `auth_sessions` de type `JWT`, non révoquée, non expirée et appartenant au `sub` du jeton. Le démarrage échoue explicitement si une clé ou un composant de sécurité manque.
  - **Préservation du contrat RBAC et métier** : `JwtAuthenticationResolver` résout le principal `@AuthenticationPrincipal User` et l'autorité `ROLE_STUDENT` / `ROLE_STAFF` / `ROLE_ADMIN` en cohérence stricte avec la base de données (`ReservationService`, `RoomController`, `EquipmentController`, `UserController`, `AdminController`).

### Séparation relationnelle (Flyway V7–V9)

| Table | Rôle |
| --- | --- |
| `login_attempts` (V7) | Compteur persistant des échecs consécutifs par hash SHA-256 de l'identifiant normalisé (`REQUIRES_NEW`, alerte `WARN` au 3e échec sans secret ni e-mail complet). |
| `auth_sessions` (V2, V4, V8) | Session authentifiée identifiée par `session_id` (`sid`), typée `OPAQUE` (`token_hash NOT NULL`) ou `JWT` (`token_hash IS NULL`), avec `revoked_at` pour la révocation immédiate. |
| `refresh_token_families` (V9) | Famille de Refresh Tokens liée 1:1 à `auth_sessions(session_id, user_id)`, portant la durée maximale absolue (`expires_at`, 30 jours par défaut) et l'état de révocation de la famille. |
| `refresh_tokens` (V9) | Générations successives (`generation >= 1`), `token_hash` SHA-256 unique, `consumed_at`, `revoked_at`, `replaced_by`. Les jetons consommés sont conservés pour la détection de réutilisation. |

---

## 2. Cycle de vie des sessions (Diagrammes Mermaid)

### 2.1 Connexion (`POST /api/auth/login`)

```mermaid
sequenceDiagram
    participant SPA as Navigateur / Next.js
    participant API as AuthController + SecurityConfig
    participant AUTH as AuthService
    participant DB as PostgreSQL 17

    SPA->>API: GET /api/auth/csrf
    API-->>SPA: 200 OK + Set-Cookie: XSRF-TOKEN (non-HttpOnly) + JSON token
    SPA->>API: POST /api/auth/login (Cookie: XSRF-TOKEN, Header: X-XSRF-TOKEN, JSON email/password)
    API->>API: Validation Origin + CSRF + @Valid
    API->>AUTH: loginWithSession(request)
    AUTH->>DB: Vérifie utilisateur + BCrypt (échec -> LoginAttemptStore REQUIRES_NEW)
    AUTH->>DB: Crée auth_sessions (JWT, sid) + refresh_token_families + refresh_tokens (gen 1, SHA-256)
    AUTH->>AUTH: Émet JWT RS256 (iss, aud, sub, role, sid, jti, iat, exp)
    AUTH->>DB: Réinitialise login_attempts (même transaction)
    API-->>SPA: 200 OK { token: JWT, tokenType: Bearer, expiresAt, user } + Set-Cookie: sc_refresh_token (HttpOnly)
```

### 2.2 Renouvellement et détection de réutilisation (`POST /api/auth/refresh`)

```mermaid
sequenceDiagram
    participant SPA as Navigateur / Next.js
    participant API as AuthController
    participant AUTH as AuthService + RefreshTokenPersistenceService
    participant DB as PostgreSQL 17

    SPA->>API: POST /api/auth/refresh (Cookie: sc_refresh_token + XSRF-TOKEN, Header: X-XSRF-TOKEN)
    API->>API: Validation Origin + CSRF (Access Token expiré accepté)
    API->>AUTH: refreshJwtSession(rawRefreshToken)
    AUTH->>DB: Verrous canoniques FOR UPDATE : auth_sessions -> refresh_token_families -> refresh_tokens
    alt Token déjà consommé ou révoqué (replay attack)
        AUTH->>DB: Révoque session (sid) + famille + toutes générations actives (noRollbackFor)
        AUTH-->>API: RefreshTokenReuseException (401) + audit SECURITY_EVENT
        API-->>SPA: 401 Unauthorized + Set-Cookie: sc_refresh_token="" (Max-Age=0)
    else Token valide et dans la limite absolue de famille
        AUTH->>DB: Insère génération N+1 (SHA-256, exp <= family_expires_at) + marque N consommé (replaced_by)
        AUTH->>AUTH: Émet nouveau JWT RS256 (nouveau jti, même sid)
        API-->>SPA: 200 OK { token: nouveau JWT, expiresAt, user } + Set-Cookie: sc_refresh_token (gen N+1)
    end
```

### 2.3 Déconnexion et révocation immédiate (`POST /api/auth/logout`)

```mermaid
sequenceDiagram
    participant SPA as Navigateur / Next.js
    participant API as AuthController
    participant AUTH as AuthService + RefreshTokenPersistenceService
    participant DB as PostgreSQL 17

    SPA->>API: POST /api/auth/logout (Header: Bearer JWT [ou expiré], Cookie: sc_refresh_token + XSRF-TOKEN, Header: X-XSRF-TOKEN)
    API->>API: Validation Origin + CSRF
    API->>AUTH: logoutJwtSession(validatedJwtOrNull, refreshCookieOrNull)
    AUTH->>DB: Verrous canoniques : auth_sessions -> refresh_token_families -> refresh_tokens
    AUTH->>DB: Révoque session (sid) + famille + générations actives
    API-->>SPA: 204 No Content + Set-Cookie: sc_refresh_token="" (Max-Age=0)
    Note over SPA,DB: Tout appel ultérieur avec le JWT (même non expiré) échoue immédiatement en 401
```

### Ordre canonique des verrous PostgreSQL (anti-deadlock)

Toutes les opérations transactionnelles acquièrent les verrous pessimistes (`FOR UPDATE`) strictement dans l'ordre :
1. `users` (`id ASC`, uniquement lors de `UserService.update` / `delete`)
2. `auth_sessions` (`session_id` ou `user_id ORDER BY id ASC`, `SKIP LOCKED` pour le nettoyage)
3. `refresh_token_families` (`id` / `session_id` ou `user_id ORDER BY id ASC`)
4. `refresh_tokens` (`id` ou `family_id`)

---

## 3. Configuration des clés externes et variables d'environnement

Aucune clé privée n'est stockée dans le dépôt Git et aucune clé n'est générée silencieusement au démarrage.

### Génération d'une paire RSA >= 2048 bits hors dépôt (exemple OpenSSL)

```bash
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out /run/secrets/jwt-private.pem
openssl pkey -in /run/secrets/jwt-private.pem -pubout -out /run/secrets/jwt-public.pem
chmod 600 /run/secrets/jwt-private.pem
```

### Variables d'environnement principales

| Variable | Défaut | Description |
| --- | --- | --- |
| `SMARTCAMPUS_SECURITY_JWT_ENABLED` | `false` | Active le mode JWT RS256 exclusif (`true` / `false`). |
| `SMARTCAMPUS_SECURITY_JWT_ISSUER` | *(vide, requis si actif)* | Claim `iss` attendu (ex. `smartcampus-api`). |
| `SMARTCAMPUS_SECURITY_JWT_AUDIENCE` | *(vide, requis si actif)* | Claim `aud` attendu (ex. `smartcampus-clients`). |
| `SMARTCAMPUS_SECURITY_JWT_KEY_ID` | *(vide, requis si actif)* | En-tête JWS `kid` (ex. `smartcampus-rsa-2026-01`). |
| `SMARTCAMPUS_SECURITY_JWT_PRIVATE_KEY_LOCATION` | *(vide)* | Ressource externe PKCS#8 PEM (ex. `file:/run/secrets/jwt-private.pem`). Alternative : `SMARTCAMPUS_SECURITY_JWT_PRIVATE_KEY_PEM`. |
| `SMARTCAMPUS_SECURITY_JWT_PUBLIC_KEY_LOCATION` | *(vide)* | Ressource externe X.509 PEM (ex. `file:/run/secrets/jwt-public.pem`). Alternative : `SMARTCAMPUS_SECURITY_JWT_PUBLIC_KEY_PEM`. |
| `SMARTCAMPUS_SECURITY_JWT_ACCESS_TOKEN_TTL` | `PT15M` | Durée de vie des Access Tokens JWT (15 minutes). |
| `SMARTCAMPUS_SECURITY_JWT_CLOCK_SKEW` | `PT30S` | Tolérance d'horloge pour `exp` / `iat`. |
| `SMARTCAMPUS_SECURITY_REFRESH_TOKEN_TTL` | `P7D` | Durée de vie d'une génération de Refresh Token (7 jours). |
| `SMARTCAMPUS_SECURITY_REFRESH_TOKEN_FAMILY_MAX_TTL` | `P30D` | Plafond absolu d'une famille de sessions (30 jours). |
| `SMARTCAMPUS_SECURITY_COOKIE_NAME` | `sc_refresh_token` | Nom du cookie `HttpOnly` portant le Refresh Token. |
| `SMARTCAMPUS_SECURITY_COOKIE_SECURE` | `true` | Attribut `Secure` (`true` obligatoire hors développement HTTP local explicite et lorsque `SameSite=None`). |
| `SMARTCAMPUS_SECURITY_COOKIE_SAME_SITE` | `Strict` | `Strict` (recommandé), `Lax` ou `None` (`None` exige `Secure=true`). |
| `SMARTCAMPUS_SECURITY_COOKIE_PATH` | `/api/auth` | Limite strictement l'envoi du cookie aux routes `/api/auth` (les chemins trop larges comme `/` ou `/api` sont refusés au démarrage). |
| `SMARTCAMPUS_SECURITY_COOKIE_DOMAIN` | *(vide)* | Host-only par défaut (pas de `Domain` global inutile). |
| `SMARTCAMPUS_SECURITY_COOKIE_ALLOW_INSECURE_LOCAL_DEV` | `false` | Opt-in explicite requis pour autoriser `Secure=false` en développement HTTP local uniquement (refusé au démarrage en profil `prod`/`production` ou dès qu'une origine CORS non locale/HTTPS est présente). |
| `SMARTCAMPUS_SECURITY_CORS_ALLOWED_ORIGINS` | `http://localhost:3000` *(dev)* / *(vide en profil `postgres`)* | Liste blanche d'origines autorisées séparées par des virgules. Les wildcards (`*`) sont refusés au démarrage. |
| `SMARTCAMPUS_SECURITY_CLEANUP_ENABLED` | `true` | Active la tâche planifiée `AuthCleanupService`. |
| `SMARTCAMPUS_SECURITY_CLEANUP_INTERVAL` | `PT1H` | Intervalle entre deux purges automatiques. |
| `SMARTCAMPUS_SECURITY_CLEANUP_INITIAL_DELAY` | `PT5M` | Délai initial avant la première purge planifiée. |
| `SMARTCAMPUS_SECURITY_CLEANUP_EXPIRED_GRACE_PERIOD` | `PT1H` | Délai de grâce après `family_expires_at` avant suppression définitive. |
| `SMARTCAMPUS_SECURITY_CLEANUP_BATCH_SIZE` | `100` | Taille maximale d'un lot de purge `SKIP LOCKED`. |
| `SMARTCAMPUS_AUTH_LOGIN_ATTEMPTS_SECURITY_LOG_THRESHOLD` | `3` | Nombre d'échecs consécutifs déclenchant l'événement `SECURITY_AUDIT`. |
| `SMARTCAMPUS_AUTH_LOGIN_ATTEMPTS_RETENTION` | `PT24H` | Fenêtre de rétention des compteurs d'échecs de connexion. |
| `SMARTCAMPUS_AUTH_LOGIN_ATTEMPTS_MAX_ENTRIES` | `10000` | Borne maximale d'entrées dans `login_attempts`. |

> **Vérification du binding kebab-case Spring Boot 4.1.1** : toutes les variables ci-dessus (ex. `SMARTCAMPUS_SECURITY_JWT_PRIVATE_KEY_LOCATION` → `smartcampus.security.jwt.private-key-location`, `SMARTCAMPUS_SECURITY_REFRESH_TOKEN_FAMILY_MAX_TTL` → `smartcampus.security.refresh-token.family-max-ttl`, `SMARTCAMPUS_SECURITY_COOKIE_SAME_SITE` → `smartcampus.security.cookie.same-site`) sont validées par `SecurityConfigurationBindingTests` en surcharge réelle de `application.properties` et `application-postgres.properties`.

---

## 4. Contrat des endpoints d'authentification (mode JWT)

| Endpoint | Protection | Entrée | Sortie |
| --- | --- | --- | --- |
| `GET /api/auth/csrf` | Public (mode JWT uniquement) | Aucune | `200 OK` `{ headerName, parameterName, token }` + `Set-Cookie: XSRF-TOKEN` |
| `POST /api/auth/login` | Origin + CSRF | JSON `{ email, password }` | `200 OK` `LoginResponse` (`token` = JWT RS256, `tokenType: "Bearer"`, `expiresAt`, `user`) + `Set-Cookie: sc_refresh_token` (`HttpOnly`) |
| `GET /api/auth/me` | Bearer JWT RS256 + `sid` actif | `Authorization: Bearer <jwt>` | `200 OK` `UserResponse` |
| `POST /api/auth/refresh` | Origin + CSRF + Cookie `sc_refresh_token` | Aucun corps requis (fonctionne après expiration du JWT) | `200 OK` `LoginResponse` (nouveau JWT avec nouveau `jti`) + `Set-Cookie: sc_refresh_token` (génération N+1) ; `401` + suppression du cookie si invalide/expiré/rejoué |
| `POST /api/auth/logout` | Origin + CSRF + (Bearer JWT valide **ou** Cookie `sc_refresh_token` valide) | Optionnel `Authorization: Bearer <jwt>` + cookie | `204 No Content` + suppression du cookie (`Max-Age=0`) ; `401` si aucun jeton valide |

### Règles de déconnexion et d'isolation des sessions (`POST /api/auth/logout`)

| Cas | Comportement garanti |
| --- | --- |
| JWT valide (avec ou sans cookie de la même session) | Révoque immédiatement `sid` et sa famille, efface le cookie (`Max-Age=0`), retourne `204`. |
| JWT expiré + Refresh Token valide de la **même session** | Révoque `sid` et sa famille, efface le cookie (`Max-Age=0`), retourne `204`. |
| Refresh Token **expiré** ou déjà révoqué (sans JWT valide) | Rejette en `401 Unauthorized` et efface le cookie obsolète (`Max-Age=0`). |
| Refresh Token **déjà consommé** (sans JWT valide) | Détecte le rejeu (`REFRESH_TOKEN_REUSE_DETECTED`), révoque toute la famille de manière persistante (`noRollbackFor`), efface le cookie et retourne `401`. |
| JWT valide (`sidA`) + cookie d'une **autre session** (`sidB`) | Révoque **uniquement `sidA`**, préserve strictement `sidB` et ne supprime pas le cookie de `sidB`, journalise `SESSION_LOGOUT_COOKIE_MISMATCH`, retourne `204`. |
| JWT expiré (`sidA`) + cookie d'une **autre session** (`sidB`) | Rejette en `401`, ne révoque pas `sidB` et ne supprime pas son cookie (préservation stricte de l'isolation). |
| Plusieurs sessions indépendantes d'un même utilisateur | La déconnexion d'une session n'affecte jamais les autres sessions actives du compte. |

### Claims obligatoires du JWT RS256
- En-tête JWS : `alg=RS256`, `typ=JWT`, `kid=<key-id>`
- Payload : `iss`, `aud`, `sub` (UUID utilisateur), `role` (`STUDENT`/`STAFF`/`ADMIN`), `sid` (UUID session), `jti` (UUID unique par émission), `iat`, `exp`

---

## 5. Cookies, CORS, CSRF et parcours frontend Next.js

### Politique de cookies
- **Refresh Token (`sc_refresh_token`)** : `HttpOnly=true` (non modifiable), `Secure=true` hors dev local, `SameSite=Strict` par défaut, `Path=/api/auth`, pas de `Domain` global, `Max-Age` calé sur l'expiration effective du token (plafonné par la famille).
- **Jeton CSRF (`XSRF-TOKEN`)** : `HttpOnly=false` (lisible par le JS frontend pour le Double Submit Cookie), `Path=/`, `Secure` et `SameSite` alignés sur la politique cookie.
- **Recommandation stricte frontend** : ne **jamais** stocker l'Access Token ni le Refresh Token dans `localStorage` ou `sessionStorage`. Conserver l'Access Token JWT uniquement en mémoire (état React / store en RAM) et laisser le navigateur gérer le cookie `HttpOnly` de Refresh Token.

### Parcours attendu pour une SPA Next.js
1. Au chargement de l'application (ou avant le premier `POST /api/auth/*`), appeler `GET /api/auth/csrf` avec `credentials: "include"`.
2. Lire le jeton retourné (ou le cookie `XSRF-TOKEN`) et l'envoyer dans l'en-tête `X-XSRF-TOKEN` pour `POST /api/auth/login`, `POST /api/auth/refresh` et `POST /api/auth/logout` (toujours avec `credentials: "include"`).
3. Stocker le champ `token` (JWT RS256) uniquement en mémoire et l'envoyer dans `Authorization: Bearer <jwt>` sur les appels métier (`/api/rooms`, `/api/reservations`, `/api/users`, `/api/admin`, `/api/auth/me`).
4. Sur réception d'un `401` lié à l'expiration de l'Access Token, déclencher une requête unique `POST /api/auth/refresh` (`credentials: "include"`, en-tête `X-XSRF-TOKEN`), remplacer le JWT en mémoire et rejouer la requête métier. Si `refresh` répond `401`, purger l'état mémoire et rediriger vers la page de connexion.
5. À la déconnexion, appeler `POST /api/auth/logout` (`credentials: "include"`, `X-XSRF-TOKEN` et éventuellement `Authorization: Bearer <jwt>`), puis effacer le JWT en mémoire.

### Gestion des erreurs
- `400 Bad Request` : validation DTO / JSON invalide.
- `401 Unauthorized` : identifiants invalides (message générique sans révéler l'existence du compte), JWT absent/expiré/invalide/révoqué/rôle modifié, Refresh Token absent/expiré/révoqué/rejoué.
- `403 Forbidden` : compte désactivé, rôle insuffisant, origine interdite (`Origin`/`Referer` hors liste blanche), jeton CSRF manquant ou invalide.
- Aucun jeton brut, condensat SHA-256, mot de passe, clé privée ni adresse e-mail complète n'est exposé dans les réponses d'erreur ni dans les journaux.

---

## 6. Nettoyage automatique (`AuthCleanupService`)

La tâche planifiée (`smartcampus.security.cleanup.interval=PT1H`) purge de manière idempotente et sûre en multi-instances (`FOR UPDATE SKIP LOCKED`) :
- les entrées expirées de `login_attempts` (`expires_at <= now`) ;
- les sessions `OPAQUE` expirées au-delà de la période de grâce (`expires_at <= now - expiredGracePeriod`) ;
- les sessions `JWT` et familles `refresh_token_families` **définitivement expirées** (`family.expires_at <= now - expiredGracePeriod`) ainsi que leurs `refresh_tokens` (après remise à `NULL` de `replaced_by`).

Les tokens consommés d'une famille encore valide ne sont **jamais** purgés afin de préserver la détection de réutilisation sur toute la durée de vie de la famille.

---

## 7. Procédure de migration depuis le mode historique

1. Appliquer les migrations Flyway `V7`, `V8` et `V9` sur PostgreSQL 17 (aucune perte des utilisateurs ni des sessions opaques V6 existantes ; `session_id` et `session_type='OPAQUE'` sont rétro-remplis automatiquement).
2. Provisionner une paire de clés RSA >= 2048 bits hors Git (secrets montés ou gestionnaire de secrets) et configurer les variables `SMARTCAMPUS_SECURITY_JWT_*`, `SMARTCAMPUS_SECURITY_CORS_ALLOWED_ORIGINS` et `SMARTCAMPUS_SECURITY_COOKIE_*`.
3. Basculer `SMARTCAMPUS_SECURITY_JWT_ENABLED=true` lors du déploiement coordonné avec le frontend Next.js :
   - Les anciennes sessions opaques présentes dans `auth_sessions` (`session_type='OPAQUE'`) ne sont plus acceptées (aucun fallback ambigu) et obligent proprement une reconnexion sur le nouveau flux JWT RS256 + cookie `HttpOnly`.
   - Elles sont automatiquement purgées par `AuthCleanupService` une fois leur expiration dépassée.

---

## 8. Exécution des tests (Java 21)

Depuis `backend/demo` :

```powershell
# Suite H2 complète (sans Docker) : inclut tests JWT RS256, rotation, révocation, CORS/CSRF/cookies, nettoyage et non-régression
.\mvnw.cmd -B clean verify

# Suite complète H2 + PostgreSQL 17 Testcontainers (Docker requis) : inclut concurrence réelle PostgreSQL et migrations V1..V9
.\mvnw.cmd -B clean verify -Ppostgres-it
```

Toutes les paires RSA utilisées par les tests sont éphémères et générées uniquement en mémoire/répertoire temporaire pendant l'exécution des tests.
