# Livraison Continue (CD) Backend SmartCampus sur Kubernetes (`SC-47`, `SC-49`)

Ce guide documente le pipeline déclaratif Jenkins de livraison continue **`SmartCampus-CD`** ([`infra/cd/Jenkinsfile.cd`](../../infra/cd/Jenkinsfile.cd)), strictement séparé du pipeline CI **`SmartCampus-CI`** ([`backend/demo/Jenkinsfile`](../../backend/demo/Jenkinsfile)), ainsi que la configuration reproductible Jenkins, les identifiants moindre privilège, le contrat cible filtré Terraform, la séparation validation/autorisation/publication, la protection contre les dérives concurrentes et la procédure de retour arrière sécurisée (`SC-49`).

---

## 1. Architecture CI → CD et séparation validation / autorisation / publication

```mermaid
flowchart LR
    CI["SmartCampus-CI (main uniquement)\n8 etapes CI + post/always\n6 artefacts dont cd-release-manifest.json"]
    GATE["Etape 1 — Provenance & Tete distante\ngit ls-remote refs/heads/main\nAPI Jenkins + 6 artefacts (cd-release-manifest obligatoire, eligibleForCd=true)\nPolitique registre versionnee avant credentials"]
    IMG["Etape 2 — Verrou cible + Verification image\n-VerifyOnly (0 build, 0 login, 0 push)\nlocal-docker-desktop (imageID) ou verification liste positive registre"]
    PLAN["Etape 3 — Contrat Terraform + RBAC + Dry-Run\nCible fixe smartcampus-test (0 tfstate)\nRBAC cible (pvc/postgres-data, pods --subresource=exec)\n--dry-run=server + previous-release.json (PLAN_SNAPSHOT_ONLY)"]
    APPROVAL["Etape 4 — Approbation humaine\nSi DRY_RUN_ONLY=false (defaut: true)\ninput Jenkins + timeout 15 min"]
    DEPLOY["Etape 5 — Re-verification + Publication (si autorise) + Deploiement\nRe-verifie main distant, build CI, image, revision/resourceVersion\nEcrit mutation-receipt.json (NOT_APPLIED -> APPLY_UNCERTAIN -> APPLIED_CONFIRMED)\nApply Deployment/smartcampus seul + 3/3 + imageID + Postgres 1/1"]
    ROLLBACK["Rollback garde (SC-49)\nExige APPLIED_CONFIRMED / ROLLOUT_FAILED\nVerifie cd-operation-id + compatibilite Flyway\nPatch atomique image + annotations de provenance\nStatut final = FAILURE"]
    SMOKE["Etape 6 (optionnelle)\nSmoke HTTP via Service smartcampus:80\ncan-i create pods --subresource=portforward"]

    CI -- "Handoff identite build\n(ou declenchement manuel)" --> GATE
    GATE --> IMG --> PLAN
    PLAN -- "DRY_RUN_ONLY=true (defaut)" --> DONE_DRY["DRY_RUN_SUCCEEDED\n0 publication, 0 ecriture, 0 rollback"]
    PLAN -- "DRY_RUN_ONLY=false" --> APPROVAL --> DEPLOY
    DEPLOY -- "Succes" --> SMOKE
    DEPLOY -- "Echec apres mutation confirmee" --> ROLLBACK
```

### Garanties de sécurité (Missions 30 & 30B)

1. **`DRY_RUN_ONLY=true` par défaut** : tout essai exécuté avec les valeurs par défaut valide la provenance, la politique registre, l'image locale, les droits RBAC et `--dry-run=server`, sans jamais publier d'image, écrire sur le cluster ni déclencher de rollback.
2. **Aucune interpolation Groovy dans `sh`/`powershell`** : `infra/cd/Jenkinsfile.cd` invoque uniquement des blocs littéraux sans interpolation (`'''...'''`) vers [`backend/scripts/cd-invoke-step.ps1`](../../backend/scripts/cd-invoke-step.ps1) et [`backend/scripts/cd-read-json-field.ps1`](../../backend/scripts/cd-read-json-field.ps1). Toutes les valeurs dynamiques et credentials transitent par variables d'environnement validées avant usage (splatting PowerShell, jamais `Invoke-Expression`).
3. **Listes positives versionnées hors paramètres de build** :
   - Cible approuvée fixe : `TARGET_ENV=smartcampus-test` → [`infra/cd/contracts/smartcampus-test.contract.json`](../../infra/cd/contracts/smartcampus-test.contract.json) (5 sorties Terraform non sensibles, tout `.tfstate` refusé).
   - Registres privés autorisés : [`infra/cd/contracts/registry-allowlist.json`](../../infra/cd/contracts/registry-allowlist.json) (`registryModeEnabled: false`, `allowedPrivateRegistries: []` actuellement). Tant qu'aucun registre privé n'est autorisé dans ce fichier versionné, `DELIVERY_MODE=registry` est bloqué **avant** toute demande de credentials Jenkins.
4. **Provenance CI obligatoire et tête distante `main`** :
   - Le manifeste `cd-release-manifest.json` est **strictement obligatoire** (`cd-fetch-jenkins-ci-build.ps1` et `cd-verify-ci-provenance.ps1`), recoupé avec l'API serveur Jenkins (`BuildData`), `ci-summary.json`, `junit-summary.json`, `docker-image-summary.json`, `compose-smoke-summary.json`, `terraform-validate-summary.json`, et doit porter `eligibleForCd=true` et `ciResult=SUCCESS`.
   - La tête distante `refs/heads/main` est vérifiée via `git ls-remote` (et jamais déduite du seul checkout local).
5. **Protection contre les changements concurrents (post-approbation)** :
   - Entre le plan (étape 3) et l'application (étape 5), jusqu'à 15 minutes peuvent s'écouler pendant l'approbation humaine.
   - Juste après l'approbation et avant toute écriture/publication, l'étape 5 revérifie la tête distante `refs/heads/main`, le dernier build `SUCCESS` de `SmartCampus-CI`, l'image locale, et vérifie dans `cd-deploy-backend.ps1` que la `revision`, le `resourceVersion` et l'`image` live de `Deployment/smartcampus` correspondent toujours exactement au plan approuvé. En cas de dérive concurrente, le déploiement s'arrête immédiatement avec **0 écriture** (`REFUS CHANGEMENT CONCURRENT`) et exige un nouveau plan.
6. **Séparation stricte plan / preuve de mutation (`mutation-receipt.json`)** :
   - `previous-release.json` est un instantané de plan ; il n'autorise **jamais** un rollback à lui seul.
   - `mutation-receipt.json` trace l'état exact de mutation attribuable à l'`operationId` de ce build : `NOT_APPLIED` → `APPLY_UNCERTAIN` → `APPLIED_CONFIRMED` → `ROLLOUT_FAILED` / `DEPLOY_SUCCEEDED`.
   - Une erreur avant `kubectl apply` laisse `NOT_APPLIED` → **aucun rollback** (`ROLLBACK_SKIPPED_NO_MUTATION`).
   - Une erreur incertaine sur `kubectl apply` déclenche une **réconciliation en lecture seule** (`kubectl get deployment smartcampus -o json`) ; si l'état reste incertain (`APPLY_UNCERTAIN`), le rollback automatique est **bloqué** (`ROLLBACK_BLOCKED_UNCERTAIN_MUTATION`) au profit d'une reprise manuelle.

---

## 2. Modèle RBAC moindre privilège et portée réelle des droits

Le manifeste [`infra/cd/rbac-smartcampus-cd.yaml`](../../infra/cd/rbac-smartcampus-cd.yaml) sépare strictement le rôle cœur de déploiement des contrôles privilégiés optionnels :

| Objet RBAC | Portée | Justification et limites documentées |
| --- | --- | --- |
| `Role/smartcampus-cd-deployer-role` | Namespace `smartcampus-test` | `get/patch/update` uniquement sur `deployments/smartcampus` ; `get/list/watch` en lecture seule sur `deployments`, `replicasets`, `pods` (requis par `kubectl rollout status` ; **jamais** `create pods` ni `delete pods`) ; `get` ciblé sur `services/smartcampus`, `endpoints/smartcampus`, `configmaps/smartcampus-config`, `secrets/smartcampus-db-secret` et `persistentvolumeclaims/postgres-data`. |
| **Portée réelle de `get secrets` sur `smartcampus-db-secret`** | 1 ressource nommée (`smartcampus-db-secret`) | Dans Kubernetes RBAC, le verbe `get` sur un Secret nommé autorise techniquement la lecture de son champ `data` (Base64). Ce droit est limité à l'unique Secret nommé (jamais `list`, `create`, `update` ou `delete`) et les scripts CD n'invoquent que `kubectl get secret smartcampus-db-secret -o name` sans jamais lire ni journaliser ses données. |
| `Role/smartcampus-cd-flyway-exec-role` *(séparé, privilégié)* | `create` sur `pods/exec` | Permet `kubectl exec` sur le pod PostgreSQL pour lire `flyway_schema_history`. **Attention sécurité** : les noms de pods étant dynamiques, `pods/exec` ne peut pas être borné par `resourceNames` et constitue un droit privilégié sur le namespace. Il est isolé dans un Role distinct : s'il n'est pas lié (ou si `-SkipFlywayCheck` est utilisé), le déploiement marque explicitement `flywayVerified=false` (`UNVERIFIED_SKIPPED`, jamais masqué en succès) et le rollback automatique reste bloqué par sécurité. |
| `Role/smartcampus-cd-smoke-portforward-role` *(séparé, optionnel)* | `create` sur `pods/portforward` | Requis uniquement si `RUN_POST_DEPLOY_SMOKE=true` via `kubectl port-forward`. Vérifié par `kubectl auth can-i create pods --subresource=portforward`. |
| `ClusterRole/smartcampus-cd-cluster-readonly` | `get` sur `namespaces/smartcampus-test` ; `get/list` sur `nodes` | Lecture seule minimale pour contrôler l'état `Active` du namespace et le runtime `docker://` du nœud `docker-desktop`. |

Les contrôles `Test-CdRbacPermissions` dans `backend/scripts/cd-deploy-backend.ps1` correspondent exactement à ces règles :
- PVC vérifié par nom exact issu du contrat : `kubectl auth can-i get persistentvolumeclaims/<postgres_pvc_name>` (jamais `persistentvolumeclaims` générique).
- Sous-ressources vérifiées par la syntaxe Kubernetes exacte : `kubectl auth can-i create pods --subresource=exec` (et `--subresource=portforward` côté smoke), jamais `create pods` ni `create pods/exec`.

---

## 3. Traçabilité d'image : mode local Docker Desktop vs registre privé

| Mode (`DELIVERY_MODE`) | Prérequis | Comportement | Critère publication `SC-47` |
| --- | --- | --- | --- |
| **`local-docker-desktop`** (défaut) | Nœud `docker-desktop` sur runtime `docker://...` partageant le démon Docker local. | Vérifie localement `smartcampus-backend:sha-<SHA>` (`imageId` + labels OCI) sans `docker build`, puis vérifie post-rollout la concordance du `sha256` sur les 3/3 pods. | **Reste ouvert** (`externalRegistryPublish: false`). |
| **`registry`** | Registre privé explicitement ajouté et activé dans `infra/cd/contracts/registry-allowlist.json` + credential `smartcampus-registry-creds`. | **Bloqué avant demande de credentials** tant que `registryModeEnabled != true` ou la liste est vide. Une fois autorisé : `-VerifyOnly` en étape 2/3, puis publication par `@sha256:` uniquement en étape 5 **après approbation humaine** et si `DRY_RUN_ONLY=false`. | **Satisfait** uniquement après exécution réelle sur registre privé autorisé. |

---

## 4. Configuration reproductible dans Jenkins (étapes manuelles post-fusion)

1. **Appliquer le RBAC moindre privilège** (`infra/cd/rbac-smartcampus-cd.yaml`) et générer le `kubeconfig` temporaire du ServiceAccount `smartcampus-cd-deployer` (supprimer le fichier local après import dans Jenkins).
2. **Créer les credentials distincts** dans **Manage Jenkins → Credentials** :
   - `smartcampus-jenkins-ci-reader` (*Username with password* — API token lecture seule `SmartCampus-CI`),
   - `smartcampus-k8s-cd-kubeconfig` (*Secret file* — kubeconfig du ServiceAccount `smartcampus-cd-deployer`),
   - *(optionnel)* `smartcampus-registry-creds` (uniquement si un registre privé est activé dans `registry-allowlist.json`),
   - *(optionnel)* `smartcampus-smoke-test-user` (uniquement si `RUN_POST_DEPLOY_SMOKE=true`).
3. **Créer le job séparé `SmartCampus-CD`** (Pipeline script from SCM, `*/main`, Script Path `infra/cd/Jenkinsfile.cd`, référence XML : [`infra/cd/smartcampus-cd-job-config.xml.example`](../../infra/cd/smartcampus-cd-job-config.xml.example)). Ne pas modifier `SmartCampus-CI`.

---

## 5. Procédure de retour arrière sécurisée (`SC-49`)

[`backend/scripts/cd-rollback-backend.ps1`](../../backend/scripts/cd-rollback-backend.ps1) exige la preuve de mutation (`mutation-receipt.json`) et applique dans l'ordre :

1. **Vérification de mutation attribuable** : refuse (`SKIPPED_NO_MUTATION` ou `BLOCKED_UNCERTAIN_MUTATION`, 0 écriture) si aucune mutation n'est confirmée (`APPLIED_CONFIRMED` / `ROLLOUT_FAILED`).
2. **Vérification anti-écrasement concurrent** : relit `Deployment/smartcampus` et vérifie `smartcampus.io/cd-operation-id == receipt.operationId` et la révision appliquée ; sinon bloque (`ROLLBACK_BLOCKED_CONCURRENT_CHANGE`, 0 écriture).
3. **Compatibilité du schéma Flyway** : exige `flywayVerified=true` avant déploiement et schéma identique avant/après ; sinon bloque (`ROLLBACK_BLOCKED_SCHEMA_INCOMPATIBLE`, 0 écriture) sans jamais toucher à PostgreSQL ni au PVC.
4. **Patch atomique image + annotations de provenance** : restaure via `kubectl patch deployment smartcampus --type=strategic` l'image précédente vérifiée **et** les annotations (`deployed-git-sha`, `deployed-ci-build`, `deployed-image-id`, `deployed-at-utc`, `rollback-from-operation-id`, `rollback-at-utc`).
5. **Distinction explicite du bilan** :
   - `DEPLOY_SUCCEEDED` → build `SUCCESS`.
   - `DEPLOY_FAILED_ROLLBACK_SUCCEEDED` (`rollbackStatus: EXECUTED_SUCCEEDED`, `deploymentSucceeded: false`) → build **`FAILURE`**.
   - `DEPLOY_FAILED_ROLLBACK_FAILED` (`rollbackStatus: EXECUTED_FAILED`) → build **`FAILURE`** avec reprise manuelle.
   - `ROLLBACK_SKIPPED_NO_MUTATION` / `ROLLBACK_BLOCKED_*` → build **`FAILURE`** sans écriture de rollback.
