# Intégration Continue Jenkins et Politique de Qualité des PR (`SC-27`, `SC-28`)

Ce document décrit le pipeline déclaratif Jenkins du backend SmartCampus, les scripts CI versionnés, la configuration des jobs Jenkins, la politique de qualité et de sécurité des Pull Requests (PR) ainsi que la procédure de validation (exécution verte et scénario d'échec contrôlé).

> **Périmètre Mission 28** : intégration continue (CI) uniquement. Aucune publication d'image vers un registre externe ni aucun déploiement automatique (`SC-47`) n'est activé à ce stade.

---

## 1. Architecture du pipeline (`backend/demo/Jenkinsfile`)

Le dépôt conserve un **unique** Jenkinsfile au chemin historique **`backend/demo/Jenkinsfile`** afin de préserver la compatibilité du job existant `SmartCampus-CI`.

### Propriétés globales

| Option | Valeur | Rôle |
| --- | --- | --- |
| `agent` | `label 'smartcampus-ci \|\| built-in'` | Sélectionne un agent CI équipé (jamais `agent any` non contrôlé). |
| `skipDefaultCheckout(true)` | Activé | **Checkout unique** à la racine du dépôt (supprime le double checkout SCM). |
| `timeout` global | `30 MINUTES` (+ délais par étape) | Empêche tout build bloqué indéfiniment. |
| `buildDiscarder` | 20 builds / 30 jours ; 10 artefacts / 14 jours | Rétention bornée des journaux et bilans. |
| `disableConcurrentBuilds` | `abortPrevious: false` | Prévient les exécutions et tests concurrents. |
| `timestamps()` | Activé | Horodatage systématique des journaux console. |

### Étapes du pipeline

1. **Checkout & Revision** (`5 min`) : checkout SCM unique à la racine, vérification de la structure racine (`backend/Dockerfile`, `compose.yaml`, `backend/demo/pom.xml`, `backend/demo/Jenkinsfile`), capture du SHA complet (`git rev-parse HEAD`), horodatage UTC, calcul du tag immuable `sha-<SHA>`, du projet Compose unique `smartcampus-ci-b<BUILD>-<SHORT_SHA>` et du fichier d'environnement privé dans `WORKSPACE_TMP`.
2. **Prerequisites & Environment** (`5 min`) : exécute [`backend/scripts/ci-check-prereqs.ps1`](../../backend/scripts/ci-check-prereqs.ps1) (ou `pwsh` / `backend/scripts/ci-linux.sh` sous Linux) pour vérifier **sur l'agent Jenkins réel** (sans supposer l'environnement interactif) l'identité d'exécution (`whoami`), Git, JDK 21, Maven Wrapper, Docker Engine (droits réels sur le démon), Docker Compose et PowerShell, ainsi que l'audit informatif de `kubectl`, `terraform` et du module frontend (`SC-95`).
3. **Maven Build & Tests (H2 + PostgreSQL 17)** (`15 min`) : exécute `mvnw -B clean verify -Ppostgres-it` depuis `backend/demo`. Publie les rapports JUnit XML **même en cas d'échec** (`finally`), puis vérifie via [`backend/scripts/ci-verify-junit.ps1`](../../backend/scripts/ci-verify-junit.ps1) l'absence de rapports manquants, d'échecs, d'erreurs, de tests ignorés et de double comptage H2 (**232 H2 + 163 PostgreSQL 17 = 395 tests uniques**). **Une suite rouge échoue immédiatement et bloque toutes les étapes aval.**
4. **Docker Build & Image Verification** (`10 min`) : exécute [`backend/scripts/ci-build-and-verify-image.ps1`](../../backend/scripts/ci-build-and-verify-image.ps1) depuis la racine avec `backend/Dockerfile` (copie déterministe d'un unique JAR Spring Boot exécutable contenant `BOOT-INF/classes/`, échec explicite en cas d'ambiguïté). Renseigne `VCS_REF=<full-sha>`, `IMAGE_VERSION=sha-<full-sha>` et `BUILD_DATE=<UTC>`, contrôle la correspondance exacte SHA / labels OCI / Image ID, puis exécute [`backend/scripts/verify-docker-image.ps1`](../../backend/scripts/verify-docker-image.ps1).
5. **Docker Compose Isolated Smoke Test** (`6 min`) : exécute [`backend/scripts/ci-compose-smoke.ps1`](../../backend/scripts/ci-compose-smoke.ps1) avec :
   - un projet unique `smartcampus-ci-b<BUILD>-<SHORT_SHA>` (jamais `smartcampus`),
   - un contrôle négatif prouvant que `compose.yaml` bloque le démarrage si `POSTGRES_PASSWORD` est absent/vide,
   - un port libre lié uniquement à `127.0.0.1`,
   - un mot de passe PostgreSQL aléatoire cryptographique dans un fichier `.env` temporaire privé (`WORKSPACE_TMP`, ACL restreintes / `chmod 600`),
   - `SMARTCAMPUS_IMAGE_NAME`, `SMARTCAMPUS_IMAGE_TAG`, `docker compose config --quiet` puis `up -d --no-build`,
   - contrôle exact de l'ID d'image du conteneur `api` démarré,
   - attente bornée des services `healthy`,
   - vérifications : Flyway `V1`–`V10` (`10|1|10|t`), 0 compte démo par défaut, `/actuator/health/readiness` (`200 UP`), `/api/rooms` anonyme (`401`), authentification avec comptes éphémères isolés (`200`), lecture du catalogue (`200`), interdiction admin pour l'étudiant (`/api/admin/users` et `/api/admin/rooms` → `403`).
6. **Frontend Module Audit (`SC-95`)** (`2 min`) : vérifie objectivement la présence d'un module Next.js (`frontend/package.json` ou `package.json`). En son absence, journalise que `SC-95` reste ouvert sans déclarer de succès fictif.
7. **CI Summary Report** (`2 min`) + **`post { always }`** :
   - supprime **exclusivement** le projet Compose éphémère de cette exécution (`down -v --remove-orphans`) et son fichier `.env` privé via [`backend/scripts/ci-compose-cleanup.ps1`](../../backend/scripts/ci-compose-cleanup.ps1), **y compris en cas d'échec** ;
   - archive uniquement les bilans JSON non sensibles (`ci-artifacts/*.json`) ; n'archive jamais de variables d'environnement, de fichiers `.env` ni de secrets.

---

## 2. Configuration Jenkins

### Job principal conservé : `SmartCampus-CI`

- **URL locale** : `http://localhost:8090/job/SmartCampus-CI/`
- **Type** : Pipeline (`Pipeline script from SCM`)
- **SCM** : Git — `https://github.com/VisualVibe-oss/smartCampus.git`
- **Branche** : `*/main`
- **Script Path** : `backend/demo/Jenkinsfile`
- **Lightweight checkout** : activé

### Job de validation de branche avant fusion : `SmartCampus-CI-Validation`

Pour valider le pipeline d'une branche de fonctionnalité (ex. `ci/SC-27-backend-jenkins`) sans modifier `SmartCampus-CI` ni son historique :

1. Créer un job Pipeline séparé `SmartCampus-CI-Validation`.
2. Configurer `Pipeline script from SCM` → Git → `https://github.com/VisualVibe-oss/smartCampus.git`.
3. Spécifier la branche `*/ci/SC-27-backend-jenkins` et le même `Script Path` : `backend/demo/Jenkinsfile`.
4. Lancer un build normal (`RUN_CONTROLLED_FAILURE_DRILL=false`) → vérifier l'exécution **verte** et les rapports JUnit (**395/395**).
5. Lancer un second build avec `RUN_CONTROLLED_FAILURE_DRILL=true` → vérifier l'exécution **en échec volontaire contrôlé** (`FAILURE`), la publication du rapport JUnit en échec (`1 failure`) et le **blocage complet** des étapes aval (Docker Build, Verify Image, Compose Smoke).

### Déclenchement automatique sur push et PR (Multibranch Pipeline)

Pour activer le déclenchement automatique sur `push` et `Pull Request` avec le plugin installé **GitHub Branch Source** :

1. Créer un job **Multibranch Pipeline** (ex. `SmartCampus-Multibranch`) avec source **GitHub** (`VisualVibe-oss` / `smartCampus`), `Script Path: backend/demo/Jenkinsfile`.
2. Dans **Behaviors** :
   - **Discover branches** : *Exclude branches that are also filed as PRs* (ou *All branches* selon le besoin).
   - **Discover pull requests from origin** : *Merging the pull request with the current target branch revision*.
   - **Discover pull requests from forks** : **Trust = Contributors with Write/Maintain/Admin permission only** (jamais *Everyone* sur un hôte disposant d'un démon Docker personnel).
3. Dans **GitHub → Settings → Webhooks** (droits administrateur du dépôt requis) :
   - Ajouter le webhook `https://<url-publique-jenkins>/github-webhook/` (Content-Type `application/json`, événements `push` et `pull_request`, secret webhook partagé).
   - *Note* : tant que Jenkins tourne uniquement sur `http://127.0.0.1:8090` (boucle locale), GitHub ne peut pas pousser de webhook directement ; en local, utiliser un polling périodique SCM (`Scan Multibranch Pipeline Triggers`) ou un tunnel contrôlé uniquement pour des tests autorisés.

---

## 3. Politique de qualité et de sécurité des PR (`SC-28`)

### Protection de la branche `main` sur GitHub

Le dépôt dispose actuellement d'un ruleset actif `restricte-changes` (interdiction de suppression et de force-push). Pour verrouiller complètement la qualité des PR (action réservée à un administrateur du dépôt GitHub) :

1. Aller dans **Settings → Rules → Rulesets** (ou **Branches → Branch protection rules**) sur `main`.
2. Activer :
   - **Require a pull request before merging** (au moins 1 approbation de revue).
   - **Require status checks to pass before merging** → sélectionner le statut publié par Jenkins (`continuous-integration/jenkins/pr-merge` ou le contexte du job Multibranch) et activer **Require branches to be up to date before merging**.
   - Interdire le contournement (`bypass`) pour les fusions standard.

### Sécurité des PR externes / non fiables

- **Aucun secret ni accès de déploiement** sur les builds de PR.
- Si `env.CHANGE_FORK` est renseigné (PR issue d'un fork externe) et que l'agent ne déclare pas `ISOLATED_CI_AGENT=true`, le pipeline **refuse l'accès au démon Docker personnel** (n'exécute ni `Testcontainers`, ni `docker build`, ni `docker compose`) et limite l'exécution aux tests H2 isolés, en attendant une exécution sur un agent sandboxé dédié ou une revue de confiance par un mainteneur.

### Trouver les journaux et résultats d'une exécution Jenkins

1. Ouvrir `http://localhost:8090/job/<nom-du-job>/`.
2. Cliquer sur le numéro du build (ex. `#1`, `#2`) dans **Historique des builds**.
3. Consulter :
   - **Sortie de la console** (`/console`) pour les journaux horodatés complets.
   - **Pipeline Overview / Stage View** pour identifier immédiatement l'étape verte, rouge ou bloquée/ignorée.
   - **Test Result** (`/testReport`) pour le détail des tests JUnit Surefire (H2) et Failsafe (PostgreSQL 17).
   - **Build Artifacts** (`ci-artifacts/*.json`) pour les bilans synthétiques non sensibles (SHA, image ID, compteurs JUnit, contrôles Compose).

---

## 4. Scénario contrôlé d'échec volontaire (`SC-28`)

Pour prouver que la porte qualité bloque les étapes aval **sans jamais commiter ni pousser un test cassé sur `main`** :

- Le test [`CiFailureDrillTest.java`](../../backend/demo/src/test/java/com/example/demo/CiFailureDrillTest.java) est annoté `@Tag("ci-failure-drill")` et **exclu par défaut** de Surefire (`<excludedGroups>ci-failure-drill</excludedGroups>` dans `pom.xml`). Les exécutions normales conservent exactement **232 + 163 = 395** tests (`0` échec, `0` ignoré).
- En activant explicitement `RUN_CONTROLLED_FAILURE_DRILL=true` sur Jenkins (ou localement `.\mvnw.cmd -B clean verify -Pci-failure-drill -Dsmartcampus.ci.injectFailure=true`), Surefire exécute ce scénario, échoue avec une assertion JUnit explicite, publie le rapport JUnit en échec et bloque immédiatement les étapes Docker et Compose.

---

## 5. Prise en charge Windows et Linux

- **Windows** : PowerShell natif (`powershell.exe` 5.1+) exécute les scripts `backend/scripts/ci-*.ps1` avec propagation stricte de `$LASTEXITCODE` (les sorties `stderr` informatives de BuildKit/Maven ne provoquent pas de faux positifs, tandis que tout code retour non nul interrompt immédiatement l'étape).
- **Linux** : `Jenkinsfile` détecte `isUnix()` et utilise `pwsh` s'il est installé, sinon bascule sur le script POSIX [`backend/scripts/ci-linux.sh`](../../backend/scripts/ci-linux.sh) (`sh` + `python3` + `docker`).
