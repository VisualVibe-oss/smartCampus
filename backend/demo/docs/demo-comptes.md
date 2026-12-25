# Comptes de démonstration (STUDENT / STAFF / ADMIN)

Ce mécanisme crée des comptes de test **uniquement** quand il est activé explicitement. Aucun mot de passe réel n'est commité : les valeurs par défaut ci-dessous sont des identifiants de démonstration locale et peuvent/doivent être surchargées par variables d'environnement en environnement partagé.

## Activation

### Option A — profil Spring `demo`

```bash
# Linux / macOS
./mvnw spring-boot:run -Dspring-boot.run.profiles=demo

# Windows PowerShell
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=demo"
```

### Option B — propriété / variable d'environnement

```bash
# Propriété
./mvnw spring-boot:run -Dspring-boot.run.arguments="--smartcampus.demo.seed=true"

# Variable d'environnement
SMARTCAMPUS_DEMO_SEED=true ./mvnw spring-boot:run
```

Avec Docker Compose, ajouter les variables dans `.env` ou l'environnement du service `api` (voir `.env.example`).

## Comptes créés par défaut

| Rôle | Email | Mot de passe par défaut | Nom |
|---|---|---|---|
| `STUDENT` | `student.demo@smartcampus.test` | `DemoStudent123!` | Étudiant Démo |
| `STAFF` | `staff.demo@smartcampus.test` | `DemoStaff123!` | Personnel Démo |
| `ADMIN` | `admin.demo@smartcampus.test` | `DemoAdmin123!` | Administrateur Démo |

Les comptes ne sont créés que s'ils n'existent pas déjà (vérification par email, insensible à la casse).

## Surcharger les identifiants (recommandé hors local)

| Propriété | Variable d'environnement | Description |
|---|---|---|
| `smartcampus.demo.seed` | `SMARTCAMPUS_DEMO_SEED` | Active l'initialisation (`true`) |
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
