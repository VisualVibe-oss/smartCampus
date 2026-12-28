# Intégration continue Jenkins sur `main` (`SC-27`, `SC-28`)

Ce document décrit les pipelines Jenkins SmartCampus, la référence minimale JUnit, la sécurité des builds privilégiés, la configuration versionnée des jobs et les validations CI backend/frontend. Le job principal CI reste configuré sur `main`; le Jenkinsfile autorise aussi explicitement `test/devops` pour les essais manuels. Les Pull Requests et forks ne sont pas exécutés.

> **Périmètre CI/CD** : `backend/demo/Jenkinsfile` valide backend et frontend puis construit les deux images taguées par SHA. La livraison contrôlée est isolée dans **`SmartCampus-CD`** ([`infra/cd/Jenkinsfile.cd`](../../infra/cd/Jenkinsfile.cd)).

---

## 1. Architecture du pipeline (`backend/demo/Jenkinsfile`)

Le dépôt conserve un **unique** Jenkinsfile au chemin historique **`backend/demo/Jenkinsfile`** afin de préserver la compatibilité du job existant `SmartCampus-CI`.

### Propriétés globales

| Option | Valeur | Rôle |
| --- | --- | --- |
| `agent` | `label 'smartcampus-windows-local'` | Utilise l'agent Windows local distinct ; le contrôleur built-in reste à zéro exécuteur. |
| `skipDefaultCheckout(true)` | Activé | **Checkout unique** à la racine du dépôt (supprime le double checkout SCM). |
| `timeout` global | `30 MINUTES` (+ délais par étape) | Empêche tout build bloqué indéfiniment. |
| `buildDiscarder` | 20 builds / 30 jours ; 10 artefacts / 14 jours | Rétention bornée des journaux et bilans. |
| `disableConcurrentBuilds` | `abortPrevious: false` | Prévient les exécutions et tests concurrents. |
| `timestamps()` | Activé | Horodatage systématique des journaux console. |

### Étapes du pipeline

1. **Checkout & Revision** (`5 min`) : checkout SCM unique à la racine, vérification de la structure racine (`backend/Dockerfile`, `compose.yaml`, `backend/demo/pom.xml`, `backend/demo/Jenkinsfile`, `backend/scripts/junit-baseline.json`), capture du SHA complet (`git rev-parse HEAD`), horodatage UTC, tag immuable `sha-<SHA>`, nom de projet Compose strictement unique incluant le job, le numéro de build et le SHA (`smartcampus-ci-<job>-b<BUILD>-<SHORT_SHA>`), et fichier `.env` temporaire privé dans `WORKSPACE_TMP`.
2. **Prerequisites & CI Script Self-Tests** (`10 min`) :
   - Sur l’agent Windows CI, exécute les scripts avec le step Jenkins `powershell` (Windows PowerShell 5.1 ou supérieur). Les scripts CI sous Linux, s’ils sont utilisés séparément, exigent toujours PowerShell 7 (`pwsh`).
   - Exécute [`backend/scripts/ci-check-prereqs.ps1`](../../backend/scripts/ci-check-prereqs.ps1) (identité réelle de l'agent, Git, JDK 21 ou supérieur, Maven Wrapper, Docker Engine, Docker Compose, PowerShell, `kubectl`, Terraform et prérequis frontend).
   - Exécute [`backend/scripts/test-ci-scripts.ps1`](../../backend/scripts/test-ci-scripts.ps1) : tests JUnit et nettoyage Compose simulé, validation Terraform, garde-fous de secrets/destroy et suite complète de tests CD/rollback.
3. **Maven Build & Tests (H2 + PostgreSQL 17)** (`15 min`) : exécute `mvnw -B clean verify -Ppostgres-it` depuis `backend/demo`. Publie les rapports JUnit XML **même en cas d'échec** (`finally`), puis vérifie via [`backend/scripts/ci-verify-junit.ps1`](../../backend/scripts/ci-verify-junit.ps1) la conformité stricte par rapport à la référence centralisée [`backend/scripts/junit-baseline.json`](../../backend/scripts/junit-baseline.json) (**≥ 232 Surefire H2**, **≥ 163 Failsafe PostgreSQL 17**, **≥ 395 au total**, `0` échec, `0` erreur, `0` ignoré, `0` doublon). Les augmentations de tests sont acceptées ; toute baisse sous les seuils est refusée sauf mise à jour explicitement documentée et revue de `junit-baseline.json`.
4. **Docker Build & Image Verification** (`10 min`) : exécute [`backend/scripts/ci-build-and-verify-image.ps1`](../../backend/scripts/ci-build-and-verify-image.ps1) depuis la racine avec `backend/Dockerfile` (sélection déterministe d'un unique JAR Spring Boot exécutable contenant `BOOT-INF/classes/`). Renseigne `VCS_REF`, `IMAGE_VERSION=sha-<SHA>` et `BUILD_DATE` UTC, contrôle SHA/labels/Image ID, puis exécute [`backend/scripts/verify-docker-image.ps1`](../../backend/scripts/verify-docker-image.ps1).
5. **Docker Compose Isolated Smoke Test** (`6 min`) : positionne `COMPOSE_INITIALIZED=true` puis exécute [`backend/scripts/ci-compose-smoke.ps1`](../../backend/scripts/ci-compose-smoke.ps1) (blocage sans `POSTGRES_PASSWORD`, port libre sur `127.0.0.1`, fichier `.env` privé, contrôle Image ID démarré, attente `healthy` bornée, Flyway `V1`–`V10`, `0` compte démo par défaut, readiness `200`, `/api/rooms` anonyme `401`, auth/catalogue `200`, interdiction admin étudiant `403`, logout `204`).
6. **Frontend checks** (`10 min`) : `npm ci` avec `frontend/package-lock.json`, lint, typecheck, Vitest/JUnit et build Next.js.
7. **Frontend image** (`10 min`) : construit puis vérifie `smartcampus-frontend:sha-<SHA>` et son Image ID.
8. **Terraform Validation** (`5 min`) : contrôle `fmt`, lockfile versionné, init backend désactivé, validate et hygiène sans état ni secrets. Aucun apply n'est lancé par la CI.
9. **CI Summary Report** + **`post { always }`** :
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
- **Type** : Pipeline (`Pipeline script from SCM`) — job principal de confiance
- **SCM** : Git — `https://github.com/VisualVibe-oss/smartCampus.git`
- **Branche normale** : `*/main` ; pour tester la branche autorisée, configurer temporairement `*/test/devops`
- **Script Path** : `backend/demo/Jenkinsfile`
- **Lightweight checkout** : activé

#### Déclencheur versionné `Poll SCM` (`H/5 * * * *`)

Sans exposer Jenkins sur Internet ni créer de tunnel public, la méthode sûre en environnement local pour déclencher `SmartCampus-CI` automatiquement sur chaque nouveau commit fusionné dans `main` est **Poll SCM** :

L'exemple [`infra/cd/smartcampus-ci-job-config.xml.example`](../../infra/cd/smartcampus-ci-job-config.xml.example) borne le job à `*/main`, pointe vers `backend/demo/Jenkinsfile` et contient `Poll SCM` `H/5 * * * *`. Cette configuration est versionnée, mais le déclencheur reste inactif jusqu'à import/configuration effective dans Jenkins. Après import, un nouveau commit détecté sur `main` lance la CI. Le handoff CI→CD est activé par défaut dans le Jenkinsfile et ne passe que si le build final est `SUCCESS`, sans anomalie de nettoyage, et éligible sur le job/dépôt/branche de confiance.

> **Important** : ne jamais modifier les fichiers internes sous `JENKINS_HOME` pour configurer les jobs ou l'authentification.

Un éventuel ancien job `SmartCampus-CI-Validation` n’est pas la configuration versionnée de `SmartCampus-CI` et son état courant n’est pas vérifiable depuis le dépôt. Le job principal reste configuré sur `main`; pour les essais, seule la branche explicitement autorisée `test/devops` peut être sélectionnée. Le scénario d’échec contrôlé reste réservé à une exécution manuelle et à un contexte prévu pour cela.

---

## 3. Périmètre `main`, Pull Requests et statut GitHub

### Limite des Pull Requests

Le job normal `SmartCampus-CI` est configuré depuis SCM sur `*/main`, avec `backend/demo/Jenkinsfile` comme Script Path. Le Jenkinsfile accepte aussi `test/devops` pour un essai manuel lorsque la branche SCM du job est temporairement réglée sur `*/test/devops`. Il n’y a pas de job Multibranch PR, de découverte de PR/forks ni de scan de branches; les PR et forks restent refusés. La fusion n’est pas effectuée automatiquement par Jenkins.

L’agent `smartcampus-windows-local` a accès au démon Docker Desktop et potentiellement au kubeconfig; ses droits sont privilégiés. Réserver ce label au code de confiance de `main` et de la branche de test contrôlée `test/devops`; ne pas l’utiliser pour des PR ou forks. Le contrôleur Jenkins doit rester à zéro exécuteur. Cette CI ne constitue pas un contrôle de statut préalable à la fusion.

### Interrogation SCM et publication d’un statut

`Poll SCM` est une interrogation périodique sortante depuis Jenkins vers le dépôt Git. Dans la configuration normale, elle détecte les changements de `main`; un essai manuel de `test/devops` nécessite de régler explicitement la branche SCM sur cette branche. Elle n’exige ni webhook entrant, ni ngrok. Pour un dépôt public, le checkout Git HTTPS et le polling Git peuvent généralement être configurés sans credential de lecture; le plugin Git utilise le polling distant `git ls-remote` dans les cas compatibles ([documentation Git Jenkins](https://www.jenkins.io/doc/pipeline/steps/params/scmgit/)). Les réglages réels doivent être vérifiés dans Jenkins.

La publication du résultat est une opération distincte : après avoir testé un SHA de `main`, un plugin Jenkins peut appeler l’API GitHub Commit Statuses et publier `pending`, `success` ou `failure` avec un contexte identifiable. Le plugin `GitHub Status Wrapper` est une option Jenkins pour encadrer les étapes du pipeline et publier ces transitions ([documentation Jenkins](https://www.jenkins.io/doc/pipeline/steps/pipeline-gitstatuswrapper/)). Il faut alors configurer dans Jenkins un credential dédié au dépôt, avec uniquement la permission fine-grained `Commit statuses: write` (et les permissions de lecture de métadonnées demandées par GitHub), puis sélectionner ce credential dans le plugin; ne pas mettre de token dans Git/Jenkinsfile. **Le Jenkinsfile versionné n’appelle pas actuellement ce wrapper : aucun statut GitHub n’est publié par ce dépôt tant que cette intégration n’a pas été ajoutée puis configurée.** GitHub exige la permission d’écriture `Commit statuses` pour créer un commit status ([documentation de l’API GitHub](https://docs.github.com/en/rest/commits/statuses?apiVersion=2022-11-28)). Le token partagé précédemment dans le chat n’est pas employé ici et doit être révoqué/renouvelé par son propriétaire.

Le statut obtenu concerne le commit testé sur `main`. Il ne devient pas un contrôle de PR rétroactivement et ne bloque pas une PR avant sa fusion. Après une première publication, relever dans GitHub le contexte exact. GitHub permet de sélectionner un contexte dans **Settings → Rules → Rulesets → Require status checks to pass**, mais ce pipeline ne publie aucun statut sur la tête d’une PR non fusionnée : sélectionner son contexte comme contrôle obligatoire avant fusion laisserait donc la PR sans résultat Jenkins et pourrait bloquer sa fusion. Aucun statut ni ruleset n’est affirmé actif par ce dépôt.

### Étapes manuelles Jenkins

1. Créer ou modifier `SmartCampus-CI` en **Pipeline script from SCM**, dépôt `https://github.com/VisualVibe-oss/smartCampus.git`, branche `*/main`, Script Path `backend/demo/Jenkinsfile`, checkout léger activé.
2. Dans **Build Triggers**, cocher **Poll SCM** et saisir `H/5 * * * *`. Aucun déclencheur webhook ni découverte PR n’est nécessaire.
3. Vérifier que le contrôleur built-in a zéro exécuteur et que le worker Windows connecté porte le label `smartcampus-windows-local`.
4. Si le statut GitHub est souhaité, installer le plugin `GitHub Status Wrapper`, configurer son credential de moindre privilège puis intégrer explicitement son wrapper dans le Jenkinsfile autour des étapes à publier. Faire ensuite un build de `main` et relever le contexte publié. Ce réglage et la publication ne sont pas actifs par le seul fait que les fichiers XML d’exemple soient versionnés.

### Étapes manuelles GitHub

Vérifier le statut publié sur le SHA de `main`. Si un ruleset est voulu, un administrateur peut choisir ce contexte dans **Settings → Rules → Rulesets**. Ne pas le présenter comme une protection Jenkins pré-fusion : le build arrive après que le commit est sur `main`. Les protections existantes et leur état doivent être vérifiés dans l’interface GitHub; le dépôt local n’en fournit pas la preuve.

### Scénarios de vérification après configuration

- Pousser un commit de test sur `main` et confirmer que le prochain poll (au plus tard environ cinq minutes, selon la phase Jenkins) lance un build pour le SHA exact.
- Introduire dans un commit de test sur `main` une panne contrôlée non destructive (par exemple le paramètre existant `RUN_CONTROLLED_FAILURE_DRILL=true`), puis confirmer un build `FAILURE` et un statut GitHub `failure` pour ce SHA. Revenir ensuite à un commit sain; ne pas fusionner ce test comme changement applicatif.
- Vérifier qu’une branche autre que `main` ou `test/devops` est refusée par le Jenkinsfile et qu’une PR ouverte/mise à jour n’a aucun statut Jenkins de ce pipeline avant fusion.
- Confirmer dans la console que les images portent `sha-<SHA>` et que le manifeste de provenance indique le même SHA; la CI ne fait aucun `kubectl apply` ni `terraform apply`.

### Trouver les journaux et résultats d'une exécution Jenkins

1. Ouvrir `http://localhost:8090/job/<nom-du-job>/` → cliquer sur le numéro de build.
2. Consulter **Sortie de la console** (`/console`), **Pipeline Overview / Stage View**, **Test Result** (`/testReport`) et **Build Artifacts** (`ci-artifacts/*.json`).

---

## 4. Scénario contrôlé d'échec volontaire (`SC-28`)

- [`CiFailureDrillTest.java`](../../backend/demo/src/test/java/com/example/demo/CiFailureDrillTest.java) (`@Tag("ci-failure-drill")`) est exclu par défaut de Surefire (`<excludedGroups>ci-failure-drill</excludedGroups>`).
- En build normal, la suite complète exécute **232 + 163 = 395** tests (`0` échec, `0` ignoré).
- Avec `RUN_CONTROLLED_FAILURE_DRILL=true` sur Jenkins (ou `.\mvnw.cmd -B test -Pci-failure-drill "-Dsmartcampus.ci.injectFailure=true"`), Surefire exécute ce scénario, publie `1` échec JUnit, met le build en `FAILURE`, bloque toutes les étapes aval (4 à 7) et n'exécute pas de nettoyage Docker puisque l'étape Compose n'a pas été initialisée.

---

## 5. Agent Windows local

Les Jenkinsfiles CI et CD ciblent exclusivement le label `smartcampus-windows-local` et refusent un agent Unix. La CI exécute les scripts avec le step Jenkins `powershell` (Windows PowerShell 5.1 ou supérieur) ; la CD utilise encore `pwsh` (PowerShell 7). Le build Maven CI utilise `mvnw.cmd`. Le contrôleur Jenkins doit rester à zéro exécuteur; seul l’agent Windows local exécute les pipelines. Le job CI et le handoff CD sont limités à `SmartCampus-CI` sur `main`; les PR/forks sont refusés par le Jenkinsfile et ne sont pas testés avant fusion.

Sous le compte Windows qui lance l’agent, rendre accessibles Git, un JDK 21 ou supérieur, Windows PowerShell 5.1 ou supérieur pour la CI, Node.js/npm, Docker Desktop avec Compose et Kubernetes, Terraform et `kubectl`. PowerShell 7 reste requis si le job CD est également exécuté sur cet agent. Vérifier les accès depuis ce compte de service, pas depuis une autre session Windows. L’accès à Docker et au kubeconfig donne des droits privilégiés à l’agent.

Le label Windows seul ne suffit pas à rendre les pipelines opérationnels. L’agent doit être connecté et les outils dans son `PATH` système ; Jenkins doit disposer du step `powershell` pour la CI et du step `pwsh` si la CD est utilisée. Docker Desktop doit être en mode conteneurs Linux, Kubernetes activé, et le même compte de service doit voir le daemon qui contient les images locales utilisées ensuite par la CD. Le contrôleur et l’agent peuvent être sur le même PC, mais doivent rester des processus distincts; aucun build ne tourne sur le contrôleur.

Vérification à lancer depuis le compte de service de l’agent :

```powershell
whoami
powershell.exe -NoProfile -Command '$PSVersionTable.PSVersion.ToString()'
# Pour utiliser aussi SmartCampus-CD : pwsh --version
git --version
java -version
where.exe java
node --version
npm --version
docker version
docker compose version
terraform version
kubectl config get-contexts -o name
kubectl --context docker-desktop get nodes
Test-Path "$env:USERPROFILE\.smartcampus-state\terraform\smartcampus-k8s"
```

La préparation de Windows est manuelle et hors pipeline : installer/configurer Jenkins, l’agent, Java, PowerShell, Node/npm, Docker Desktop, Terraform, `kubectl`, les credentials nécessaires et leurs permissions avant de créer les jobs. Le playbook Ansible sous `infra/ansible/` est un bootstrap Linux; ne l’exécute pas depuis Windows et il ne participe pas à cette chaîne Windows-only. Le `.env` racine est ignoré par Git et n’est lu par aucun des Jenkinsfiles; le token qu’il contient n’est donc pas automatiquement disponible à Jenkins. Ne copie pas sa valeur dans les logs, le Jenkinsfile ou les artefacts. Aucun publisher GitHub n’est configuré dans le pipeline actuel. La validation réelle reste à exécuter sur la machine Windows cible.
