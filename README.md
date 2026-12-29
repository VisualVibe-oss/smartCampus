# SmartCampus

SmartCampus permet aux étudiants et au personnel de rechercher une salle par bâtiment, capacité ou équipement, puis de la réserver pour **168 heures**. Les administrateurs gèrent les salles, les équipements et les comptes. Ils peuvent aussi révoquer une réservation avant son échéance.

Le serveur calcule la date de fin et refuse les chevauchements pour une même salle. Deux créneaux peuvent se suivre exactement. Une annulation ou une révocation libère le créneau et conserve la réservation dans l’historique.

## Démarrer en local

Installez Git, un **JDK 21** avec `javac`, **Node.js 22 ou 24** et npm. Le dépôt fournit le wrapper Maven. Le premier lancement télécharge les dépendances.

```powershell
git clone https://github.com/VisualVibe-oss/smartCampus.git
cd smartCampus
```

Ouvrez deux terminaux PowerShell à la racine du dépôt. Cette démonstration utilise l’API Spring Boot avec une base H2 en mémoire. Les données disparaissent à l’arrêt du backend. Réservez ce profil à un poste local isolé.

### 1. Lancer le backend

```powershell
cd backend/demo
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--server.address=127.0.0.1 --server.port=8080 --spring.profiles.active=demo --spring.datasource.url=jdbc:h2:mem:smartcampus"
```

Attendez que [la sonde de disponibilité](http://127.0.0.1:8080/actuator/health/readiness) renvoie `UP`. Sous Linux ou macOS, utilisez `./mvnw` à la place de `.\mvnw.cmd`.

### 2. Lancer le frontend

Dans le deuxième terminal, indiquez à Next.js où transmettre les requêtes `/api`.

```powershell
cd frontend
$env:SMARTCAMPUS_API_INTERNAL_URL = "http://127.0.0.1:8080"
npm ci
npm run dev
```

Ouvrez [http://localhost:3000/login](http://localhost:3000/login) et utilisez les [comptes de démonstration](backend/demo/docs/demo-comptes.md). Conservez l’origine `http://localhost:3000` autorisée par défaut dans Spring Boot. Laissez le mode de simulation du frontend désactivé pour interroger l’API réelle.

## Vérifier une réservation

1. Avec le rôle `STUDENT`, choisissez une salle active et une date future. Vérifiez que la fin proposée tombe sept jours plus tard, puis confirmez.
2. Dans une autre session, avec le rôle `STAFF`, demandez la même salle sur un créneau qui chevauche le premier. Le créneau doit être signalé comme occupé.
3. Annulez la première réservation dans **Mes réservations**. Actualisez la deuxième session et réservez le créneau libéré.
4. Avec le rôle `ADMIN`, révoquez cette réservation en précisant un motif. Vérifiez l’historique du titulaire et la disponibilité de la salle.

## Exécuter les tests

Depuis la racine du dépôt, après l’installation des dépendances du frontend, arrêtez le serveur Next.js de développement avant de compiler.

```powershell
cd frontend
npm run typecheck
npm run lint
npm test -- --maxWorkers=2
npm run build
cd ../backend/demo
.\mvnw.cmd -B clean verify
```

Pour vérifier les contraintes SQL et les réservations concurrentes avec PostgreSQL 17, démarrez Docker et lancez `.\mvnw.cmd -B clean verify -Ppostgres-it` depuis `backend/demo`. Consultez le [guide des tests PostgreSQL](backend/demo/docs/postgresql-integration-tests.md) et la [configuration des parcours Playwright](frontend/README.md).

## Déploiement de démonstration

Le job Jenkins `SmartCampus-Demo` surveille `main`. Le [Jenkinsfile](Jenkinsfile) décrit onze étapes.

| Étapes | Rôle |
| --- | --- |
| 1 à 3 | Git récupère la révision. Maven teste le backend avec PostgreSQL. Jenkins vérifie, teste et compile le frontend. |
| 4 et 5 | SonarQube évalue la qualité du code. Terraform valide la configuration sans modifier le cluster. |
| 6 à 8 | Docker construit deux images. Trivy bloque la publication si le scan échoue ou détecte une vulnérabilité critique avec correctif disponible. Jenkins publie et vérifie les deux tags dans un dépôt Docker Hub privé. |
| 9 | Terraform contrôle le plan dans `smartcampus-test` et refuse toute modification du PVC `postgres-data`. |
| 10 et 11 | Kubernetes déploie les images locales analysées dans `smartcampus-demo`. Jenkins vérifie la disponibilité de l’API, la page de connexion et le refus d’une requête anonyme vers `/api/auth/me`. |

Le job suppose que le socle de test et les déploiements de démonstration existent déjà. Suivez le [guide Jenkins](docs/ci/README.md) pour les prérequis, les identifiants et le diagnostic. Gardez les secrets et l’état Terraform hors du dépôt.

## Documentation

- [API REST et droits par rôle](backend/demo/README.md) · [Authentification et sessions](backend/demo/docs/authentication-security.md)
- [Schéma métier initial](backend/demo/docs/schema.sql) · [Migrations Flyway et contraintes PostgreSQL](backend/demo/docs/database-migrations.md)
- [Images Docker](docs/docker/README.md) · [Kubernetes et stockage](docs/k8s/README.md) · [Infrastructure Terraform](infra/terraform/environments/smartcampus-k8s/README.md)
- [Rapport du projet](rapport.pdf)
