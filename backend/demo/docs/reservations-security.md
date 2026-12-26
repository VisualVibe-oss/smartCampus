# Sécurité et cycle de vie des réservations (`SC-192`, `SC-29` à `SC-43`)

Ce document décrit le contrat de sécurité, les endpoints, les DTO, les transitions d'état et les changements de contrat introduits pour sécuriser complètement le cycle de vie des réservations dans le backend SmartCampus (`backend/demo`).

## 1. Endpoints et matrice d'autorisations

Toutes les routes ci-dessous exigent une authentification par session opaque (`Authorization: Bearer <jeton>` obtenu via `POST /api/auth/login`). Toute route ou méthode HTTP non listée est refusée par défaut par `SecurityConfig` (`.anyRequest().denyAll()` : `401` si anonyme, `403` si authentifié).

| Endpoint | Méthode | Anonyme | `STUDENT` / `STAFF` | `ADMIN` | Comportement métier |
| --- | --- | --- | --- | --- | --- |
| `/api/reservations` | `POST` | `401` | `201` (titulaire = principal) | `201` (titulaire = principal) | Crée une réservation `CONFIRMED` de 168 h exactes (`endAt = startAt + 168h`). |
| `/api/reservations` | `GET`, `HEAD` | `401` | `200` (propres réservations uniquement) | `200` (toutes les réservations) | Filtrage SQL côté repository (`findAllByUserIdWithRoomOrdered` vs `findAllWithRoomOrdered`), jamais en mémoire. |
| `/api/reservations/me` | `GET`, `HEAD` | `401` | `200` (propres réservations) | `200` (propres réservations uniquement) | Retourne exclusivement les réservations du compte connecté, **y compris pour `ADMIN`** (`SC-35`). |
| `/api/reservations/{id}` | `GET`, `HEAD` | `401` | `200` si titulaire, `403` sinon, `404` si inexistante | `200` ou `404` | Contrôle de propriété côté service (`ReservationService.findById`). |
| `/api/reservations/{id}/cancel` | `PATCH` | `401` | `200` si titulaire et annulable, `403` si non-titulaire, `409` si état/échéance invalide, `404` si inexistante | `200` **uniquement si titulaire**, `403` si réservation d'autrui | Passage `CONFIRMED` → `CANCELLED`, horodatage `cancelledAt` serveur, libération immédiate du créneau (`SC-36`). |
| `/api/admin/reservations` | `GET`, `HEAD` | `401` | `403` | `200`, `400` (paramètres invalides) | Vue administrative globale (`AdminReservationResponse` avec `userFullName`/`userEmail`), toutes les réservations y compris anciennes, filtres combinables `roomId`, `userId`, `status`, `displayStatus`, `from`/`to` sur `[from, to)` (`SC-42`, `SC-126`, `SC-128`). |
| `/api/admin/reservations/{id}/revoke` | `PATCH` | `401` | `403` | `200`, `400` (payload invalide), `404`, `409` | Passage `CONFIRMED` → `REVOKED`, `revokedBy` déduit du principal `ADMIN`, `revokedAt` serveur, motif facultatif ≤ 1000 car., libération immédiate du créneau (`SC-43`). |
| `/api/reservations/{id}` *(supprimé)* | `PUT` | `401` | `403` | `403` | Route générique supprimée pour empêcher toute modification arbitraire de statut, propriétaire ou dates. |
| `/api/reservations/{id}` *(supprimé)* | `DELETE` | `401` | `403` | `403` | Suppression physique retirée des opérations métier afin de préserver l'historique (`SC-37`). |

## 2. Contrats DTO et rejet des champs interdits

L'application active `spring.jackson.deserialization.fail-on-unknown-properties=true`. Tout champ non déclaré dans le DTO d'entrée est **rejeté avec `400 Bad Request`** sans aucun effet de bord en base.

### Création (`POST /api/reservations`) — `ReservationCreateRequest`
```json
{
  "roomId": "a07d627e-b812-4d24-868a-974d8ee6dbbf",
  "startAt": "2027-01-10T10:00:00Z"
}
```
- **Champs interdits côté client (rejetés en `400`)** : `userId`, `revokedBy`, `status`, `endAt`, `cancelledAt`, `revokedAt`, `revocationReason`, `id`, `createdAt`.
- **Règles serveur** :
  - `userId` déduit exclusivement du `User` authentifié (`@AuthenticationPrincipal`), y compris pour `ADMIN`.
  - `startAt` doit être supérieur ou égal à `Instant.now(clock)` (`400` si dans le passé).
  - `endAt = startAt + 168 heures` exactement (`Duration.ofHours(168)`).
  - La salle doit exister (`404`) et être active (`400`).
  - L'utilisateur authentifié doit être actif (`403` au filtre d'authentification / `400` au service).
  - Chevauchement avec une réservation `CONFIRMED` sur la même salle (`startAt < existingEnd && endAt > existingStart`) : `409 Conflict` avec message générique **sans aucune donnée personnelle du titulaire**. Les créneaux adjacents exacts (`startAt == existingEnd` ou `endAt == existingStart`) sont autorisés.

### Révocation administrative (`PATCH /api/admin/reservations/{id}/revoke`) — `ReservationRevokeRequest`
```json
{
  "reason": "Cours prioritaire"
}
```
- Corps facultatif (un appel sans corps ou avec `{}` enregistre `revocationReason = null` ; un motif uniquement composé d'espaces est normalisé à `null`).
- `reason` limité à **1000 caractères** (`400` au-delà).
- **Champs interdits côté client (rejetés en `400`)** : `revokedBy`, `revokedAt`, `status`, `userId`, etc.

### Réponse (`ReservationResponse`)
```json
{
  "id": "...",
  "roomId": "...",
  "roomCode": "A101",
  "roomName": "Salle Alpha",
  "roomBuilding": "Sciences",
  "userId": "...",
  "startAt": "2027-01-10T10:00:00Z",
  "endAt": "2027-01-17T10:00:00Z",
  "status": "CONFIRMED",
  "displayStatus": "CONFIRMED",
  "createdAt": "2027-01-10T08:00:00Z",
  "cancelledAt": null,
  "revokedBy": null,
  "revokedAt": null,
  "revocationReason": null
}
```
- Réponse plate sans graphe JPA imbriqué (`room` et `user` absents) et sans données personnelles inutiles (`email`, `fullName`, `passwordHash` jamais exposés).

### Réponse administrative (`GET /api/admin/reservations`) — `AdminReservationResponse` (`SC-42`)
- Réservée exclusivement au rôle `ADMIN` (protection Spring Security sur `/api/admin/**` + contrôle de défense en profondeur dans `ReservationService.findAllForAdmin`).
- Ajoute uniquement les informations du titulaire nécessaires à l'administration (`userFullName`, `userEmail`) sans jamais exposer `password`, `passwordHash`, jetons ni secrets de session.
- Chargement par `@EntityGraph(attributePaths = {"room", "user", "revokedBy"})` et filtrage SQL via `ReservationSpecifications.adminMatching` (logique AND, chevauchement semi-ouvert `[from, to)` avec `endAt > from` et `startAt < to`, rejet `400` si `from >= to`, tri déterministe `startAt DESC, createdAt DESC, id ASC`, zéro requête N+1).
- Une seule capture `Instant.now(clock)` par requête garantit la cohérence exacte entre le filtre SQL `displayStatus` (`COMPLETED` ⇔ `status = CONFIRMED AND endAt <= now`) et le champ `displayStatus` calculé par `ReservationDisplayStatus.from`.

## 3. Cycle de vie, statut dérivé et historique (`SC-37`)

- **Énumération persistée en base (`ReservationStatus`)** : strictement limitée à `CONFIRMED`, `CANCELLED`, `REVOKED` (aucune modification du schéma SQL).
- **Statut dérivé API (`ReservationDisplayStatus`)** :
  - `CONFIRMED` : `status == CONFIRMED` et `now < endAt`.
  - `COMPLETED` : `status == CONFIRMED` et `now >= endAt` (**dérivé à la lecture uniquement**, jamais persisté en base).
  - `CANCELLED` : annulée par le titulaire (`cancelledAt` renseigné).
  - `REVOKED` : révoquée par un administrateur (`revokedBy`, `revokedAt` et `revocationReason` si fourni).
- **Transitions interdites (`409 Conflict`)** :
  - Annuler ou révoquer une réservation déjà `CANCELLED` ou `REVOKED`.
  - Annuler ou révoquer une réservation terminée (`now >= endAt`, y compris à l'égalité exacte `now == endAt`).
  - Toute réactivation vers `CONFIRMED` est impossible (aucune route ne l'autorise).
- **Libération immédiate du créneau** : le contrôle d'overlap filtre exclusivement sur `status = CONFIRMED` ; dès qu'une réservation passe à `CANCELLED` ou `REVOKED`, la salle redevient réservable sur le créneau tout en conservant la ligne d'origine dans l'historique.

## 4. Horloge injectable et concurrence transactionnelle

- **Horloge injectable (`java.time.Clock`)** : fournie par `TimeConfig` (`Clock.systemUTC()` en production) et injectée dans `ReservationService`, permettant des tests temporels déterministes (`MutableClock`).
- **Concurrence et verrouillage pessimiste** :
  - `ReservationService.cancel` et `ReservationService.revoke` acquièrent un verrou pessimiste `PESSIMISTIC_WRITE` (`SELECT ... FOR UPDATE`) sur la ligne `reservations` via `ReservationRepository.findByIdForUpdate`, empêchant les doubles transitions concurrentes (ex. annulation et révocation simultanées).
  - `ReservationService.create` acquiert un verrou pessimiste `PESSIMISTIC_WRITE` sur la salle (`RoomRepository.findByIdForUpdate`) avant de vérifier `existsOverlap` et d'insérer.
  - **Limite de validation locale** : la suite automatisée de cette branche s'exécute sur **H2 en mémoire** (y compris le test multithread `concurrentCancelAndRevokeAllowsExactlyOneTransitionOnH2`). La validation en concurrence réelle de la contrainte PostgreSQL `EXCLUDE USING gist` (`SC-30` / `SC-103`) relève des tests Testcontainers PostgreSQL développés en parallèle.

## 5. Changements de contrat (breaking changes documentés)

1. **`POST /api/reservations`** : ne prend plus `userId`, `status`, `revokedBy` ni `revocationReason` dans le corps JSON (rejetés en `400`).
2. **`PUT /api/reservations/{id}`** : supprimé (retourne désormais `401` anonyme / `403` authentifié). Remplacé par `PATCH /api/reservations/{id}/cancel` (titulaire) et `PATCH /api/admin/reservations/{id}/revoke` (`ADMIN`).
3. **`DELETE /api/reservations/{id}`** : supprimé (retourne désormais `401` anonyme / `403` authentifié) pour garantir la conservation de l'historique (`SC-37`).
4. **`ReservationResponse`** : enrichi de manière rétro-compatible avec `roomCode`, `roomName`, `roomBuilding` et `displayStatus`.
