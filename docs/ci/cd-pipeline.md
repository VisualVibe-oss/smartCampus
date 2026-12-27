# Livraison Continue (CD) Backend SmartCampus sur Kubernetes (`SC-47`, `SC-49`)

Ce guide documente le pipeline déclaratif Jenkins de livraison continue **`SmartCampus-CD`** ([`infra/cd/Jenkinsfile.cd`](../../infra/cd/Jenkinsfile.cd)), strictement séparé du pipeline CI **`SmartCampus-CI`** ([`backend/demo/Jenkinsfile`](../../backend/demo/Jenkinsfile)), ainsi que la configuration reproductible Jenkins, les identifiants moindre privilège, le contrat cible filtré Terraform, la traçabilité d'image sans reconstruction et la procédure de retour arrière sécurisée (`SC-49`).

---

## 1. Architecture CI → CD et séparation des responsabilités

```mermaid
flowchart LR
    CI["SmartCampus-CI (main uniquement)\n8 etapes CI + post/always\nci-summary.json + 4 artefacts + cd-release-manifest.json"]
    GATE["SmartCampus-CD — Etape 1\nVerification serveur Jenkins + 5 artefacts\n(SUCCESS, non obsolete, main, 0 anomalie)"]
    IMG["Etape 2 — Verrou cible + Image\nAucune reconstruction Docker\nlocal-docker-desktop (imageID) ou registre prive (@digest)"]
    PLAN["Etape 3 — Contrat Terraform + RBAC + Dry-Run\n5 sorties filtrees (0 tfstate), PVC Bound, Secret intact\nKustomize Deployment/smartcampus seul + --dry-run=server"]
    APPROVAL["Etape 4 — Approbation humaine\ninput Jenkins + timeout 15 min\n(0 ecriture cluster avant accord)"]
    DEPLOY["Etape 5 — Deploiement cible\nkubectl apply Deployment/smartcampus seul\nRollout 3/3 + imageID pods + Pod Security + Postgres 1/1 + Service 80->8080"]
    ROLLBACK["Rollback garde (SC-49)\nSi echec rollout : controle Flyway\nRestaure image precedente OU bloque si schema modifie\nStatut final = FAILURE (DEPLOY_FAILED_ROLLBACK_SUCCEEDED)"]
    SMOKE["Etape 6 (optionnelle)\nSmoke HTTP via Service smartcampus:80\nReadiness/Liveness/401/Login/Catalogue/403/168h/409/Cancel"]

    CI -- "Handoff identite build\n(ou declenchement manuel)" --> GATE
    GATE --> IMG --> PLAN --> APPROVAL --> DEPLOY
    DEPLOY -- "Succes" --> SMOKE
    DEPLOY -- "Echec rollout" --> ROLLBACK
```

### Garanties fondamentales

1. **CI préservée à 100 %** : les 8 étapes et le bilan de `backend/demo/Jenkinsfile` restent intacts. La CI génère en complément un manifeste non sensible `ci-artifacts/cd-release-manifest.json` et expose un paramètre optionnel `TRIGGER_CD_HANDOFF` (`false` par défaut). **Aucun identifiant de déploiement ni de registre n'est lié aux builds CI ou de PR.**
2. **Provenance vérifiée côté Jenkins** : `SmartCampus-CD` interroge directement l'API du serveur Jenkins (`cd-fetch-jenkins-ci-build.ps1`) puis recoupe les 5 artefacts JSON (`cd-verify-ci-provenance.ps1`). Il refuse tout build :
   - issu d'un job autre que `SmartCampus-CI` (ex. `SmartCampus-CI-Validation`),
   - en cours (`building=true`), `FAILURE`, `UNSTABLE`, `ABORTED` ou sans statut `SUCCESS`,
   - obsolète (numéro différent du dernier build `SUCCESS` ou SHA différent du `HEAD` courant de `origin/main`),
   - issu d'une branche de PR, d'un fork ou d'un dépôt tiers,
   - avec `controlledFailureDrill=true`, `cleanupAnomaly=true`, `cleanupStatus != PASSED`, `terraformValidated != true`, JUnit sous la baseline (`232+163=395`) ou incohérence d'`imageId` entre `docker-image-summary.json` et `compose-smoke-summary.json`.
3. **Zéro reconstruction Docker en CD** : la CD réutilise exactement l'image construite et validée par Docker Compose en CI (`cd-verify-image.ps1` n'invoque jamais `docker build`).
4. **Protection du laboratoire `smartcampus-test`** :
   - Cible exclusive `--context docker-desktop`, namespace `smartcampus-test` (le contexte global `minikube` n'est jamais modifié).
   - Compare la cible au contrat filtré [`infra/cd/contracts/smartcampus-test.contract.json`](../../infra/cd/contracts/smartcampus-test.contract.json) (5 sorties Terraform non sensibles uniquement : `namespace_name`, `postgres_pvc_name`, `storage_class_name`, `environment`, `kubernetes_context`). Tout fichier `.tfstate` est refusé.
   - Vérifie le PVC `postgres-data` (`Bound`, `hostpath`), le Secret `smartcampus-db-secret` (sans jamais le créer, modifier, tourner ni afficher — aucun `-AllowInitialSecretCreation`), le ConfigMap `smartcampus-config`, PostgreSQL `1/1`, les migrations Flyway `V1–V10` et la salle `TF-2901`.
   - Met à jour **exclusivement** `Deployment/smartcampus` après `--dry-run=server`, sans jamais réappliquer PostgreSQL ni le PVC.
5. **Verrou par cible et anti-double-livraison** :
   - Verrou exclusif atomique (`backend/scripts/cd-target-lock.ps1`) empêchant toute livraison concurrente sur `docker-desktop/smartcampus-test`.
   - Contrôle des annotations `smartcampus.io/deployed-*` et du digest actif empêchant la double livraison involontaire du même build CI.

---

## 2. Traçabilité d'image : mode local Docker Desktop vs registre privé

| Mode (`DELIVERY_MODE`) | Prérequis | Mécanisme de preuve | Critère publication `SC-47` |
| --- | --- | --- | --- |
| **`local-docker-desktop`** (actuel par défaut) | Aucun registre privé configuré ; nœud Kubernetes `docker-desktop` sur runtime `docker://...` partageant le démon Docker local. | Vérifie que `smartcampus-backend:sha-<SHA complet>` existe localement avec exactement l'`imageId` (`sha256:...`) et les labels OCI de `docker-image-summary.json`, contrôle `nodeInfo.containerRuntimeVersion = docker://...`, puis vérifie après rollout que **tous les pods 3/3** ont un `containerStatuses[0].imageID` contenant exactement ce `sha256:<64-hex>` (ex. `docker-pullable://smartcampus-backend@sha256:...`). | **Reste ouvert** (`externalRegistryPublish: false`) : aucune publication registre n'est revendiquée. |
| **`registry`** (registre privé autorisé uniquement) | Registre privé de test autorisé (jamais `docker.io`, `ghcr.io`, etc.) + credential Jenkins `smartcampus-registry-creds`. | Authentification via `--password-stdin`, `docker tag` + `docker push` de l'image locale déjà vérifiée (sans `docker build`), capture du `RepoDigest` immuable `<registry>/<ns>/smartcampus-backend@sha256:...`, déploiement par digest exact et contrôle `imageID` des 3/3 pods. | **Satisfait** une fois exécuté sur le registre privé autorisé. |

---

## 3. Configuration reproductible dans Jenkins (étapes manuelles minimales)

> **Important** : ne jamais modifier les fichiers internes sous `JENKINS_HOME` et ne jamais stocker de secret dans Git.

### Étape A — Provisionner le RBAC moindre privilège dans `smartcampus-test` (administrateur cluster)

Appliquer le manifeste [`infra/cd/rbac-smartcampus-cd.yaml`](../../infra/cd/rbac-smartcampus-cd.yaml) (qui n'accorde **aucun droit** de création/modification/suppression sur les Secrets, ConfigMaps, PVC, PostgreSQL ou Namespace) :

```powershell
kubectl --context docker-desktop apply -f infra/cd/rbac-smartcampus-cd.yaml
```

Générer ensuite un fichier `kubeconfig` temporaire restreint au ServiceAccount `smartcampus-cd-deployer` (hors dépôt Git, dans un répertoire privé) pour l'importer dans Jenkins Credentials puis le supprimer du poste :

```powershell
$token = (kubectl --context docker-desktop -n smartcampus-test create token smartcampus-cd-deployer --duration=720h).Trim()
$server = (kubectl --context docker-desktop config view --minify -o jsonpath='{.clusters[0].cluster.server}').Trim()
$caData = (kubectl --context docker-desktop config view --raw --minify -o jsonpath='{.clusters[0].cluster.certificate-authority-data}').Trim()

$kubeOut = "$env:USERPROFILE\.smartcampus-state\smartcampus-cd.kubeconfig"
@"
apiVersion: v1
kind: Config
clusters:
- name: docker-desktop
  cluster:
    server: $server
    certificate-authority-data: $caData
contexts:
- name: docker-desktop
  context:
    cluster: docker-desktop
    user: smartcampus-cd-deployer
    namespace: smartcampus-test
current-context: docker-desktop
users:
- name: smartcampus-cd-deployer
  user:
    token: $token
"@ | Set-Content -LiteralPath $kubeOut -Encoding UTF8
```

### Étape B — Créer les identifiants distincts dans Jenkins Credentials

Dans **Manage Jenkins → Credentials → System → Global credentials** (jamais dans Git) :

| ID Credential Jenkins | Type | Rôle | Obligatoire |
| --- | --- | --- | :---: |
| `smartcampus-jenkins-ci-reader` | *Username with password* | Utilisateur Jenkins + API Token (lecture seule API `/job/SmartCampus-CI/.../api/json` et artefacts) | Oui |
| `smartcampus-k8s-cd-kubeconfig` | *Secret file* | Fichier `kubeconfig` restreint au ServiceAccount `smartcampus-cd-deployer` (supprimer le fichier local après import) | Oui |
| `smartcampus-registry-creds` | *Username with password* | Identifiant distinct dédié au registre privé de test | Uniquement si `DELIVERY_MODE=registry` |
| `smartcampus-smoke-test-user` | *Username with password* | Compte `STUDENT` de test autorisé pour le smoke HTTP optionnel | Uniquement si `RUN_POST_DEPLOY_SMOKE=true` |

### Étape C — Créer le job séparé `SmartCampus-CD`

1. Dans Jenkins (`http://localhost:8090/`) : **Nouvel Item** → nom : **`SmartCampus-CD`** → type : **Pipeline**.
2. Ne pas modifier `SmartCampus-CI` ni `SmartCampus-CI-Validation`.
3. Dans **Pipeline** :
   - **Definition** : `Pipeline script from SCM`
   - **SCM** : `Git` — URL : `https://github.com/VisualVibe-oss/smartCampus.git`
   - **Branch Specifier** : `*/main`
   - **Script Path** : `infra/cd/Jenkinsfile.cd`
   - **Lightweight checkout** : coché
4. Ne pas activer `Poll SCM` ni webhook PR sur `SmartCampus-CD`.
5. Référence XML équivalente versionnée : [`infra/cd/smartcampus-cd-job-config.xml.example`](../../infra/cd/smartcampus-cd-job-config.xml.example).

### Étape D — Régénérer le contrat cible filtré (si les outputs Terraform évoluent)

```powershell
.\infra\cd\scripts\export-terraform-contract.ps1 -OutputContractPath .\infra\cd\contracts\smartcampus-test.contract.json
```

---

## 4. Procédure de retour arrière sécurisée (`SC-49`)

Le script [`backend/scripts/cd-rollback-backend.ps1`](../../backend/scripts/cd-rollback-backend.ps1) (appelé automatiquement en cas d'échec du rollout si `ENABLE_AUTO_ROLLBACK=true`, ou manuellement) applique les règles suivantes :

1. **Aucun retour arrière de base de données** : PostgreSQL, `postgres-data` et `smartcampus-db-secret` ne sont jamais touchés.
2. **Garde-fou de compatibilité de schéma Flyway** :
   - Compare `flyway_schema_history` actuel à l'instantané `flywayBefore` capturé dans `previous-release.json`.
   - Si une migration avant a été appliquée (`maxVersion` ou `count` modifié), si une migration est en échec (`success=f`), ou si la lecture échoue (état incertain), le rollback automatique est **bloqué** (`outcome = ROLLBACK_BLOCKED_SCHEMA_INCOMPATIBLE`).
   - **Reprise manuelle en cas de blocage de schéma** : ne jamais supprimer le PVC ; inspecter `flyway_schema_history`, évaluer la rétrocompatibilité ou livrer un correctif avant (*roll-forward*), ou restaurer un dump logique `pg_dump` validé par l'équipe.
3. **Restauration de l'image applicative précédente vérifiée** :
   - Restaure uniquement l'image précédente vérifiée sur `deployment/smartcampus` (`kubectl set image`), attend `3/3 Ready` (délai borné `240s`), contrôle les `imageID` des 3 pods et PostgreSQL `1/1`.
4. **Distinction stricte du résultat** :
   - Livraison nominale : `outcome = DEPLOY_SUCCEEDED`, build Jenkins = `SUCCESS`.
   - Déploiement échoué + rollback réussi : `outcome = DEPLOY_FAILED_ROLLBACK_SUCCEEDED`, `deploymentSucceeded = false`, build Jenkins = **`FAILURE`** (jamais confondu avec un succès de livraison).

---

## 5. Bilan CD archivable non sensible (`cd-artifacts/cd-delivery-summary.json`)

Chaque exécution de `SmartCampus-CD` archive uniquement `cd-artifacts/*.json` (jamais de `kubeconfig`, secret, jeton Bearer ni `.tfstate`) reliant :

- commit Git (`gitCommitSha`),
- URL et numéro du build CI source (`sourceCiBuildUrl`, `sourceCiBuildNumber`),
- URL du build CD (`cdBuildUrl`) et approbateur humain (`approver`),
- mode de livraison, image déployée et digest attendu (`deliveryMode`, `deployImageRef`, `expectedPodDigest`, `externalRegistryPublish`),
- cible Kubernetes (`targetContext`, `targetNamespace`),
- révision précédente et nouvelle révision Kubernetes (dans `deploy-plan-summary.json` / `deploy-result-summary.json`),
- statut du smoke HTTP (`httpSmokeStatus` + `http-smoke-summary.json`),
- résultat et état rollback (`outcome`, `rollbackExecuted`, `rollback-summary.json`, `jenkinsResult`).
