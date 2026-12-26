# Données et comptes de démonstration (SC-26)

Ce mécanisme initialise des comptes de test (`STUDENT`, `STAFF`, `ADMIN`) ainsi qu'un jeu de données de référence universitaire (bâtiments, salles actives/désactivées, équipements et associations) **uniquement** quand il est activé explicitement. Aucun chargement automatique n'a lieu en production ni sous le profil `postgres` seul. Aucun mot de passe réel n'est commité : les valeurs par défaut ci-dessous sont des identifiants de démonstration locale et peuvent/doivent être surchargées par variables d'environnement en environnement partagé.

## Activation

### Option A — profil Spring `demo` (H2 local)

```bash
# Linux / macOS
./mvnw spring-boot:run -Dspring-boot.run.profiles=demo

# Windows PowerShell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=demo"
```

### Option B — profils conjoints `postgres,demo` (PostgreSQL 17 + Flyway)

Le schéma PostgreSQL reste piloté exclusivement par **Flyway (`V1` à `V10`)** avec Hibernate en mode `ddl-auto=validate`. Les données de démonstration ne sont jamais mélangées aux migrations structurelles de production : elles sont injectées au démarrage par `DemoAccountInitializer` et `DemoReferenceDataInitializer` uniquement lorsque le profil `demo` (ou les propriétés opt-in) est activé.

```bash
# Linux / macOS
SPRING_PROFILES_ACTIVE=postgres,demo \
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/smartcampus \
SPRING_DATASOURCE_USERNAME=smartcampus \
SPRING_DATASOURCE_PASSWORD=<mot-de-passe> \
./mvnw spring-boot:run
```

```powershell
# Windows PowerShell
$env:SPRING_PROFILES_ACTIVE="postgres,demo"
$env:SPRING_DATASOURCE_URL="jdbc:postgresql://localhost:5432/smartcampus"
$env:SPRING_DATASOURCE_USERNAME="smartcampus"
$env:SPRING_DATASOURCE_PASSWORD="<mot-de-passe>"
.\mvnw.cmd spring-boot:run
```

### Option C — propriétés / variables d'environnement explicites

```bash
# Propriété (active comptes + données de référence)
./mvnw spring-boot:run -Dspring-boot.run.arguments="--smartcampus.demo.seed=true"

# Variable d'environnement
SMARTCAMPUS_DEMO_SEED=true ./mvnw spring-boot:run

# Comptes seuls sans données de référence
SMARTCAMPUS_DEMO_SEED=true SMARTCAMPUS_DEMO_REFERENCE_DATA_SEED=false ./mvnw spring-boot:run
```

Avec Docker Compose, ajouter les variables dans `.env` ou l'environnement du service `api` (voir `.env.example`).

## Comptes créés par défaut

| Rôle | Email | Mot de passe par défaut | Nom |
|---|---|---|---|
| `STUDENT` | `student.demo@smartcampus.test` | `DemoStudent123!` | Étudiant Démo |
| `STAFF` | `staff.demo@smartcampus.test` | `DemoStaff123!` | Personnel Démo |
| `ADMIN` | `admin.demo@smartcampus.test` | `DemoAdmin123!` | Administrateur Démo |

Les comptes ne sont créés que s'ils n'existent pas déjà (vérification par email, insensible à la casse).

## Données de référence universitaires (`DemoReferenceDataInitializer`)

Aucune réservation artificielle n'est créée au démarrage afin de ne bloquer aucun scénario métier.

### Équipements initialisés (9)

`Projecteur`, `Tableau blanc`, `HDMI`, `Microphone`, `Climatisation`, `Visioconférence`, `Ordinateurs`, `Écran interactif`, `Système audio`.

### Bâtiments et salles initialisés (4 bâtiments, 12 salles dont 10 actives et 2 désactivées)

| Bâtiment | Code | Nom | Capacité | Active | Équipements |
| --- | --- | --- | ---: | :---: | --- |
| `Administration` | `ADM-101` | Salle de réunion Direction | 12 | `true` | Climatisation, Écran interactif, HDMI, Visioconférence |
| `Administration` | `ADM-102` | Salle de réunion Conseil | 20 | `true` | Climatisation, Microphone, Projecteur, Système audio, Visioconférence |
| `Administration` | `ADM-201` | Salle de réunion Archives | 10 | `false` | Tableau blanc |
| `Informatique` | `INFO-101` | Laboratoire Systèmes et Réseaux | 24 | `true` | Climatisation, HDMI, Ordinateurs, Projecteur, Tableau blanc |
| `Informatique` | `INFO-102` | Laboratoire Génie Logiciel | 30 | `true` | Climatisation, Écran interactif, HDMI, Ordinateurs, Tableau blanc |
| `Informatique` | `INFO-201` | Laboratoire Sécurité (Maintenance) | 18 | `false` | HDMI, Ordinateurs, Tableau blanc |
| `Lettres` | `LET-101` | Salle de cours Voltaire | 35 | `true` | Projecteur, Tableau blanc |
| `Lettres` | `LET-102` | Salle de cours Séminaire | 28 | `true` | HDMI, Projecteur, Tableau blanc, Visioconférence |
| `Lettres` | `LET-201` | Amphithéâtre Humanités | 120 | `true` | Climatisation, HDMI, Microphone, Projecteur, Système audio |
| `Sciences` | `SCI-101` | Salle de cours Lavoisier | 40 | `true` | HDMI, Projecteur, Tableau blanc |
| `Sciences` | `SCI-102` | Salle de cours Curie | 32 | `true` | Climatisation, Écran interactif, Tableau blanc |
| `Sciences` | `SCI-301` | Amphithéâtre Poincaré | 180 | `true` | Climatisation, HDMI, Microphone, Projecteur, Système audio, Visioconférence |

Les 2 salles désactivées (`ADM-201`, `INFO-201`) sont absentes du catalogue utilisateur `GET /api/rooms`, retournent `UNAVAILABLE` sur `GET /api/rooms/{id}/availability` et restent visibles dans `GET /api/admin/rooms?active=false` pour les démonstrations d'administration.

### Garanties d'idempotence et de non-destruction

- **Transactionnel** : l'initialisation complète s'exécute dans une transaction unique (`@Transactional`).
- **Idempotent** : chaque équipement est recherché par son nom exact (`uq_equipments_name`) et chaque salle par sa clé naturelle `(building, code)` (`uq_rooms_building_code`) ; des redémarrages répétés ne créent aucun doublon.
- **Non destructif** : aucune salle, aucun équipement et aucune réservation existante n'est supprimé.
- **Respect des modifications manuelles** : toute salle ou équipement déjà présent (préexistant ou modifié par un administrateur : nom, capacité, statut `active`, équipements) est conservé tel quel sans écrasement silencieux.
- **Séparation schéma / données** : les migrations Flyway `V1` à `V10` restent la seule référence structurelle du schéma PostgreSQL et ne contiennent aucun jeu de données de démonstration.

## Surcharger les identifiants (recommandé hors local)

| Propriété | Variable d'environnement | Description |
|---|---|---|
| `smartcampus.demo.seed` | `SMARTCAMPUS_DEMO_SEED` | Active l'initialisation globale de démonstration (`true`) |
| `smartcampus.demo.reference-data.seed` | `SMARTCAMPUS_DEMO_REFERENCE_DATA_SEED` | Active ou désactive explicitement les données de référence (`true`/`false`, suit `smartcampus.demo.seed` par défaut) |
| `smartcampus.demo.student-email` | `SMARTCAMPUS_DEMO_STUDENT_EMAIL` | Email étudiant démo |
| `smartcampus.demo.student-password` | `SMARTCAMPUS_DEMO_STUDENT_PASSWORD` | Mot de passe étudiant démo |
| `smartcampus.demo.staff-email` | `SMARTCAMPUS_DEMO_STAFF_EMAIL` | Email personnel démo |
| `smartcampus.demo.staff-password` | `SMARTCAMPUS_DEMO_STAFF_PASSWORD` | Mot de passe personnel démo |
| `smartcampus.demo.admin-email` | `SMARTCAMPUS_DEMO_ADMIN_EMAIL` | Email admin démo |
| `smartcampus.demo.admin-password` | `SMARTCAMPUS_DEMO_ADMIN_PASSWORD` | Mot de passe admin démo |

Exemple PowerShell :

```powershell
$env:SMARTCAMPUS_DEMO_SEED="true"
$env:SMARTCAMPUS_DEMO_ADMIN_PASSWORD="ChangerCeMotDePasseDemo!"
.\mvnw.cmd spring-boot:run
```

## Démonstration rapide (API)

Base : `http://localhost:8080`

```bash
# 1) Login STUDENT
curl -s -X POST http://localhost:8080/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"student.demo@smartcampus.test","password":"DemoStudent123!"}'

# 2) Login STAFF
curl -s -X POST http://localhost:8080/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"staff.demo@smartcampus.test","password":"DemoStaff123!"}'

# 3) Login ADMIN
curl -s -X POST http://localhost:8080/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"admin.demo@smartcampus.test","password":"DemoAdmin123!"}'
```

Avec le token retourné (`$.token`) :

```bash
TOKEN_STUDENT=<token>
TOKEN_ADMIN=<token>

# STUDENT sur endpoint admin -> 403
curl -i http://localhost:8080/api/admin/users \
  -H "Authorization: Bearer $TOKEN_STUDENT"

# ADMIN sur endpoint admin -> 200
curl -i http://localhost:8080/api/admin/users \
  -H "Authorization: Bearer $TOKEN_ADMIN"

# Logout
curl -i -X POST http://localhost:8080/api/auth/logout \
  -H "Authorization: Bearer $TOKEN_STUDENT"
```

## Catalogue des salles (authentification requise)

La consultation du catalogue et du détail d'une salle exige un jeton Bearer valide (rôles `STUDENT`, `STAFF` ou `ADMIN`). Après connexion, avec `$TOKEN_STUDENT` obtenu comme ci-dessus (valeur fictive) :

```bash
curl -s http://localhost:8080/api/rooms \
  -H "Authorization: Bearer $TOKEN_STUDENT"

# Détail d'une salle (DTO de détail : active + equipmentIds)
curl -s http://localhost:8080/api/rooms/00000000-0000-0000-0000-000000000001 \
  -H "Authorization: Bearer $TOKEN_STUDENT"
```

Réponse attendue (exemple) :

```json
[
  {
    "id": "...",
    "code": "A101",
    "name": "Amphi A",
    "building": "Sciences",
    "capacity": 30,
    "equipment": [{ "id": "...", "name": "Projecteur" }]
  }
]
```

Les salles désactivées sont absentes de cette liste. Un catalogue vide est `[]`, et une salle active sans équipement retourne `"equipment": []`.

Réponses :

| Statut | Cas |
| --- | --- |
| `200` | Jeton valide, quel que soit le rôle |
| `401` | Jeton absent, invalide, expiré ou révoqué après `POST /api/auth/logout` |
| `404` | `GET /api/rooms/{id}` d'une salle inexistante (utilisateur authentifié) |

Le détail `GET /api/rooms/{id}` retourne le DTO de détail (`id`, `code`, `name`, `building`, `capacity`, `active`, `equipmentIds`), différent du DTO de liste (`equipment[{id, name}]`, sans `active`).

## Sécurité

- Aucun mot de passe réel n'est stocké dans le dépôt.
- Les mots de passe de démo sont hashés BCrypt avant persistance.
- En environnement partagé/CI, définir les mots de passe via variables d'environnement ou gestionnaire de secrets.
- Désactiver `smartcampus.demo.seed` en production.
