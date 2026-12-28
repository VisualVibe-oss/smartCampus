# Jenkins dans SmartCampus

## Démonstration locale avec SmartCampus-Demo

Le job `SmartCampus-Demo` lit le [Jenkinsfile à la racine](../../Jenkinsfile) sur la branche `*/main`.
Jenkins interroge GitHub toutes les deux minutes avec `pollSCM('H/2 * * * *')`.
Une fusion dans `main` déclenche le pipeline dès que Jenkins détecte la nouvelle révision.

L’agent Windows doit avoir accès à Docker Desktop et au contexte Kubernetes `docker-desktop`.
Le namespace `smartcampus-demo` doit déjà contenir les déploiements `postgres`, `smartcampus` et `smartcampus-frontend`.

| Étape | Action |
| --- | --- |
| 1. Git | Jenkins récupère le code et affiche la branche et le SHA du commit. |
| 2. Backend | Maven exécute les tests, y compris ceux du profil `postgres-it`, et Jenkins publie les résultats JUnit. |
| 3. Frontend | npm installe les dépendances, puis lance la vérification des types, ESLint, les tests et la compilation Next.js. |
| 4. Terraform | Jenkins vérifie le format et la validité de la configuration Kubernetes sans exécuter `apply`. |
| 5. Docker | Jenkins construit les deux images locales avec le même tag `ci-<numéro du build>-<SHA complet>`. |
| 6. Kubernetes | Sur `origin/main`, Jenkins met à jour le backend puis le frontend et attend que chaque déploiement soit prêt. |
| 7. Vérification | Sur `origin/main`, Jenkins vérifie depuis le pod Next.js que `/login` répond 200 et que `/api/auth/me` répond 401 sans session. |

Terraform gère le namespace `smartcampus-test` et sa demande de volume persistant `postgres-data`.
Le déploiement de la démo cible `smartcampus-demo` et conserve son volume PostgreSQL.

### Vérifier le déclenchement automatique

1. Fusionner une pull request dans `main` et laisser Jenkins démarrer le build sans intervention.
2. Dans la console, vérifier que la cause est `Started by an SCM change` et que le SHA correspond à la nouvelle révision de `main`.
3. Après le succès des sept étapes, comparer le tag des deux images au numéro du build et au SHA.

```powershell
kubectl --context docker-desktop -n smartcampus-demo get deployment smartcampus smartcampus-frontend -o 'custom-columns=NAME:.metadata.name,READY:.status.readyReplicas,IMAGE:.spec.template.spec.containers[0].image'
```

Si aucun build ne démarre après deux cycles, consulter le journal de scrutation Git (Polling Log) du job et vérifier la branche surveillée.

## Intégration continue du backend et qualité des PR (`SC-27`, `SC-28`)

Ce document décrit le pipeline déclaratif Jenkins du backend SmartCampus, la référence minimale JUnit centralisée, les scripts CI versionnés, la sécurité des builds non fiables au niveau Jenkins, la configuration des jobs (dont `Poll SCM`) et la procédure de validation (exécution verte et scénario d'échec contrôlé).

> **Périmètre CI (`SC-27`, `SC-28`) & séparation CD (`SC-47`)** : `backend/demo/Jenkinsfile` reste dédié à l'intégration continue (8 étapes inchangées, aucun identifiant de déploiement ni publication externe). La livraison continue (CD) est isolée dans le job séparé **`SmartCampus-CD`** ([`infra/cd/Jenkinsfile.cd`](../../infra/cd/Jenkinsfile.cd)) documenté dans [`docs/ci/cd-pipeline.md`](./cd-pipeline.md).

---

## 1. Architecture du pipeline (`backend/demo/Jenkinsfile`)

Le job `SmartCampus-CI` utilise le fichier [`backend/demo/Jenkinsfile`](../../backend/demo/Jenkinsfile). Les sections suivantes détaillent ce pipeline backend.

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

1. **Checkout & Revision** (`5 min`) : checkout SCM unique à la racine, vérification de la structure racine (`backend/Dockerfile`, `compose.yaml`, `backend/demo/pom.xml`, `backend/demo/Jenkinsfile`, `backend/scripts/junit-baseline.json`), capture du SHA complet (`git rev-parse HEAD`), horodatage UTC, tag immuable `sha-<SHA>`, nom de projet Compose strictement unique incluant le job, le numéro de build et le SHA (`smartcampus-ci-<job>-b<BUILD>-<SHORT_SHA>`), et fichier `.env` temporaire privé dans `WORKSPACE_TMP`.
2. **Prerequisites & CI Script Self-Tests** (`5 min`) :
   - Sur Linux, vérifie immédiatement la présence obligatoire de `pwsh` (PowerShell 7+).
   - Exécute [`backend/scripts/ci-check-prereqs.ps1`](../../backend/scripts/ci-check-prereqs.ps1) (identité réelle de l'agent, Git, JDK 21, Maven Wrapper, Docker Engine, Docker Compose, PowerShell + audit informatif `kubectl`, `terraform` et frontend `SC-95`).
   - Exécute [`backend/scripts/test-ci-scripts.ps1`](../../backend/scripts/test-ci-scripts.ps1) : 9 tests JUnit XML synthétiques + 5 simulations de pannes de nettoyage Compose (via shim isolé, sans toucher au Docker personnel).
3. **Maven Build & Tests (H2 + PostgreSQL 17)** (`15 min`) : exécute `mvnw -B clean verify -Ppostgres-it` depuis `backend/demo`. Publie les rapports JUnit XML **même en cas d'échec** (`finally`), puis vérifie via [`backend/scripts/ci-verify-junit.ps1`](../../backend/scripts/ci-verify-junit.ps1) la conformité stricte par rapport à la référence centralisée [`backend/scripts/junit-baseline.json`](../../backend/scripts/junit-baseline.json) (**≥ 232 Surefire H2**, **≥ 163 Failsafe PostgreSQL 17**, **≥ 395 au total**, `0` échec, `0` erreur, `0` ignoré, `0` doublon). Les augmentations de tests sont acceptées ; toute baisse sous les seuils est refusée sauf mise à jour explicitement documentée et revue de `junit-baseline.json`.
4. **Docker Build & Image Verification** (`10 min`) : exécute [`backend/scripts/ci-build-and-verify-image.ps1`](../../backend/scripts/ci-build-and-verify-image.ps1) depuis la racine avec `backend/Dockerfile` (sélection déterministe d'un unique JAR Spring Boot exécutable contenant `BOOT-INF/classes/`). Renseigne `VCS_REF`, `IMAGE_VERSION=sha-<SHA>` et `BUILD_DATE` UTC, contrôle SHA/labels/Image ID, puis exécute [`backend/scripts/verify-docker-image.ps1`](../../backend/scripts/verify-docker-image.ps1).
5. **Docker Compose Isolated Smoke Test** (`6 min`) : positionne `COMPOSE_INITIALIZED=true` puis exécute [`backend/scripts/ci-compose-smoke.ps1`](../../backend/scripts/ci-compose-smoke.ps1) (blocage sans `POSTGRES_PASSWORD`, port libre sur `127.0.0.1`, fichier `.env` privé, contrôle Image ID démarré, attente `healthy` bornée, Flyway `V1`–`V10`, `0` compte démo par défaut, readiness `200`, `/api/rooms` anonyme `401`, auth/catalogue `200`, interdiction admin étudiant `403`, logout `204`).
6. **Frontend Module Audit (`SC-95`)** (`2 min`) : vérifie objectivement l'absence actuelle de module Next.js sans déclarer de succès fictif.
7. **Terraform Validation (`SC-50`)** (`5 min`) : exécute [`backend/scripts/ci-terraform-validate.ps1`](../../backend/scripts/ci-terraform-validate.ps1) sur `infra/terraform/environments/smartcampus-k8s/` — vérifie la disponibilité de Terraform, la présence et l'intégrité du fichier de verrouillage `.terraform.lock.hcl`, l'absence de tout fichier sensible local (`.tfstate`, `.tfplan`, `.tfvars` réels, `backend.hcl`), `terraform fmt -check -recursive`, `terraform init -backend=false -input=false -lockfile=readonly` et `terraform validate -no-color` dans une copie temporaire isolée. **Aucun `terraform apply` automatique** ni aucun accès cluster / kubeconfig administrateur n'est utilisé en CI.
8. **CI Summary Report** (`2 min`) + **`post { always }`** :
   - Ne lance le nettoyage Docker (`ci-compose-cleanup.ps1`) **que si `COMPOSE_INITIALIZED == 'true'`** (évite tout appel Docker inutile si le build échoue avant Compose).
   - Supprime toujours les fichiers `.env` temporaires (même si Docker échoue), vérifie la disparition effective des conteneurs, volumes et réseaux du projet CI (`label=com.docker.compose.project=<projet>`), et ne masque jamais un échec (`exit 1` si incomplet).
   - En cas d'échec de nettoyage : **conserve `FAILURE`/`ABORTED`** si le build était déjà en échec, sinon passe le build au minimum à **`UNSTABLE`**.
   - **Réécrit le bilan `ci-artifacts/ci-summary.json` dans `post { always }` après le nettoyage** afin que le champ `result` (ainsi que `cleanupStatus`, `cleanupAnomaly`, `terraformValidated` et `cdHandoffEligible`) reflète exactement le résultat final réel du build (`SUCCESS`, `UNSTABLE`, `FAILURE` ou `ABORTED`), et génère le manifeste de passation non sensible `ci-artifacts/cd-release-manifest.json`.
   - Si le paramètre optionnel `TRIGGER_CD_HANDOFF=true` est activé sur `SmartCampus-CI` (`main`) et que `cdHandoffEligible=true`, transmet de manière asynchrone l'identité du build réussi (`SOURCE_CI_JOB`, `SOURCE_CI_BUILD_NUMBER`, `EXPECTED_GIT_SHA`) au job séparé `SmartCampus-CD` (voir [`docs/ci/cd-pipeline.md`](./cd-pipeline.md)).
   - Archive uniquement les bilans JSON non sensibles (`ci-artifacts/*.json`).

---

## 2. Configuration des jobs Jenkins et déclenchement automatique (`Poll SCM`)

### Job principal conservé : `SmartCampus-CI`

- **URL locale** : `http://localhost:8090/job/SmartCampus-CI/`
- **Type** : Pipeline (`Pipeline script from SCM`) — **branche unique de confiance**
- **SCM** : Git — `https://github.com/VisualVibe-oss/smartCampus.git`
- **Branche** : `*/main`
- **Script Path** : `backend/demo/Jenkinsfile`
- **Lightweight checkout** : activé

#### Activer le déclenchement automatique local par `Poll SCM` (`H/5 * * * *`)

Sans exposer Jenkins sur Internet ni créer de tunnel public, la méthode sûre en environnement local pour déclencher `SmartCampus-CI` automatiquement sur chaque nouveau commit fusionné dans `main` est **Poll SCM** :

1. Se connecter à `http://localhost:8090/` dans l'interface graphique Jenkins.
2. Ouvrir le job **`SmartCampus-CI`** → cliquer sur **Configurer**.
3. Dans la section **Déclencheurs (Triggers)**, cocher **Scruter l'outil de gestion de version (Poll SCM)**.
4. Dans le champ **Planning (Schedule)**, saisir exactement :
   ```cron
   H/5 * * * *
   ```
   *(Interroge `origin/main` toutes les 5 minutes de façon répartie ; ne déclenche un build que si le SHA de `main` a changé.)*
5. Cliquer sur **Enregistrer**.

> **Important** : ne jamais modifier les fichiers internes sous `JENKINS_HOME` pour configurer les jobs ou l'authentification.

### Job de validation de branche séparé : `SmartCampus-CI-Validation`

- **URL locale** : `http://localhost:8090/job/SmartCampus-CI-Validation/`
- **Branche** : `*/ci/SC-27-backend-jenkins` (déclenchement manuel uniquement, sans `Poll SCM`).
- Permet de valider le pipeline (build vert + build d'échec contrôlé `RUN_CONTROLLED_FAILURE_DRILL=true`) avant fusion sans altérer `SmartCampus-CI` ni son historique.

---

## 3. Sécurité des builds non fiables et politique des PR (`SC-28`)

### Principe fondamental : l'isolation se fait dans Jenkins, pas dans le `Jenkinsfile`

Un contributeur externe ouvrant une Pull Request depuis un fork **contrôle le contenu du `Jenkinsfile` de sa branche**. Par conséquent, vérifier `env.CHANGE_FORK` à l'intérieur du `Jenkinsfile` **ne constitue pas une frontière de sécurité** (uniquement un garde-fou secondaire de défense en profondeur).

### Mesures appliquées sur le contrôleur local (`built-in` avec Docker Desktop personnel)

1. **Aucune exécution automatique de forks ou de branches non approuvées** :
   - `SmartCampus-CI` est strictement borné à `*/main` (code déjà revu et fusionné).
   - `SmartCampus-CI-Validation` est un job manuel ciblant explicitement une branche interne de confiance.
   - Aucun job Multibranch Pipeline découvrant les PR externes/forks ne doit être activé sur ce contrôleur personnel.
2. **Zéro accès aux ressources personnelles depuis du code non fiable** : aucun secret, aucun accès au démon Docker Desktop personnel, aucun contexte Kubernetes (`kubeconfig`) ni état Terraform n'est exposé à des PR externes.

### Architecture cible pour l'exécution future des PR externes (agent dédié isolé)

Si l'équipe active ultérieurement un **Multibranch Pipeline** GitHub Branch Source pour valider automatiquement les PR :

1. **Contrôleur Jenkins** : passer le nombre d'exécuteurs du nœud `built-in` à **`0`** afin qu'aucun build de code dépôt ne s'exécute sur l'hôte du contrôleur.
2. **Agent dédié isolé** : provisionner un agent Linux éphémère/sandboxé (VM dédiée ou conteneur sans accès au Docker Desktop personnel, sans `kubeconfig`, sans credentials de déploiement ni fichiers hôtes), étiqueté par exemple `smartcampus-ci-isolated`.
3. **Politique de confiance GitHub Branch Source** :
   - **Discover pull requests from forks** → **Trust** = *Contributors with Write/Maintain/Admin permission only* (ou *Nobody*). Ainsi Jenkins refuse d'exécuter un `Jenkinsfile` modifié par un tiers non approuvé **avant** le démarrage du pipeline.
   - Aucun credential de déploiement ou de registre accessible aux jobs de PR.

### Protection de la branche `main` sur GitHub

Le dépôt dispose actuellement du ruleset `restricte-changes` (interdiction de suppression et de force-push). L'activation des *Required Status Checks* et des revues obligatoires avant fusion relève d'un administrateur du dépôt GitHub (**Settings → Rules → Rulesets**).

### Trouver les journaux et résultats d'une exécution Jenkins

1. Ouvrir `http://localhost:8090/job/<nom-du-job>/` → cliquer sur le numéro de build.
2. Consulter **Sortie de la console** (`/console`), **Pipeline Overview / Stage View**, **Test Result** (`/testReport`) et **Build Artifacts** (`ci-artifacts/*.json`).

---

## 4. Scénario contrôlé d'échec volontaire (`SC-28`)

- [`CiFailureDrillTest.java`](../../backend/demo/src/test/java/com/example/demo/CiFailureDrillTest.java) (`@Tag("ci-failure-drill")`) est exclu par défaut de Surefire (`<excludedGroups>ci-failure-drill</excludedGroups>`).
- En build normal, la suite complète exécute **232 + 163 = 395** tests (`0` échec, `0` ignoré).
- Avec `RUN_CONTROLLED_FAILURE_DRILL=true` sur Jenkins (ou `.\mvnw.cmd -B test -Pci-failure-drill "-Dsmartcampus.ci.injectFailure=true"`), Surefire exécute ce scénario, publie `1` échec JUnit, met le build en `FAILURE`, bloque toutes les étapes aval (4 à 7) et n'exécute pas de nettoyage Docker puisque l'étape Compose n'a pas été initialisée.

---

## 5. Support Windows et Linux (état de validation réel)

- **Windows (`built-in` Jenkins LTS 2.580.3)** : **validé en exécution réelle** (PowerShell 5.1, JDK 21, Docker Desktop, Compose v5.8.1, `SmartCampus-CI-Validation`).
- **Linux** : `Jenkinsfile` exige explicitement **`pwsh` (PowerShell 7+)** dès l'étape 2 (`Prerequisites & CI Script Self-Tests`) et exécute exactement les mêmes scripts communs `backend/scripts/ci-*.ps1` (et la même référence `backend/scripts/junit-baseline.json`), supprimant toute divergence entre Windows et Linux.
  - **Limite documentée** : le pipeline n'a **pas encore été exécuté sur un agent Jenkins Linux réel** ; la compatibilité Linux complète ne sera déclarée qu'après validation effective sur un agent Linux équipé de `pwsh`, JDK 21 et Docker Engine.
