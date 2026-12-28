# Livraison Continue (CD) Backend SmartCampus sur Kubernetes (`SC-47`, `SC-49`)

Ce guide documente le pipeline déclaratif Jenkins de livraison continue **`SmartCampus-CD`** ([`infra/cd/Jenkinsfile.cd`](../../infra/cd/Jenkinsfile.cd)), strictement séparé du pipeline CI **`SmartCampus-CI`** ([`backend/demo/Jenkinsfile`](../../backend/demo/Jenkinsfile)), ainsi que la configuration reproductible Jenkins, les identifiants moindre privilège, le contrat cible filtré Terraform, la séparation validation/autorisation/publication, la protection contre les dérives concurrentes et la procédure de retour arrière sécurisée (`SC-49`).

---

## 1. Architecture CI → CD et séparation validation / autorisation / publication

```mermaid
flowchart LR
    CI["SmartCampus-CI (main uniquement)\nBackend + frontend checks et images\nHandoff build exact + SHA"]
    GATE["Etape 1 — Provenance & Tete distante\ngit ls-remote refs/heads/main\nAPI Jenkins + 9 artefacts (manifeste eligibleForCd=true)\nPolitique registre versionnee avant credentials"]
    IMG["Etape 2 — Verrou cible + Verification image\n-VerifyOnly (0 build, 0 login, 0 push)\nlocal-docker-desktop (imageID) ou verification liste positive registre"]
    PLAN["Etape 3 — Plan Terraform + RBAC + Dry-Run\nEtat prive persistant hors workspace\nNamespace/PVC + manifests backend/frontend\nCible docker-desktop / smartcampus-test"]
    APPROVAL["Etape 4 — Approbation humaine\nSi DRY_RUN_ONLY=false (defaut: true)\ninput Jenkins + timeout 15 min"]
    DEPLOY["Etape 5 — Re-verification + Socle + Deploiement\nRe-verifie main distant, build CI et deux images\nApplique namespace/PVC Terraform apres approbation\nKustomize backend + frontend, attend postgres/backend/frontend"]
    ROLLBACK["Rollback applicatif garde\nExige mutation confirmee et images precedentes verifiees\nRestaure uniquement les Deployments backend/frontend\nNe modifie ni PVC, ni donnees PostgreSQL, ni Secret\nStatut final = FAILURE"]
    SMOKE["Etape 6 (optionnelle)\nSmoke HTTP via Service smartcampus:80\ncan-i create pods --subresource=portforward"]

    CI -- "Handoff identite build\n(ou declenchement manuel)" --> GATE
    GATE --> IMG --> PLAN
    PLAN -- "DRY_RUN_ONLY=true (defaut)" --> DONE_DRY["DRY_RUN_SUCCEEDED\n0 publication, 0 ecriture, 0 rollback"]
    PLAN -- "DRY_RUN_ONLY=false" --> APPROVAL --> DEPLOY
    DEPLOY -- "Succes" --> SMOKE
    DEPLOY -- "Echec apres mutation confirmee" --> ROLLBACK
```

### Garanties de sécurité (Missions 30 & 30B)

1. **`DRY_RUN_ONLY=true` par défaut** : tout essai valide la provenance, les deux images locales, le plan Terraform et les contrôles d'application sans publication ni écriture. `--dry-run=server` nécessite déjà un namespace `smartcampus-test` et le Secret PostgreSQL présent ; si ces prérequis manquent, la première exécution dry-run s'arrête explicitement avant approbation et n'initialise pas les données.
2. **Aucune interpolation Groovy dans `sh`/`powershell`** : `infra/cd/Jenkinsfile.cd` invoque uniquement des blocs littéraux sans interpolation (`'''...'''`) vers [`backend/scripts/cd-invoke-step.ps1`](../../backend/scripts/cd-invoke-step.ps1) et [`backend/scripts/cd-read-json-field.ps1`](../../backend/scripts/cd-read-json-field.ps1). Toutes les valeurs dynamiques et credentials transitent par variables d'environnement validées avant usage (splatting PowerShell, jamais `Invoke-Expression`).
3. **Listes positives versionnées hors paramètres de build** :
   - Cible approuvée fixe : `TARGET_ENV=smartcampus-test` → [`infra/cd/contracts/smartcampus-test.contract.json`](../../infra/cd/contracts/smartcampus-test.contract.json) (5 sorties Terraform non sensibles, tout `.tfstate` refusé).
   - Registres privés autorisés : [`infra/cd/contracts/registry-allowlist.json`](../../infra/cd/contracts/registry-allowlist.json) (`registryModeEnabled: false`, `allowedPrivateRegistries: []` actuellement). Tant qu'aucun registre privé n'est autorisé dans ce fichier versionné, `DELIVERY_MODE=registry` est bloqué **avant** toute demande de credentials Jenkins.
4. **Provenance CI obligatoire et tête distante `main`** :
   - Le manifeste `cd-release-manifest.json` est **strictement obligatoire** (`cd-fetch-jenkins-ci-build.ps1` et `cd-verify-ci-provenance.ps1`), recoupé avec l'API serveur Jenkins (`BuildData`), `ci-summary.json`, `junit-summary.json`, `docker-image-summary.json`, `compose-smoke-summary.json`, `terraform-validate-summary.json`, et doit porter `eligibleForCd=true` et `ciResult=SUCCESS`.
   - La tête distante `refs/heads/main` est vérifiée via `git ls-remote` (et jamais déduite du seul checkout local).
5. **Protection contre les changements concurrents (post-approbation)** :
   - Entre le plan (étape 3) et l'application (étape 5), jusqu'à 15 minutes peuvent s'écouler pendant l'approbation humaine.
   - Juste après l'approbation, l'étape 5 revérifie `main`, le build CI, les deux images puis recalcule le plan Terraform ; toute suppression, remplacement ou modification non autorisée bloque le socle. L'application Kustomize revalide ensuite la `revision`, le `resourceVersion` et les images des Deployments avant mutation.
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
| `Role/smartcampus-cd-deployer-role` | Namespace `smartcampus-test` | Rôle de référence pour le déploiement applicatif après bootstrap. Il ne peut pas créer le namespace et n'accorde pas la gestion Terraform du PVC. |
| Credential CD configuré dans Jenkins | Cluster local Docker Desktop | Le pipeline actuel utilise un kubeconfig local privilégié afin que Terraform puisse créer le namespace/PVC et que Kustomize puisse créer tous les workloads. Docker Desktop ne fournit pas ici un compte de service préexistant capable de franchir le bootstrap. Ce credential est équivalent à un accès administrateur au cluster : réservé aux builds de confiance sur `main`, jamais aux PR/forks. |
| **Portée réelle de `get secrets` sur `smartcampus-db-secret`** | 1 ressource nommée (`smartcampus-db-secret`) | Dans Kubernetes RBAC, le verbe `get` sur un Secret nommé autorise techniquement la lecture de son champ `data` (Base64). Ce droit est limité à l'unique Secret nommé (jamais `list`, `create`, `update` ou `delete`) et les scripts CD n'invoquent que `kubectl get secret smartcampus-db-secret -o name` sans jamais lire ni journaliser ses données. |
| `Role/smartcampus-cd-flyway-exec-role` *(séparé, privilégié)* | `create` sur `pods/exec` | Permet `kubectl exec` sur le pod PostgreSQL pour lire `flyway_schema_history`. **Attention sécurité** : les noms de pods étant dynamiques, `pods/exec` ne peut pas être borné par `resourceNames` et constitue un droit privilégié sur le namespace. Il est isolé dans un Role distinct : s'il n'est pas lié (ou si `-SkipFlywayCheck` est utilisé), le déploiement marque explicitement `flywayVerified=false` (`UNVERIFIED_SKIPPED`, jamais masqué en succès) et le rollback automatique reste bloqué par sécurité. |
| `Role/smartcampus-cd-smoke-portforward-role` *(séparé, optionnel)* | `create` sur `pods/portforward` | Requis uniquement si `RUN_POST_DEPLOY_SMOKE=true` via `kubectl port-forward`. Vérifié par `kubectl auth can-i create pods --subresource=portforward`. |
| `ClusterRole/smartcampus-cd-cluster-readonly` | `get` sur `namespaces/smartcampus-test` ; `get/list` sur `nodes` | Lecture seule minimale pour contrôler l'état `Active` du namespace et le runtime `docker://` du nœud `docker-desktop`. |

Les contrôles `Test-CdRbacPermissions` dans `backend/scripts/cd-deploy-backend.ps1` couvrent les opérations du parcours normal; la voie bootstrap utilise aussi les droits Kustomize sur PostgreSQL et le ConfigMap décrits dans le Role :
- PVC vérifié par nom exact issu du contrat : `kubectl auth can-i get persistentvolumeclaims/<postgres_pvc_name>` (jamais `persistentvolumeclaims` générique).
- Sous-ressources vérifiées par la syntaxe Kubernetes exacte : `kubectl auth can-i create pods --subresource=exec` (et `--subresource=portforward` côté smoke), jamais `create pods` ni `create pods/exec`.

---

## 3. Traçabilité d'image : mode local Docker Desktop vs registre privé

| Mode (`DELIVERY_MODE`) | Prérequis | Comportement | Critère publication `SC-47` |
| --- | --- | --- | --- |
| **`local-docker-desktop`** (défaut) | Kubernetes Docker Desktop doit consommer les images présentes dans le daemon Docker local. | Vérifie backend et frontend (`imageId` + labels OCI) sans `docker build`, puis confirme les digests des pods après rollout. | Aucune publication externe. |
| **Tout mode distant** | Aucun. | Refusé par le paramètre Jenkins et par la garde CD. | Hors périmètre de cette cible locale. |

---

## 4. Configuration reproductible dans Jenkins (étapes manuelles post-bootstrap)

1. **Préparer le credential local privilégié** `smartcampus-k8s-cd-kubeconfig` dans Jenkins à partir du kubeconfig Docker Desktop, en vérifiant explicitement le contexte `docker-desktop`. Ne pas copier le kubeconfig dans Git ou les logs. Le manifeste `infra/cd/rbac-smartcampus-cd.yaml` décrit des rôles namespace de référence, mais le ServiceAccount n'est pas le credential actif de ce pipeline : il ne peut pas amorcer le namespace/PVC Terraform.
2. **Créer les credentials distincts** dans **Manage Jenkins → Credentials** :
   - `smartcampus-jenkins-ci-reader` (*Username with password* — API token lecture seule `SmartCampus-CI`),
   - `smartcampus-k8s-cd-kubeconfig` (*Secret file* — kubeconfig local Docker Desktop privilégié, conservé dans Jenkins),
   - *(optionnel)* `smartcampus-smoke-test-user` (uniquement si `RUN_POST_DEPLOY_SMOKE=true`).
3. **Créer le job séparé `SmartCampus-CD`** (Pipeline script from SCM, `*/main`, Script Path `infra/cd/Jenkinsfile.cd`, référence XML : [`infra/cd/smartcampus-cd-job-config.xml.example`](../../infra/cd/smartcampus-cd-job-config.xml.example)). Créer `SmartCampus-CI` à partir de [`infra/cd/smartcampus-ci-job-config.xml.example`](../../infra/cd/smartcampus-ci-job-config.xml.example) pour `Poll SCM`; tant que ces exemples ne sont pas importés, le déclencheur n'est pas actif. Ne pas créer de job PR/fork sur `smartcampus-local`.

### Accès local à l'application

Les Services restent internes au cluster et aucun Ingress ou proxy réseau n'est ajouté. Depuis la machine hôte, ouvrir des tunnels explicites :

```bash
kubectl --context docker-desktop -n smartcampus-test port-forward svc/smartcampus-frontend 3000:80
# Frontend : http://127.0.0.1:3000

kubectl --context docker-desktop -n smartcampus-test port-forward svc/smartcampus 8080:80
# Backend direct : http://127.0.0.1:8080 (API sous /api, readiness /actuator/health/readiness)
```

Le frontend appelle `/api/*` même origine et Next.js réécrit ces requêtes vers `http://smartcampus:80` à l'intérieur du cluster. Il n'a donc pas besoin d'une URL backend publique.

Lors du tout premier CD, le dry-run planifie Terraform et valide le rendu Kustomize localement sans écrire dans Kubernetes. Après approbation, Terraform peut créer le namespace/PVC; le Secret PostgreSQL doit ensuite être créé à partir du coffre-fort local suivant [`docs/k8s/README.md`](../k8s/README.md), puis relancer le CD. Le pipeline refuse de générer ou d'afficher ce secret. Une fois les objets présents, le CD applique PostgreSQL, backend et frontend, attend les trois rollouts et vérifie les images.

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
