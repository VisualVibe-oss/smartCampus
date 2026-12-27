# Infrastructure Terraform — SmartCampus (`infra/terraform`)

> **Note d'architecture (`SC-50`)** : ce répertoire racine historique (`infra/terraform/`) héberge le laboratoire Docker Nginx de démonstration (`kreuzwerker/docker`), conservé intact avec son état local indépendant.
> L'infrastructure Terraform opérationnelle intégrée au projet SmartCampus Kubernetes (namespace `smartcampus-test`, PVC PostgreSQL `postgres-data`, intégration Kustomize et validation Jenkins) se trouve dans la nouvelle racine indépendante : **[`infra/terraform/environments/smartcampus-k8s/`](./environments/smartcampus-k8s/README.md)**.

## 1. Objectif de l'infrastructure

Ce répertoire définit l'infrastructure locale Docker de démonstration SmartCampus en Infrastructure as Code (IaC) avec Terraform. Il permet de provisionner de manière reproductible les conteneurs web de laboratoire sans dépendre d'un abonnement cloud ni de ressources externes payantes.

## 2. Architecture existante

L'infrastructure repose sur un module racine et un module local réutilisable :

- `infra/terraform/version.tf` : contraintes de version Terraform, déclaration du provider `kreuzwerker/docker` et configuration du socket Docker (`unix:///var/run/docker.sock`).
- `infra/terraform/variables.tf` : variables d'entrée racine (`environment`, `naming`).
- `infra/terraform/main.tf` :
  - préfixe de nommage `local.prefix = "${var.naming}-${var.environment}"` (par défaut `smartcampus-dev`) ;
  - image Docker `docker_image.nginx` basée sur `nginx:alpine` (`keep_locally = true`) ;
  - module `front` (`./modules/web`) exposant le conteneur `<prefix>-front` sur `127.0.0.1:8082 -> 80` ;
  - module `demo` (`./modules/web`) exposant le conteneur `<prefix>-demo` sur `127.0.0.1:8083 -> 80`.
- `infra/terraform/outputs.tf` : sorties `front_name` et `demo_name` (noms des conteneurs uniquement).
- `infra/terraform/modules/web/` : module local (`main.tf`, `variables.tf`, `outputs.tf`, `version.tf`) qui crée une ressource `docker_container.web` liée exclusivement à l'interface locale `127.0.0.1`.
- `infra/terraform/.terraform.lock.hcl` : fichier de verrouillage des dépendances de providers (suivi par Git).
- `infra/terraform/terraform.tfvars.example` : modèle de variables sans secret (suivi par Git).

## 3. Prérequis Terraform et Docker

- **Terraform** : version `>= 1.10, < 2.0` (conforme à `version.tf`).
- **Docker Engine / Docker Desktop** : démon Docker actif et accessible via le socket configuré.
- **Accès réseau** (uniquement lors du `terraform init` initial) pour télécharger le provider depuis le registre officiel `registry.terraform.io`.

## 4. Versions du provider et rôle de `.terraform.lock.hcl`

- **Provider utilisé** : `kreuzwerker/docker`
- **Contrainte déclarée** : `~> 4.2.0` (racine) et `>= 4.2.0` (module `modules/web`)
- **Version verrouillée** : `4.2.0`

Le fichier `.terraform.lock.hcl` **doit impérativement rester versionné dans Git**. Il garantit :

- la reproductibilité de la version exacte du provider (`4.2.0`) pour toute l'équipe et la CI ;
- la vérification cryptographique des empreintes (`h1:` et `zh:`) lors du téléchargement depuis le registre officiel, protégeant contre toute altération ou substitution de binaire.

En contrepartie, le répertoire `.terraform/` (qui contient les binaires téléchargés et le cache local) **ne doit jamais être committé**. Ne jamais exécuter des binaires de providers provenant d'un dossier `.terraform/` qui aurait été versionné.

## 5. Initialisation de Terraform

Depuis `infra/terraform/` :

```bash
terraform init -input=false -lockfile=readonly
```

Pour une validation locale ou CI sans backend distant ni accès au démon Docker :

```bash
terraform init -backend=false -input=false -lockfile=readonly
```

Bonnes pratiques :

- Ne pas utiliser `terraform init -upgrade` sans décision d'équipe documentée et revue de la mise à jour de `.terraform.lock.hcl`.
- Si l'équipe a besoin ultérieurement de supporter plusieurs plateformes (`linux_amd64`, `windows_amd64`, `darwin_arm64`) en mode `-lockfile=readonly`, utiliser `terraform providers lock` de façon contrôlée dans une tâche dédiée afin d'enregistrer les empreintes `h1:` multiplateformes.

## 6. Préparation du fichier `terraform.tfvars` local

1. Copier le modèle versionné vers un fichier local ignoré par Git :

   ```bash
   cp terraform.tfvars.example terraform.tfvars
   ```

2. Adapter les valeurs locales si besoin (`environment`, `naming`).
3. Vérifier que `terraform.tfvars` est bien ignoré avant tout commit :

   ```bash
   git check-ignore -v infra/terraform/terraform.tfvars
   ```

## 7. Gestion sécurisée des variables et secrets

Les variables actuelles (`environment`, `naming`) ne sont pas sensibles. Pour toute future variable contenant un secret (mot de passe, jeton, clé API, certificat) :

- déclarer `sensitive = true` sur la variable et sur tout `output` qui en dérive ;
- **ne fournir aucune valeur sensible par défaut** dans `variables.tf` ;
- injecter la valeur à l'exécution via les variables d'environnement `TF_VAR_<nom>` (ex. `export TF_VAR_db_password=...` ou un gestionnaire de secrets) plutôt que de l'écrire en clair dans un fichier versionné ;
- vérifier les `outputs.tf` afin qu'aucune donnée sensible ne fuite en clair dans la console ou la CI.

> **Attention** : l'attribut `sensitive = true` masque uniquement l'affichage dans la sortie CLI de Terraform (`plan`, `apply`, journaux). **Il ne chiffre pas** les fichiers `terraform.tfstate`, `terraform.tfstate.backup` ni les fichiers `tfplan`. Ces fichiers doivent être traités comme strictement confidentiels.

## 8. Formatage et validation statique (`fmt` et `validate`)

Avant tout commit, exécuter depuis `infra/terraform/` :

```bash
terraform fmt -check -recursive
terraform init -backend=false -input=false -lockfile=readonly
terraform validate -no-color
```

Pour corriger automatiquement un écart de formatage :

```bash
terraform fmt -recursive
```

## 9. Cycle de vie `plan` / `apply` / `destroy` (à titre documentaire)

Ces commandes interagissent avec le démon Docker local et modifient l'état réel ; elles ne doivent être lancées qu'en environnement de laboratoire contrôlé :

```bash
# 1. Prévisualiser les changements sans modifier les conteneurs
terraform plan -out=tfplan

# 2. Appliquer le plan vérifié
terraform apply tfplan

# 3. Supprimer le fichier de plan binaire local dès qu'il n'est plus utile
rm -f tfplan

# 4. Détruire l'infrastructure de laboratoire lorsqu'elle n'est plus nécessaire
terraform destroy
```

Ne jamais committer `tfplan` ni publier la sortie non expurgée d'un plan pouvant contenir des valeurs sensibles.

## 10. Gestion, sauvegarde et risques liés à `terraform.tfstate`

Le fichier `terraform.tfstate` (et son éventuel `terraform.tfstate.backup`) décrit la correspondance entre la configuration HCL et les ressources Docker réelles.

### Règles de gestion

- Ne jamais versionner `terraform.tfstate`, `terraform.tfstate.*` ou `terraform.tfstate.d/` dans Git.
- Conserver une sauvegarde locale hors du dépôt Git, dans un répertoire privé de l'utilisateur avec permissions restreintes (ex. ACL Windows limitée au compte courant ou `chmod 600` sous Linux/WSL).
- Ne jamais partager, copier-coller ou publier le contenu de `terraform.tfstate` dans Jira, GitHub, un rapport ou un journal CI.
- Ne jamais remplacer un état local personnel par un fichier issu de GitHub.

### Risques en cas de perte du fichier d'état

Si `terraform.tfstate` est perdu ou corrompu alors que les conteneurs Docker existent encore :

- Terraform ne connaît plus les ressources déjà provisionnées et tentera de les recréer ;
- la recréation échoue généralement par conflit de noms (`smartcampus-dev-front`, `smartcampus-dev-demo`) ou de ports (`8082`, `8083`) ;
- une réconciliation manuelle devient nécessaire (`terraform import` ou nettoyage contrôlé des conteneurs orphelins).

## 11. Procédure de restauration de l'état local après synchronisation Git

Lorsque la suppression de `infra/terraform/terraform.tfstate` du suivi Git est fusionnée dans `main`, un `git pull` sur un poste qui possédait l'ancienne version suivie supprimera le fichier local du répertoire de travail. Procédure sécurisée à suivre :

1. **Avant `git pull`** : sauvegarder votre `infra/terraform/terraform.tfstate` existant hors du dépôt Git dans un dossier privé à accès restreint (si ce n'est pas déjà fait), et relever son empreinte SHA-256 :

   ```powershell
   # Exemple PowerShell (hors depot)
   $backupDir = "$env:USERPROFILE\.smartcampus-backups\terraform-state-SC53"
   New-Item -ItemType Directory -Force -Path $backupDir | Out-Null
   Copy-Item .\infra\terraform\terraform.tfstate "$backupDir\terraform.tfstate" -Force
   icacls $backupDir /inheritance:r /grant:r "$($env:USERNAME):(OI)(CI)F"
   Get-FileHash -Algorithm SHA256 "$backupDir\terraform.tfstate"
   ```

2. **Synchroniser `main`** :

   ```bash
   git checkout main
   git pull origin main
   ```

3. **Vérifier l'exclusion Git** :

   ```bash
   git check-ignore -v infra/terraform/terraform.tfstate
   ```

4. **Restaurer votre état local personnel depuis votre sauvegarde privée** (sans jamais récupérer d'état depuis GitHub) :

   ```powershell
   Copy-Item "$env:USERPROFILE\.smartcampus-backups\terraform-state-SC53\terraform.tfstate" .\infra\terraform\terraform.tfstate -Force
   Get-FileHash -Algorithm SHA256 .\infra\terraform\terraform.tfstate
   ```

5. **Vérifier que Git reste propre** :

   ```bash
   git status
   ```

   `infra/terraform/terraform.tfstate` ne doit pas apparaître comme fichier non suivi ou modifié.

## 12. Exclusions Git et Docker

Les fichiers générés et sensibles Terraform sont exclus dans :

- `.gitignore` (racine) : `**/.terraform/`, `*.tfstate`, `*.tfstate.*`, `*.tfvars`, `*.tfvars.json`, `tfplan`, `*.tfplan`, `crash.log`, `crash.*.log`, `override.tf`, `override.tf.json`, `*_override.tf`, `*_override.tf.json`, `.terraformrc`, `terraform.rc`, avec exceptions explicites `!*.tfvars.example` et `!*.tfvars.json.example`.
- `.dockerignore` (racine) : exclut ces mêmes artefacts du contexte de construction Docker afin qu'aucun état, plan, cache ou fichier `.tfvars` local ne soit envoyé au démon Docker lors d'un `docker build`.

## 13. Compatibilité Windows, WSL et Linux

Le fichier `infra/terraform/version.tf` configure actuellement le provider Docker avec :

```hcl
provider "docker" {
  host = "unix:///var/run/docker.sock"
}
```

Conséquences selon l'environnement d'exécution :

- **Linux natif** : fonctionne directement dès lors que l'utilisateur a accès à `/var/run/docker.sock`.
- **Windows avec WSL2** : fonctionne dans une distribution WSL2 (ex. Ubuntu) lorsque l'intégration WSL2 est activée dans Docker Desktop (Docker expose `/var/run/docker.sock` dans WSL2).
- **Windows PowerShell natif** : **ne fonctionne pas nativement** avec `unix:///var/run/docker.sock`, car Docker Desktop sous Windows utilise un named pipe (`npipe:////./pipe/docker_engine`). Cette configuration n'est volontairement pas modifiée ici afin de préserver la compatibilité avec l'environnement existant.
- **Validation statique isolée sans Terraform installé localement** : il est possible d'exécuter `terraform fmt`, `terraform init -backend=false -input=false -lockfile=readonly` et `terraform validate` via l'image officielle `hashicorp/terraform` sur une copie propre des fichiers sources (sans monter d'état réel ni le socket Docker).

## 14. Recommandations futures pour un backend distant sécurisé

Dès que l'infrastructure dépassera le cadre d'un poste individuel (travail collaboratif ou déploiement partagé), il est recommandé de migrer vers un backend distant sécurisé offrant :

- **chiffrement au repos** (KMS / AES-256) et **chiffrement en transit** (TLS) ;
- **verrouillage d'état** (*state locking*) pour empêcher les exécutions concurrentes ;
- **contrôle d'accès minimal** (IAM / RBAC dédié, accès audité) ;
- **versioning et sauvegardes automatiques** du fichier d'état.

Exemples d'options envisageables ultérieurement selon l'environnement retenu par l'équipe : stockage objet S3 compatible (ou MinIO sécurisé) avec verrouillage, backend PostgreSQL chiffré (TLS + accès restreint), ou HCP Terraform / GitLab Managed Terraform State. Aucun backend distant n'est activé aujourd'hui afin de ne pas introduire de dépendance cloud ou d'identifiants supplémentaires.
