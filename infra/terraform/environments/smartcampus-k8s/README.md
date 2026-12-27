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
| **Kubernetes / Kustomize** (`k8s/` + `infra/k8s/terraform-lab/`) | `ConfigMap`, référence au `Secret` `smartcampus-db-secret` (créé hors Git), `Deployment`/`Service` PostgreSQL 17, `Deployment`/`Service` Spring Boot (`3` réplicas, sondes Actuator, ressources CPU/RAM, `securityContext`). Le PVC est supprimé du rendu Kustomize (`$patch: delete`) pour éviter tout conflit Terraform/`kubectl`. | Ne recrée jamais le PVC ni le Namespace en mode Terraform. Le mode autonome historique `kubectl apply -f k8s/` reste 100 % fonctionnel sans Terraform. |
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
- **Image backend SmartCampus** : construite et taguée par SHA Git complet (`smartcampus-backend:sha-<SHA>`), disponible dans Docker Desktop.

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

### Sauvegarde et restauration de l'état local

```powershell
# Sauvegarde horodatee hors depot + empreinte SHA-256
$stamp = (Get-Date).ToUniversalTime().ToString("yyyyMMdd-HHmmssZ")
$src   = "$env:USERPROFILE\.smartcampus-state\terraform\smartcampus-k8s\terraform.tfstate"
$dst   = "$env:USERPROFILE\.smartcampus-state\backups\smartcampus-k8s-$stamp.tfstate"
New-Item -ItemType Directory -Path (Split-Path $dst) -Force | Out-Null
Copy-Item -LiteralPath $src -Destination $dst -Force
Get-FileHash -Algorithm SHA256 -LiteralPath $dst

# Restauration controlee (jamais depuis GitHub)
Copy-Item -LiteralPath $dst -Destination $src -Force
Get-FileHash -Algorithm SHA256 -LiteralPath $src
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

# Controle de rendu statique uniquement (sans toucher au cluster)
.\infra\k8s\scripts\deploy-terraform-lab.ps1 -ImageRef $imageRef -RenderOnly

# Deploiement reel dans le namespace issu de Terraform (cree le Secret si absent, sans l'afficher)
.\infra\k8s\scripts\deploy-terraform-lab.ps1 -ImageRef $imageRef
```

Le script :
1. Lit les outputs Terraform (`namespace_name`, `postgres_pvc_name`, `kubernetes_context`).
2. Refuse tout tag `sha-replace-me` ou `latest` ainsi que tout contexte différent de `docker-desktop`.
3. Rend l'overlay Kustomize `infra/k8s/terraform-lab` **sans aucun objet `PersistentVolumeClaim`** (le PVC Terraform est réutilisé tel quel).
4. Crée le Secret `smartcampus-db-secret` avec un mot de passe aléatoire cryptographique si absent (fichier temporaire ACL restreinte supprimé dans `finally`, valeur jamais affichée).
5. Déploie `ConfigMap` + PostgreSQL 17, attend le rollout PostgreSQL, puis déploie Spring Boot (`3` réplicas) et attend le rollout applicatif.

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

## 8. Procédure de suppression contrôlée (pour un futur laboratoire jetable uniquement)

> **Avertissement** : ne **jamais** exécuter `terraform destroy` sur `infra/terraform/` (laboratoire Nginx historique) ni sur `smartcampus-test` tant qu'il est conservé pour la Mission 30.

Pour un futur laboratoire jetable dédié (ex. `namespace_name = "smartcampus-ephemeral"`, avec son propre fichier d'état dédié) :

```powershell
# 1. Supprimer d'abord les workloads applicatifs dans le namespace jetable
kubectl --context docker-desktop -n smartcampus-ephemeral delete deployment,service,configmap,secret --all

# 2. Previsualiser la destruction Terraform avant execution
Set-Location .\infra\terraform\environments\smartcampus-k8s
terraform plan -destroy -input=false -var="namespace_name=smartcampus-ephemeral" -var="environment=lab"

# 3. Appliquer la destruction uniquement apres revue du plan
terraform destroy -input=false -var="namespace_name=smartcampus-ephemeral" -var="environment=lab"
```

Note : avec `StorageClass: hostpath` (`ReclaimPolicy: Delete`), la destruction du PVC entraîne la suppression définitive du volume de données PostgreSQL associé. Effectuer un dump `pg_dump` préalable si des données doivent être conservées.
