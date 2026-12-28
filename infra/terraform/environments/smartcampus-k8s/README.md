# Infrastructure Terraform SmartCampus Kubernetes (`infra/terraform/environments/smartcampus-k8s`)

Ce répertoire définit la racine Terraform dédiée au laboratoire Kubernetes local de **SmartCampus** (tickets Jira `SC-50`, `SC-53`, `SC-54`, `SC-143`, `SC-144`, `SC-145`, `SC-146`).

Il provisionne un socle Kubernetes réel, reproductible, idempotent et isolé sur **Docker Desktop Kubernetes** sans aucune ressource cloud payante et sans modifier le contexte Kubernetes global du poste.

---

## 1. Architecture réelle et répartition des responsabilités

```mermaid
flowchart TD
    subgraph DEV["Poste / CI (aucun secret dans Git)"]
        TF_CODE["Terraform HCL\ninfra/terraform/environments/smartcampus-k8s\n(provider hashicorp/kubernetes 3.6.0)"]
        TF_STATE["Etat Terraform local prive\n%USERPROFILE%\\.smartcampus-state\\terraform\\smartcampus-k8s\\terraform.tfstate"]
        KUST["Kustomize Overlay\ninfra/k8s/terraform-lab\n(reutilise k8s/, supprime PVC)"]
        SCRIPT["Script de deploiement\ninfra/k8s/scripts/deploy-terraform-lab.ps1"]
        JENKINS["Jenkins CI (backend/demo/Jenkinsfile)\nStage 7: Terraform Validation\n(fmt, init -backend=false, validate uniquement)"]
    end

    subgraph CLUSTER["Docker Desktop Kubernetes (contexte explicite docker-desktop)"]
        subgraph NS["Namespace smartcampus-test (gere par Terraform)"]
            PVC["PVC postgres-data\n1Gi RWO hostpath Bound\n(gere par Terraform)"]
            SECRET["Secret smartcampus-db-secret\n(cree hors Git et hors Terraform)"]
            CM["ConfigMap smartcampus-config\nSPRING_PROFILES_ACTIVE=postgres"]
            PG_SVC["Service postgres :5432"]
            PG_DEP["Deployment postgres\npostgres:17 (1 replica)"]
            API_DEP["Deployment smartcampus\nsmartcampus-backend:sha-<SHA> (3 replicas)"]
            API_SVC["Service smartcampus :80 -> 8080"]
            WEB_DEP["Deployment smartcampus-frontend\nsmartcampus-frontend:sha-<SHA> (1 replica)"]
            WEB_SVC["Service smartcampus-frontend :80 -> 3000"]
        end
    end

    TF_CODE -- "terraform apply\n(--context docker-desktop)" --> NS
    TF_CODE -- "terraform apply" --> PVC
    TF_CODE <--> TF_STATE
    JENKINS -- "Validation statique\n(sans apply ni kubeconfig)" --> TF_CODE
    SCRIPT -- "terraform output -json" --> TF_CODE
    SCRIPT -- "kubectl kustomize + image SHA" --> KUST
    SCRIPT -- "Secret aleatoire hors Git" --> SECRET
    SCRIPT -- "kubectl --context docker-desktop apply" --> CM
    SCRIPT --> PG_SVC
    SCRIPT --> PG_DEP
    SCRIPT --> API_DEP
    SCRIPT --> API_SVC
    SCRIPT --> WEB_DEP
    SCRIPT --> WEB_SVC
    WEB_DEP -- "proxy /api/* vers smartcampus:80" --> API_SVC
    PG_DEP -- "claimName: postgres-data" --> PVC
    PG_DEP --> SECRET
    PG_DEP --> CM
    API_DEP --> CM
    API_DEP --> SECRET
    API_DEP -- "JDBC + Flyway V1-V10" --> PG_SVC
    PG_SVC --> PG_DEP
    API_SVC --> API_DEP
```

### Différence entre le laboratoire Nginx historique et SmartCampus Kubernetes

| Critère | Laboratoire historique (`infra/terraform/`) | Laboratoire SmartCampus (`infra/terraform/environments/smartcampus-k8s/`) |
| --- | --- | --- |
| **Provider Terraform** | `kreuzwerker/docker` (`4.2.0`) | `hashicorp/kubernetes` (`~> 3.6.0`, verrouillé `3.6.0`) |
| **Ressources gérées** | 2 conteneurs Docker `nginx:alpine` (`front`, `demo`) | Namespace Kubernetes `smartcampus-test` + PVC `postgres-data` (`1Gi`, `ReadWriteOnce`, `hostpath`) |
| **Lien avec le backend SmartCampus** | Aucun (laboratoire pédagogique conservé intact) | Directement consommé par les manifestes applicatifs PostgreSQL 17 + Spring Boot (`3` réplicas) |
| **État Terraform** | `infra/terraform/terraform.tfstate` (conservé intact, jamais modifié) | État local indépendant, privé et persistant hors du dépôt Git et hors workspace Jenkins |
| **Compatibilité Windows natif** | Socket `unix:///var/run/docker.sock` (WSL2 / Linux) | 100 % natif Windows PowerShell + Linux + macOS (`kubeconfig` externalisé) |

### Séparation des responsabilités : Terraform / Kubernetes / Jenkins

| Couche | Responsabilité exclusive | Hors périmètre |
| --- | --- | --- |
| **Terraform** (`infra/terraform/environments/smartcampus-k8s/`) | Namespace `smartcampus-test` (labels `application`, `environment`, `managed-by`, `project`), PVC PostgreSQL `postgres-data` (`hostpath`, `1Gi`, `ReadWriteOnce`), outputs non sensibles réutilisables. | Jamais de mots de passe PostgreSQL, jamais de clés privées, jamais de Deployments applicatifs. |
| **Kubernetes / Kustomize** (`k8s/` + `infra/k8s/terraform-lab/`) | `ConfigMap`, référence au `Secret` `smartcampus-db-secret` (créé hors Git), `Deployment`/`Service` PostgreSQL 17, backend Spring Boot (`3` réplicas) et frontend Next.js (`1` réplica, `Service` interne, accès de test par `port-forward`). Le proxy `/api/*` du frontend cible le Service backend `smartcampus:80`. Le PVC est supprimé du rendu Kustomize (`$patch: delete`) pour éviter tout conflit Terraform/`kubectl`. | Ne recrée jamais le PVC ni le Namespace en mode Terraform. Le mode autonome `kubectl apply -f k8s/` reste fonctionnel sans Terraform. |
| **Jenkins CI** (`backend/demo/Jenkinsfile`) | Validation statique exclusivement (`Stage 7: Terraform Validation`) : disponibilité Terraform, `fmt -check`, verrouillage `.terraform.lock.hcl`, `init -backend=false -lockfile=readonly`, `validate`, contrôle d'hygiène sans état ni secret. | Jamais de `terraform apply` automatique en CI, jamais d'identifiants Kubernetes administrateur exposés aux PR non fiables. Le CD complet relève de la Mission 30 (`SC-47`). |

---

## 2. Organisation des fichiers

| Fichier | Rôle | Suivi Git |
| --- | --- | :---: |
| `versions.tf` | Contrainte Terraform (`>= 1.10, < 2.0`), `backend "local" {}` et provider `hashicorp/kubernetes` (`~> 3.6.0`). | Oui |
| `providers.tf` | Configuration explicite `config_path` + `config_context` (sans altérer le contexte global `kubectl`). | Oui |
| `variables.tf` | Variables typées avec blocs `validation` bloquant `minikube`, `default`, `kube-system`, namespaces sans préfixe `smartcampus-` et StorageClass cloud. | Oui |
| `locals.tf` | Labels standards (`application`, `environment`, `managed-by`, `project`, `component`). | Oui |
| `main.tf` | Ressources `kubernetes_namespace_v1.smartcampus` et `kubernetes_persistent_volume_claim_v1.postgres_data` (`wait_until_bound = true`). | Oui |
| `outputs.tf` | Sorties non sensibles (`namespace_name`, `postgres_pvc_name`, `storage_class_name`, `environment`, `kubernetes_context`). | Oui |
| `terraform.tfvars.example` | Modèle non sensible des variables configurables. | Oui |
| `backend.hcl.example` | Modèle de configuration du chemin d'état local privé (hors Git et hors workspace Jenkins). | Oui |
| `.terraform.lock.hcl` | Verrouillage cryptographique multiplateforme (`windows_amd64`, `linux_amd64`, `darwin_arm64`) de `hashicorp/kubernetes 3.6.0`. | Oui |
| `terraform.tfvars`, `backend.hcl`, `.terraform/`, `*.tfstate*`, `*.tfplan` | Fichiers locaux générés ou privés. | **Non (exclus `.gitignore` & `.dockerignore`)** |

---

## 3. Prérequis

- **Terraform** : `>= 1.10, < 2.0` (validé avec **Terraform v1.17.3** sous `windows_amd64`).
- **Docker Desktop** avec **Kubernetes activé** (validé avec **Kubernetes v1.36.1**, contexte `docker-desktop`, StorageClass `hostpath` / `docker.io/hostpath` / `ReclaimPolicy: Delete` / `VolumeBindingMode: Immediate`).
- **`kubectl`** avec Kustomize intégré (validé avec `kubectl v1.36.1` / `Kustomize v5.8.1`).
- **Fichier `kubeconfig` externalisé** : `~/.kube/config` contenant le contexte `docker-desktop`. Le contexte global courant (ex. `minikube`) **n'est jamais modifié**.
- **Images SmartCampus** : backend `smartcampus-backend:sha-<SHA>` et frontend `smartcampus-frontend:sha-<SHA>`, construites avec le même SHA Git complet et disponibles dans Docker Desktop. Construire le frontend avec `SMARTCAMPUS_API_INTERNAL_URL=http://smartcampus:80` afin que le proxy Next.js cible le Service backend Kubernetes.

---

## 4. Gestion sécurisée de l'état Terraform

### Emplacement privé recommandé (hors Git et hors workspace Jenkins)

- **Windows** : `%USERPROFILE%\.smartcampus-state\terraform\smartcampus-k8s\terraform.tfstate`
- **Plans temporaires** : `%USERPROFILE%\.smartcampus-state\terraform\smartcampus-k8s\plans\smartcampus-k8s.tfplan` (à supprimer immédiatement après `terraform apply`).

Cet emplacement est totalement indépendant de `infra/terraform/terraform.tfstate` (laboratoire Nginx historique) et résiste à la suppression des worktrees Git ou des workspaces Jenkins.

### Création du dossier privé avec ACL Windows restreintes (PowerShell)

```powershell
$stateRoot = "$env:USERPROFILE\.smartcampus-state"
$stateDir  = "$stateRoot\terraform\smartcampus-k8s"
$planDir   = "$stateDir\plans"

New-Item -ItemType Directory -Path $planDir -Force | Out-Null
icacls $stateRoot /inheritance:r /grant:r "$($env:USERNAME):(OI)(CI)F"
```

### Sauvegarde et restauration sécurisée de l'état local

```powershell
# 1. Sauvegarde horodatee hors depot + empreinte SHA-256
$stamp = (Get-Date).ToUniversalTime().ToString("yyyyMMdd-HHmmssZ")
$src   = "$env:USERPROFILE\.smartcampus-state\terraform\smartcampus-k8s\terraform.tfstate"
$dst   = "$env:USERPROFILE\.smartcampus-state\backups\smartcampus-k8s-$stamp.tfstate"
New-Item -ItemType Directory -Path (Split-Path $dst) -Force | Out-Null
Copy-Item -LiteralPath $src -Destination $dst -Force
Get-FileHash -Algorithm SHA256 -LiteralPath $dst
```

> **Protection contre l'écrasement accidentel d'un état actif lors d'une restauration** :
> - Ne jamais exécuter directement `Copy-Item -Force` sur un fichier `terraform.tfstate` actif sans sauvegarde préalable ni contrôle d'intégrité.
> - Vérifier qu'aucune opération Terraform n'est en cours avant toute restauration.
> - Comparer l'empreinte SHA-256 de la sauvegarde et de l'état courant, créer une sauvegarde de sécurité horodatée de l'état actif existant, puis vérifier après restauration avec `terraform state list` et `terraform plan -detailed-exitcode`.

```powershell
# 2. Restauration controlee (jamais depuis GitHub, sans ecrasement aveugle d'un etat actif)
$backupToRestore = "$env:USERPROFILE\.smartcampus-state\backups\smartcampus-k8s-YYYYMMDD-HHMMSSZ.tfstate"
$activeState     = "$env:USERPROFILE\.smartcampus-state\terraform\smartcampus-k8s\terraform.tfstate"

if (-not (Test-Path -LiteralPath $backupToRestore -PathType Leaf)) {
    throw "Sauvegarde introuvable : $backupToRestore"
}

if (Test-Path -LiteralPath $activeState -PathType Leaf) {
    $preRestoreStamp  = (Get-Date).ToUniversalTime().ToString("yyyyMMdd-HHmmssZ")
    $preRestoreBackup = "$env:USERPROFILE\.smartcampus-state\backups\pre-restore-active-$preRestoreStamp.tfstate"
    Copy-Item -LiteralPath $activeState -Destination $preRestoreBackup -Force
    Write-Host "Sauvegarde de securite de l'etat actif creee : $preRestoreBackup"
    Write-Host "SHA-256 etat actif      : $((Get-FileHash -Algorithm SHA256 -LiteralPath $activeState).Hash)"
    Write-Host "SHA-256 sauvegarde cible: $((Get-FileHash -Algorithm SHA256 -LiteralPath $backupToRestore).Hash)"
    $confirm = Read-Host "Tapez RESTAURER pour confirmer le remplacement de l'etat actif"
    if ($confirm -ne "RESTAURER") { throw "Restauration annulee par l'operateur." }
}

Copy-Item -LiteralPath $backupToRestore -Destination $activeState -Force
Get-FileHash -Algorithm SHA256 -LiteralPath $activeState

# 3. Verification post-restauration (lecture seule, sans apply)
Set-Location .\infra\terraform\environments\smartcampus-k8s
terraform state list
terraform plan -input=false -detailed-exitcode
```

> **Règle de sécurité** : ne jamais committer, archiver en CI ni afficher en clair le contenu brut d'un fichier `.tfstate` ou `.tfplan`.

---

## 5. Procédure PowerShell reproductible (Provisionnement et Idempotence)

Toutes les commandes Terraform s'exécutent depuis `infra/terraform/environments/smartcampus-k8s/`.

```powershell
Set-Location .\infra\terraform\environments\smartcampus-k8s

# 1. Verifier la version Terraform et le formatage
terraform version
terraform fmt -check -recursive

# 2. Initialiser avec l'etat local prive hors depot et le lockfile verrouille
$stateFile = ("$env:USERPROFILE\.smartcampus-state\terraform\smartcampus-k8s\terraform.tfstate") -replace '\\','/'
terraform init -input=false -lockfile=readonly -backend-config="path=$stateFile"

# 3. Valider la configuration
terraform validate -no-color

# 4. Generer un plan controle hors depot Git
$planFile = "$env:USERPROFILE\.smartcampus-state\terraform\smartcampus-k8s\plans\smartcampus-k8s.tfplan"
terraform plan -input=false -out="$planFile"

# 5. Appliquer le plan verifie puis supprimer le fichier de plan binaire
terraform apply -input=false "$planFile"
Remove-Item -LiteralPath $planFile -Force

# 6. Consulter les outputs non sensibles
terraform output

# 7. Verifier les ressources Kubernetes sur docker-desktop (sans changer le contexte global)
kubectl --context docker-desktop get namespace smartcampus-test --show-labels
kubectl --context docker-desktop -n smartcampus-test get pvc -o wide

# 8. Verifier l'idempotence (doit retourner le code de sortie 0 = aucun changement)
terraform plan -input=false -detailed-exitcode
Write-Host "Exit code = $LASTEXITCODE"
```

### Interprétation de `terraform plan -detailed-exitcode`

| Code | Signification |
| :---: | --- |
| **`0`** | Succès, **aucune modification** proposée (infrastructure strictement conforme et idempotente). |
| **`1`** | Erreur (configuration, validation de variables, provider ou accès cluster). |
| **`2`** | Succès, mais des changements ou dérives (*drift*) sont proposés. |

### Vérification des garde-fous de variables (sans `apply`)

```powershell
# Chacune de ces commandes doit echouer immediatement (code 1) avant tout appel destructif
terraform plan -input=false -var="kubernetes_context=minikube"
terraform plan -input=false -var="kubernetes_context=prod-cluster"
terraform plan -input=false -var="namespace_name=default"
terraform plan -input=false -var="namespace_name=kube-system"
terraform plan -input=false -var="namespace_name=personal-ns"
terraform plan -input=false -var="postgres_storage_class_name=gp3"
```

---

## 6. Connexion au backend SmartCampus et vérification de la persistance

### Mode intégré Terraform + Kustomize (recommandé pour `smartcampus-test`)

Depuis la racine du dépôt :

```powershell
$gitSha = (git rev-parse HEAD).Trim()
$imageRef = "smartcampus-backend:sha-$gitSha"
$frontendImageRef = "smartcampus-frontend:sha-$gitSha"

# Construire le frontend avec l'origine interne de l'API intégrée au build Next.js
docker build -f frontend/Dockerfile `
  --build-arg SMARTCAMPUS_API_INTERNAL_URL=http://smartcampus:80 `
  -t $frontendImageRef .

# Controle de rendu statique uniquement (sans toucher au cluster)
.\infra\k8s\scripts\deploy-terraform-lab.ps1 -ImageRef $imageRef -RenderOnly

# Deploiement reel sur un laboratoire deja initialise (conserve le Secret existant sans le modifier)
.\infra\k8s\scripts\deploy-terraform-lab.ps1 -ImageRef $imageRef

# Premiere initialisation d'un nouveau laboratoire strictement vide (autorise explicitement la creation atomique du Secret)
.\infra\k8s\scripts\deploy-terraform-lab.ps1 -ImageRef $imageRef -AllowInitialSecretCreation
```

Le script :
1. Lit les outputs Terraform (`namespace_name`, `postgres_pvc_name`, `kubernetes_context`).
2. Refuse les tags `sha-replace-me` et `latest`, vérifie les deux images Docker locales, ainsi que le contexte `docker-desktop`.
3. Rend l'overlay Kustomize `infra/k8s/terraform-lab` **sans aucun objet `PersistentVolumeClaim`** (le PVC Terraform est réutilisé tel quel) et injecte les images backend/frontend. Par défaut, le tag frontend correspond au tag backend ; `-FrontendImageRef` permet de le préciser explicitement.
4. Contrôle l'état du Secret `smartcampus-db-secret` en distinguant explicitement `Exists`, `NotFound`, `Forbidden`, `Timeout`, `ClusterUnreachable` et autres erreurs `kubectl` :
   - Si le Secret existe : conservé intégralement sans modification ni affichage.
   - Si le Secret est confirmé absent (`NotFound`) : refusé par défaut (et toujours refusé si un `Deployment` ou des pods `postgres` existent déjà) ; n'autorise la création atomique (`kubectl create secret generic`, jamais `apply`, sans écrasement en cas de course `AlreadyExists`) que sur un nouveau laboratoire vide avec `-AllowInitialSecretCreation` explicite.
5. Déploie `ConfigMap` + PostgreSQL 17, attend le rollout PostgreSQL, puis backend Spring Boot et frontend Next.js ; attend chaque rollout dans l'ordre.

### Vérifications applicatives et test de persistance PostgreSQL

```powershell
# Etat des workloads et PVC Bound
kubectl --context docker-desktop -n smartcampus-test get deployments,pods,svc,pvc

# Verifier Flyway V1 a V10
$pgPod = (kubectl --context docker-desktop -n smartcampus-test get pod -l app=postgres -o jsonpath="{.items[0].metadata.name}").Trim()
kubectl --context docker-desktop -n smartcampus-test exec $pgPod -- psql -U smartcampus -d smartcampus -c "SELECT installed_rank, version, description, success FROM flyway_schema_history ORDER BY installed_rank;"

# Test de persistance : remplacer UNIQUEMENT le pod PostgreSQL (ne jamais supprimer le PVC ni le namespace)
kubectl --context docker-desktop -n smartcampus-test delete pod $pgPod
kubectl --context docker-desktop -n smartcampus-test rollout status deployment/postgres --timeout=120s

# Verifier ensuite l'absence de derive cote Terraform (doit retourner 0)
terraform -chdir=infra/terraform/environments/smartcampus-k8s plan -input=false -detailed-exitcode
```

---

## 7. Dépannage

| Symptôme | Cause probable | Résolution |
| --- | --- | --- |
| `terraform` introuvable dans un terminal ou dans Jenkins | Terraform installé via WinGet dans le `PATH` utilisateur après le démarrage de Jenkins ou du terminal. | Ouvrir un nouveau terminal ou redémarrer Jenkins ; les scripts CI (`ci-check-prereqs.ps1`, `ci-terraform-validate.ps1`) rafraîchissent automatiquement le `PATH` registre Windows en complément. |
| `Error: Invalid value for variable` sur `kubernetes_context` ou `namespace_name` | Garde-fou de sécurité actif (`minikube`, `default`, `kube-system`, ou namespace sans préfixe `smartcampus-`). | Utiliser `kubernetes_context = "docker-desktop"` et un namespace préfixé `smartcampus-`. |
| PVC bloqué en `Pending` | StorageClass `hostpath` absente ou Kubernetes Docker Desktop arrêté. | Vérifier `kubectl --context docker-desktop get nodes,sc`. |
| `kubectl` cible `minikube` par erreur | Contexte global non modifié (comportement voulu). | Toujours passer `--context docker-desktop` explicitement dans chaque commande `kubectl`. |
| Erreur `terraform init -lockfile=readonly` sur un nouvel OS | Plateforme non présente dans `.terraform.lock.hcl`. | Contrôler que la plateforme figure dans `terraform providers lock` (`windows_amd64`, `linux_amd64`, `darwin_arm64` sont déjà verrouillées). |

---

## 8. Procédure de suppression contrôlée (pour un futur laboratoire jetable isolé uniquement)

> **Avertissement critique — Isolation stricte des états** :
> - Ne **jamais** exécuter `terraform destroy` directement dans le répertoire `infra/terraform/environments/smartcampus-k8s/` initialisé pour `smartcampus-test`, même en passant `-var="namespace_name=..."` : le backend `.terraform/` pointerait toujours sur l'état de `smartcampus-test` et détruirait ses ressources.
> - Ne **jamais** exécuter `terraform destroy` sur `infra/terraform/` (laboratoire Nginx historique) ni sur `smartcampus-test` tant qu'il est conservé pour la Mission 30.

Toute suppression d'un futur laboratoire jetable (ex. `smartcampus-ephemeral`) **exige impérativement** :
1. Un **fichier d'état dédié et indépendant** (jamais celui de `smartcampus-test`).
2. Un **répertoire de travail Terraform isolé** (copie propre des fichiers `.tf` et `.terraform.lock.hcl` sans `.terraform/`).
3. Une **initialisation explicite du backend dédié** (`-backend-config="path=..."`).
4. Une **vérification préalable de l'identité du cluster**, du **namespace cible** et des **ressources réellement suivies dans l'état** (`terraform state list`).
5. Un **plan de destruction sauvegardé** (`terraform plan -destroy -out=...`), relu intégralement (`terraform show`) pour confirmer qu'il ne concerne **exclusivement** que les ressources du laboratoire jetable.
6. Une **confirmation humaine explicite** avant l'application du plan sauvegardé (`terraform apply <plan>`), suivie de la suppression immédiate du fichier de plan binaire.

```powershell
# === PROCEDURE SECURISEE POUR UN LABORATOIRE JETABLE DEDIE (EXEMPLE: smartcampus-ephemeral) ===
# Compatible Windows PowerShell 5.1 — arret immediat sur toute erreur native ou PowerShell.
$ErrorActionPreference = 'Stop'

function Invoke-Checked {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [Parameter(Mandatory = $true)][string[]]$Arguments,
        [Parameter(Mandatory = $true)][string]$Description
    )
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $output = & $FilePath @Arguments 2>&1
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
    $text = (($output | ForEach-Object { "$_" }) -join "`n").Trim()
    if ($code -ne 0) {
        throw "ARRET SECURITE : echec de '$Description' (exit=$code) : $text"
    }
    return $text
}

$labName     = "smartcampus-ephemeral"
$targetCtx   = "docker-desktop"
$labStateWin = "$env:USERPROFILE\.smartcampus-state\terraform\$labName\terraform.tfstate"
$labState    = $labStateWin -replace '\\','/'
$labPlanFile = "$env:USERPROFILE\.smartcampus-state\terraform\$labName\plans\destroy-$labName-$([Guid]::NewGuid().ToString('N').Substring(0,8)).tfplan"
$isolatedDir = Join-Path ([System.IO.Path]::GetTempPath()) ("tf-destroy-$labName-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))

# 0. Garde-fous : refuser smartcampus-test, tout namespace systeme/non prefixe, et tout contexte non autorise
if ($targetCtx -ne "docker-desktop") {
    throw "INTERDIT : seul le contexte 'docker-desktop' est autorise (recu: '$targetCtx')."
}
if ($labName -eq "smartcampus-test" -or $labName -in @("default", "kube-system", "kube-public", "kube-node-lease") -or -not $labName.StartsWith("smartcampus-")) {
    throw "INTERDIT : le namespace '$labName' est protege ou non autorise pour une destruction."
}
if (-not (Test-Path -LiteralPath $labStateWin -PathType Leaf)) {
    throw "Etat dedie introuvable pour $labName : $labStateWin (verifier le chemin avant toute action)."
}

# 1. Verifier l'identite du cluster et du namespace cible (arret immediat en cas d'erreur)
Invoke-Checked -FilePath "kubectl" -Arguments @("--context", $targetCtx, "cluster-info") -Description "kubectl cluster-info" | Write-Host
Invoke-Checked -FilePath "kubectl" -Arguments @("--context", $targetCtx, "config", "view", "--minify", "--context", $targetCtx, "-o", 'jsonpath={.contexts[0].name} -> {.clusters[0].cluster.server}') -Description "kubectl config view" | Write-Host
Invoke-Checked -FilePath "kubectl" -Arguments @("--context", $targetCtx, "get", "namespace", $labName, "--show-labels") -Description "kubectl get namespace $labName" | Write-Host

# 2. Creer un repertoire de travail temporaire reellement neuf (jamais celui de smartcampus-test)
New-Item -ItemType Directory -Path $isolatedDir -Force | Out-Null
New-Item -ItemType Directory -Path (Split-Path -Parent $labPlanFile) -Force | Out-Null
Copy-Item -Path .\infra\terraform\environments\smartcampus-k8s\*.tf -Destination $isolatedDir -Force
Copy-Item -LiteralPath .\infra\terraform\environments\smartcampus-k8s\.terraform.lock.hcl -Destination $isolatedDir -Force

Push-Location -LiteralPath $isolatedDir
try {
    # 3. Initialiser explicitement le backend dedie au laboratoire jetable
    Invoke-Checked -FilePath "terraform" -Arguments @("init", "-input=false", "-lockfile=readonly", "-backend-config=path=$labState") -Description "terraform init (backend dedie)" | Out-Null

    # 4. Controler les outputs et la liste exacte des ressources gerees par cet etat
    $stateNs = (Invoke-Checked -FilePath "terraform" -Arguments @("output", "-raw", "namespace_name") -Description "terraform output namespace_name").Trim()
    if ($stateNs -ne $labName) {
        throw "ARRET SECURITE : l'etat pointe sur '$stateNs' au lieu de '$labName'."
    }
    $managedResources = @(
        (Invoke-Checked -FilePath "terraform" -Arguments @("state", "list") -Description "terraform state list") -split "`r?`n" |
            ForEach-Object { $_.Trim() } | Where-Object { $_ }
    )
    Write-Host "=== Ressources gerees par l'etat dedie ($labName) ==="
    $managedResources | ForEach-Object { Write-Host " - $_" }
    $expectedResources = @("kubernetes_namespace_v1.smartcampus", "kubernetes_persistent_volume_claim_v1.postgres_data")
    $unexpected = $managedResources | Where-Object { $_ -notin $expectedResources }
    if ($managedResources.Count -eq 0 -or $unexpected.Count -gt 0) {
        throw "ARRET SECURITE : liste de ressources Terraform inattendue ($($managedResources -join ', '))."
    }

    # 5. Generer et sauvegarder un plan de destruction controle
    Invoke-Checked -FilePath "terraform" -Arguments @(
        "plan", "-destroy", "-input=false", "-no-color",
        "-var=kubernetes_context=$targetCtx",
        "-var=namespace_name=$labName",
        "-var=environment=lab",
        "-out=$labPlanFile"
    ) -Description "terraform plan -destroy" | Out-Null

    # 6. Refuser un plan absent, vide ou non verifiable, puis relire le plan sauvegarde
    if (-not (Test-Path -LiteralPath $labPlanFile -PathType Leaf) -or (Get-Item -LiteralPath $labPlanFile).Length -le 0) {
        throw "ARRET SECURITE : plan de destruction absent ou vide ($labPlanFile)."
    }
    $planSummary = Invoke-Checked -FilePath "terraform" -Arguments @("show", "-no-color", $labPlanFile) -Description "terraform show (plan destroy)"
    if ([string]::IsNullOrWhiteSpace($planSummary)) {
        throw "ARRET SECURITE : plan de destruction non verifiable (sortie terraform show vide)."
    }
    Write-Host $planSummary
    if ($planSummary -match 'smartcampus-test') {
        throw "ARRET SECURITE : le plan de destruction reference 'smartcampus-test' !"
    }
    if ($planSummary -notmatch [Regex]::Escape($labName)) {
        throw "ARRET SECURITE : le plan de destruction ne reference pas explicitement '$labName'."
    }

    # 7. Confirmation humaine explicite obligatoire avant toute suppression reelle
    $confirm = Read-Host "Tapez DETRUIRE-$labName pour appliquer ce plan de destruction"
    if ($confirm -ne "DETRUIRE-$labName") {
        throw "Destruction annulee par l'operateur."
    }

    # 8. Supprimer uniquement les ressources applicatives explicitement nommees du laboratoire (jamais --all)
    $explicitK8sResources = @(
        @("deployment", "smartcampus"),
        @("deployment", "postgres"),
        @("service",    "smartcampus"),
        @("service",    "postgres"),
        @("configmap",  "smartcampus-config"),
        @("secret",     "smartcampus-db-secret")
    )
    foreach ($res in $explicitK8sResources) {
        Invoke-Checked -FilePath "kubectl" -Arguments @(
            "--context", $targetCtx, "-n", $labName,
            "delete", $res[0], $res[1], "--ignore-not-found=true"
        ) -Description "kubectl delete $($res[0])/$($res[1])" | Write-Host
    }

    # 9. Appliquer le plan de destruction sauvegarde et verifie
    Invoke-Checked -FilePath "terraform" -Arguments @("apply", "-input=false", "-no-color", $labPlanFile) -Description "terraform apply (destroy plan)" | Write-Host
} finally {
    Pop-Location
    if (Test-Path -LiteralPath $labPlanFile) {
        Remove-Item -LiteralPath $labPlanFile -Force -ErrorAction SilentlyContinue
    }
    if (Test-Path -LiteralPath $isolatedDir) {
        Remove-Item -LiteralPath $isolatedDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}
```

Note : avec `StorageClass: hostpath` (`ReclaimPolicy: Delete`), la destruction du PVC entraîne la suppression définitive du volume de données PostgreSQL associé. Effectuer un dump `pg_dump` préalable si des données doivent être conservées.
