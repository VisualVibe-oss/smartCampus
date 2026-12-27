# SmartCampus — Frontend Next.js (UI-01 à UI-05)

Interface web responsive en français construite avec **Next.js App Router** et **TypeScript strict**, raccordée à l'authentification réelle Spring Boot (`SC-68`, `SC-71` à `SC-73`, `SC-75`), au catalogue réel des salles et disponibilités 168 h (`SC-22/SC-82`, `SC-24/SC-85`, `SC-25/SC-89`), à la création, consultation, filtrage et annulation réelle des réservations (`SC-34/SC-108`, `SC-35/SC-112`, `SC-36/SC-115`, `SC-37/SC-118`, `SC-119`), ainsi qu'à l'administration réelle des salles, réservations et équipements (`SC-40` à `SC-43`, `SC-65`, `SC-121`, `SC-124`, `SC-127`, `SC-183` à `SC-185`, `SC-194`, `SC-197`).

## Prérequis et commandes

- Node.js 22+ / 24+ et npm (validé sur Node `v24.20.0`, npm `11.19.0`)
- Polices **Manrope** et **Inter** servies localement via `@fontsource/manrope` et `@fontsource/inter` (aucun téléchargement de polices à la volée pendant le build).

```powershell
cd frontend
npm ci                  # Installation propre depuis package-lock.json
npm run dev             # Mode API réel par défaut sur http://127.0.0.1:3000
npm run lint            # ESLint Next.js (--max-warnings 0)
npm run typecheck       # TypeScript strict (tsc --noEmit)
npm test                # Tests unitaires et composants (Vitest)
npm run build           # Build de production (mode API uniquement, zéro démo)
npm run start           # Serveur de production sur http://127.0.0.1:3000
npm run test:e2e        # Suite Playwright (dev-demo + prod-guard, + real-api si backend configuré)
```

## Configuration non sensible (variables d'environnement)

Aucune clé privée, aucun mot de passe et aucun jeton ne doivent être placés dans `NEXT_PUBLIC_*`.

| Variable | Portée | Défaut | Rôle |
| --- | --- | --- | --- |
| `SMARTCAMPUS_API_INTERNAL_URL` | Serveur Next.js uniquement | *(vide)* | Origine fixe et contrôlée (ex. `http://127.0.0.1:8080`) pour la réécriture même-origine `/api/:path*` → `<origine>/api/:path*`. Aucun proxy ouvert. |
| `NEXT_PUBLIC_API_BASE_URL` | Client | `""` (même origine) | Origine publique optionnelle pour appels CORS directs (ex. `http://localhost:8080` si le frontend est ouvert sur l'origine autorisée `http://localhost:3000`). |
| `NEXT_PUBLIC_AUTH_MODE` | Client | `opaque` | Aligne le protocole client sur `smartcampus.security.jwt.enabled` côté Spring Boot : `opaque` (défaut sur `f8520ee`) ou `jwt`. |
| `NEXT_PUBLIC_DEMO_MODE` | Dev/Test uniquement | `false` | Active explicitement les parcours de démonstration en mémoire (`true`). **Ignoré et éliminé du bundle en build de production.** |
| `NEXT_PUBLIC_DEMO_NOW` | Dev/Test uniquement | *(vide)* | Horloge fixe ISO 8601 optionnelle pour les tests déterministes du mode démo. |

## Modes d'authentification Spring Boot

### 1. Mode opaque (défaut Spring Boot : `smartcampus.security.jwt.enabled=false`)
- `POST /api/auth/login` envoie `{ email, password }` et reçoit `{ token, tokenType: "Bearer", expiresAt, user }`.
- Le jeton Bearer est conservé **exclusivement en mémoire JavaScript** (jamais dans `localStorage`, `sessionStorage`, cookie JS, URL ou journaux).
- `GET /api/auth/me` et `POST /api/auth/logout` envoient `Authorization: Bearer <token>`. Aucun appel à `/api/auth/csrf` ou `/api/auth/refresh` n'est émis.
- **Rechargement complet de page** : comme le mode opaque ne dispose pas de mécanisme serveur de reprise sans persister le jeton dans le navigateur, un rechargement complet efface la mémoire et redirige proprement vers `/login` (comportement volontaire pour protéger le jeton).

### 2. Mode JWT (`NEXT_PUBLIC_AUTH_MODE=jwt` lorsque `smartcampus.security.jwt.enabled=true`)
- Récupère le jeton CSRF via `GET /api/auth/csrf` (`credentials: "include"`) et transmet l'en-tête `X-XSRF-TOKEN` sur `POST /api/auth/login`, `POST /api/auth/refresh` et `POST /api/auth/logout`.
- Le cookie de renouvellement `HttpOnly` (`sc_refresh_token`) est géré exclusivement par le navigateur ; seul le jeton d'accès court reste en mémoire.
- Renouvellement unique simultané (*single-flight*), au plus une reprise sur les lectures `GET`/`HEAD`, aucune boucle sur `401`, aucun refresh sur `403` ni après déconnexion, aucun rejeu automatique des mutations métier.

## Rôles et sécurité (`SC-75`)

- Les rôles `STUDENT`, `STAFF` et `ADMIN` sont déduits exclusivement des réponses serveur (`POST /api/auth/login` et `GET /api/auth/me`).
- Le menu `Administration` n'est visible que pour `ADMIN`.
- Sur `/admin` en mode API, une vérification serveur réelle (`GET /api/admin/rooms`) est effectuée :
  - `200 OK` pour `ADMIN` ;
  - `403 Forbidden` pour `STUDENT` et `STAFF` : affiche l'écran `Accès refusé` **sans fermer la session** ;
  - `401 Unauthorized` : efface l'état local et redirige vers `/login?reason=expired`.
- En mode API, les parcours métier sont raccordés à Spring Boot : **Catalogue des salles** (`GET /api/rooms`, filtres nom/bâtiment/capacité/équipement), **fiche et disponibilité 168 h** (`GET /api/rooms/{id}`, `GET /api/rooms/{id}/availability`), **création de réservation** (`POST /api/reservations`, corps strict `{ roomId, startAt }`), **mes réservations** (`GET /api/reservations/me`, détails `GET /api/reservations/{id}`, annulation `PATCH /api/reservations/{id}/cancel`) et **administration** (`GET/POST/PATCH /api/admin/rooms`, suppression via `DELETE /api/rooms/{id}`, `GET/PATCH /api/admin/reservations`, CRUD `GET/POST/PUT/DELETE /api/equipment`, ainsi que la gestion des comptes via `/api/users` et `/api/admin/users`). Le client API prend aussi en charge les routes historiques de salles (`POST/PUT/DELETE /api/rooms`) et la liste générale `GET /api/reservations`.
- L’espace administrateur permet de gérer les salles (création, modification, activation/désactivation, suppression), les réservations (filtres et révocation avec motif), les équipements et les comptes utilisateurs (recherche, filtres par rôle/état, création, modification et suppression).
- Aucune donnée de démonstration n'est jamais affichée sous une session réelle. Les contrôles d'accès et les règles métier restent imposés par le backend ; les validations frontend améliorent l'expérience mais ne remplacent pas ces contrôles.

## Exécuter la validation E2E contre un backend Spring Boot isolé

> **Note CORS** : Spring Boot (`CorsProperties`) autorise par défaut uniquement l'origine `http://localhost:3000`. Même avec la réécriture Next.js `/api/:path*`, le navigateur transmet son en-tête `Origin` : utilisez `http://localhost:3000` (défaut) ou ajoutez l'origine du port de test local à `smartcampus.security.cors.allowed-origins` sur l'instance de test isolée (sans jamais désactiver CORS).

```powershell
# Terminal 1 : backend Spring Boot isolé sur port libre 18080 (base H2 mémoire jetable, profil demo, mode opaque)
cd backend/demo
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--server.address=127.0.0.1 --server.port=18080 --spring.profiles.active=demo --spring.datasource.url=jdbc:h2:mem:smartcampus_ui02;DB_CLOSE_DELAY=-1 --smartcampus.security.cors.allowed-origins=http://localhost:3000,http://localhost:3012"

# Terminal 2 : Playwright incluant la suite réelle (dev-demo + prod-guard + real-api)
cd frontend
$env:SMARTCAMPUS_API_INTERNAL_URL = "http://127.0.0.1:18080"
npm run test:e2e
```
