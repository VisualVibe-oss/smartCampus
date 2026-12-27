# SmartCampus — Frontend Next.js (Mission UI-01)

Interface web responsive en français construite avec **Next.js App Router** et **TypeScript strict**.

## Prérequis et commandes

- Node.js 22+ / 24+ et npm (testé sur Node `v24.20.0`, npm `11.19.0`)
- Polices **Manrope** et **Inter** servies localement via `@fontsource/manrope` et `@fontsource/inter` (aucun téléchargement de polices à la volée pendant le build).

```powershell
cd frontend
npm ci                  # ou npm install
npm run dev             # Lance l'application en développement sur http://127.0.0.1:3000
npm run lint            # ESLint Next.js (--max-warnings 0)
npm run typecheck       # TypeScript strict (tsc --noEmit)
npm test                # Tests unitaires et composants (Vitest)
npm run build           # Build de production (mode démo désactivé)
npm run start           # Serveur de production sur http://127.0.0.1:3000
npm run test:e2e        # Suite Playwright (dev sur 127.0.0.1:3000 + prod sur 127.0.0.1:3001)
```

## Mode démonstration (développement/test uniquement)

- Piloté par `IS_DEMO_MODE = process.env.NODE_ENV !== "production"` ([`src/lib/env.ts`](./src/lib/env.ts)).
- **En développement (`npm run dev`) et tests (`npm test`, Playwright dev)** :
  - Un panneau distinct sous le formulaire `/login` propose 3 profils fictifs en mémoire (`STUDENT`, `STAFF`, `ADMIN`) avec dates relatives (et horloge fixe optionnelle via `NEXT_PUBLIC_DEMO_NOW`).
  - Aucun mot de passe ni jeton n'est journalisé ou persisté ; seul l'identifiant non sensible du profil démo actif est mémorisé en `sessionStorage` en développement.
- **En build de production (`npm run build` + `npm run start`)** :
  - Le mode démonstration et les données fictives sont indisponibles (`IS_DEMO_MODE === false`).
  - Toute tentative de connexion refuse l'accès sans créer de fausse session tant que le backend Spring Boot n'est pas raccordé.

## Ce qui reste à brancher pour `SC-68` et `SC-75`

Les contrats TypeScript alignés sur Spring Boot sont prêts dans [`src/types/contracts.ts`](./src/types/contracts.ts) et la frontière dans [`src/lib/api-boundary.ts`](./src/lib/api-boundary.ts).

### Pour `SC-68` (Relier Next.js à `POST /api/auth/login` et cycle de session)
1. **Configuration d'origine API** : introduire `NEXT_PUBLIC_API_BASE_URL` (ou un proxy BFF Next.js) aligné avec `CorsProperties` côté Spring Boot (`allowCredentials = true`).
2. **Protection CSRF (mode JWT Spring Boot)** : appeler `GET /api/auth/csrf` avant les mutations `/api/auth/**` et transmettre le cookie `XSRF-TOKEN` dans l'en-tête `X-XSRF-TOKEN`.
3. **Authentification & renouvellement** :
   - `POST /api/auth/login` → conserver le JWT d'accès uniquement en mémoire (jamais dans `localStorage`), laisser le cookie `HttpOnly` de Refresh Token géré par le navigateur.
   - `GET /api/auth/me` → hydrater la session au rechargement (ou `POST /api/auth/refresh` sur `401`).
   - `POST /api/auth/logout` → révoquer la session serveur et effacer le cookie Refresh Token.
4. **Endpoints métier** : remplacer les opérations en mémoire du provider par `GET /api/rooms`, `GET /api/rooms/{id}`, `GET /api/rooms/{id}/availability`, `GET /api/reservations/me`, `PATCH /api/reservations/{id}/cancel`, `GET /api/admin/reservations`, `PATCH /api/admin/reservations/{id}/revoke`, `GET /api/admin/rooms` et `PATCH /api/admin/rooms/{id}`.

### Pour `SC-75` (Garde de route / menu selon le rôle)
1. Déduire le rôle (`STUDENT`, `STAFF`, `ADMIN`) exclusivement de la réponse serveur (`GET /api/auth/me` / `POST /api/auth/login`), jamais d'un paramètre client.
2. Traiter systématiquement les réponses HTTP `401` (redirection `/login` après tentative de refresh) et `403` (affichage de l'écran `Accès refusé`).
3. **Rappel sécurité** : les masquages de menu et gardes de route Next.js servent uniquement à l'expérience utilisateur ; le contrôle d'accès réel repose exclusivement sur `SecurityConfig` et les services Spring Boot (`403 Forbidden` sur `/api/admin/**`).
