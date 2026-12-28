# Déploiement Kubernetes SmartCampus — Gestion sécurisée des ConfigMaps et Secrets

Ce guide documente la séparation entre la configuration non sensible (`ConfigMap`) et les identifiants sensibles (`Secret`), l'activation de Flyway (`SPRING_PROFILES_ACTIVE=postgres`), les sondes de santé (`startupProbe`, `readinessProbe`, `livenessProbe`) et le dimensionnement des ressources pour le déploiement Kubernetes de SmartCampus (tickets Jira `SC-46`, `SC-48`, `SC-134`, `SC-135`, `SC-136`, `SC-138`, `SC-160`, `SC-198`).

---

## 1. Architecture de configuration et principes de sécurité

| Ressource Kubernetes | Nom | Contenu | Suivi dans Git |
| --- | --- | --- | --- |
| `ConfigMap` | `smartcampus-config` | `SPRING_APPLICATION_NAME`, `SERVER_PORT`, `SPRING_PROFILES_ACTIVE` (`postgres`), `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` | Oui (`k8s/configmap.yaml`) |
| `Secret` (`Opaque`) | `smartcampus-db-secret` | `SPRING_DATASOURCE_PASSWORD` | **Non** (créé hors Git) |
| `Deployment` + `Service` | `smartcampus-frontend` | Image Next.js, port conteneur 3000 ; proxy `/api/*` vers `smartcampus:80` intégré au build | Oui (`k8s/frontend.yaml`) |

Les workloads PostgreSQL et backend consomment exactement le même `Secret` (`smartcampus-db-secret`) et la même clé (`SPRING_DATASOURCE_PASSWORD`) :

- **PostgreSQL** (`k8s/postgres.yaml`) :
  - `POSTGRES_USER` ← `ConfigMap` `smartcampus-config` / clé `SPRING_DATASOURCE_USERNAME`
  - `POSTGRES_PASSWORD` ← `Secret` `smartcampus-db-secret` / clé `SPRING_DATASOURCE_PASSWORD`
- **Backend Spring Boot** (`k8s/deployment.yaml`, `replicas: 3`) :
  - `envFrom` ← `ConfigMap` `smartcampus-config` + `Secret` `smartcampus-db-secret` (injecte `SPRING_PROFILES_ACTIVE=postgres`, `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `SPRING_APPLICATION_NAME`, `SERVER_PORT`).
  - Flyway applique et valide les migrations **V1 à V10** (Hibernate en mode `validate`) ; le profil `demo` et le mode JWT restent désactivés par défaut.
  - Au démarrage simultané des 3 réplicas sur une base PostgreSQL 17 vierge, Flyway sérialise les migrations via le verrou PostgreSQL sur `flyway_schema_history` (un réplica applique V1–V10, les deux autres attendent puis constatent le schéma à jour).
- **Frontend Next.js** (`k8s/frontend.yaml`) :
  - `Deployment/smartcampus-frontend` (1 réplica, utilisateur non-root, filesystem en lecture seule, ressources bornées et sondes HTTP sur `/login`).
  - `Service/smartcampus-frontend` expose le port `80` du cluster vers le port conteneur `3000`.
  - Le `Dockerfile` doit être construit avec `SMARTCAMPUS_API_INTERNAL_URL=http://smartcampus:80` : Next.js transmet ainsi les requêtes `/api/*` au Service du backend, sans exposer l'API directement au navigateur.

### Principes essentiels

1. **Aucun secret versionné dans Git** : `k8s/secret.yaml`, `k8s/secret.env` et leurs variantes sont exclus dans `.gitignore` et `.dockerignore`.
2. **Modèles hors de `k8s/`** : les exemples (`docs/k8s/secret.env.example`, `docs/k8s/secret.yaml.example`) sont volontairement placés dans `docs/k8s/` avec l'extension `.example` afin de ne **jamais** être appliqués automatiquement par `kubectl apply -f k8s/`.
3. **Aucun mot de passe par défaut** : aucun mot de passe de démonstration n'est codé en dur dans les manifestes Kubernetes ni dans `compose.yaml`.
4. **Base64 n'est pas un chiffrement** : dans un objet Kubernetes `Secret`, le champ `data:` est uniquement encodé en Base64 (réversible immédiatement) et `stringData:` est en clair. Protéger les fichiers locaux, l'accès RBAC au cluster et activer le chiffrement au repos (`etcd`) sur un cluster de production.
5. **Jamais de secret en argument de ligne de commande** : ne pas utiliser `--from-literal=SPRING_DATASOURCE_PASSWORD=...`, qui expose le mot de passe dans l'historique du terminal, la liste des processus et les journaux CI.

---

## 2. Prérequis

- `kubectl` configuré sur le contexte Kubernetes cible (`kubectl config current-context`).
- Un cluster Kubernetes disponible (local tel que `kind`, `minikube`, Docker Desktop Kubernetes, ou cluster distant).
- Les images backend et frontend versionnées par SHA Git et accessibles par le cluster : `smartcampus-backend:sha-<git-sha>` (construite depuis `backend/Dockerfile`) et `smartcampus-frontend:sha-<git-sha>` (construite depuis `frontend/Dockerfile`). Pour le frontend, utiliser `--build-arg SMARTCAMPUS_API_INTERNAL_URL=http://smartcampus:80`. Ne pas utiliser `latest` ni réutiliser un tag fixe.
- Le namespace cible créé et sélectionné (ou précisé explicitement avec `-n <namespace>` dans toutes les commandes).

---

## 3. Préparation des variables locales

1. Copier le modèle d'environnement vers un fichier local ignoré par Git :

   **Linux / macOS :**
   ```bash
   cp docs/k8s/secret.env.example k8s/secret.env
   chmod 600 k8s/secret.env
   ```

   **Windows (PowerShell) :**
   ```powershell
   Copy-Item docs/k8s/secret.env.example k8s/secret.env
   ```

2. Éditer `k8s/secret.env` et remplacer `REMPLACER_PAR_UN_MOT_DE_PASSE_FORT` par un mot de passe robuste (sans guillemets superflus ni espaces en fin de ligne).

3. Vérifier que le fichier local est bien ignoré par Git avant toute opération :

   ```bash
   git check-ignore -v k8s/secret.env
   git status --short
   ```

> **Note :** Si vous possédiez déjà un fichier local `k8s/secret.yaml`, ne le réintroduisez jamais dans Git (`git check-ignore -v k8s/secret.yaml` confirme qu'il est ignoré).

---

## 4. Création sécurisée du Secret Kubernetes

Créer ou mettre à jour le Secret `smartcampus-db-secret` à partir du fichier local ignoré par Git, sans transmettre la valeur dans les arguments du terminal :

**Linux / macOS :**
```bash
kubectl create secret generic smartcampus-db-secret \
  --from-env-file=k8s/secret.env \
  --dry-run=client -o yaml | kubectl apply -f -
```

**Windows (PowerShell) :**
```powershell
kubectl create secret generic smartcampus-db-secret `
  --from-env-file=k8s/secret.env `
  --dry-run=client -o yaml | kubectl apply -f -
```

Cette commande est **idempotente** : elle crée le Secret s'il n'existe pas ou le met à jour s'il existe déjà, en conservant le nom `smartcampus-db-secret` et la clé `SPRING_DATASOURCE_PASSWORD`.

> **Alternative sans conserver de fichier sur le poste :** supprimer `k8s/secret.env` immédiatement après la création du Secret si votre politique de poste l'exige, ou générer le Secret depuis votre gestionnaire de mots de passe / Jenkins Credentials.

---

## 5. Ordre de déploiement

Respecter l'ordre suivant afin que les pods disposent du `Secret` et du `ConfigMap` dès leur démarrage :

1. **Créer le Secret** `smartcampus-db-secret` (section 4).
2. **Appliquer la configuration non sensible** :
   ```bash
   kubectl apply -f k8s/configmap.yaml
   ```
3. **Déployer PostgreSQL** (PVC `postgres-data`, Service `postgres`, Deployment `postgres`) et attendre qu'il soit prêt :
   ```bash
   kubectl apply -f k8s/postgres.yaml
   kubectl rollout status deployment/postgres
   ```
4. **Construire et déployer l'API SmartCampus** (en ciblant explicitement le tag Git SHA construit) :
   ```powershell
   $gitSha = (git rev-parse HEAD).Trim()
   kubectl apply -f k8s/deployment.yaml
   kubectl set image deployment/smartcampus "smartcampus=smartcampus-backend:sha-$gitSha"
   kubectl apply -f k8s/service.yaml
   kubectl rollout status deployment/smartcampus
   ```
5. **Construire le frontend avec l'adresse du Service backend intégrée au build, puis le déployer** :
   ```powershell
   $gitSha = (git rev-parse HEAD).Trim()
   docker build -f frontend/Dockerfile `
     --build-arg SMARTCAMPUS_API_INTERNAL_URL=http://smartcampus:80 `
     -t "smartcampus-frontend:sha-$gitSha" .
   kubectl apply -f k8s/frontend.yaml
   kubectl set image deployment/smartcampus-frontend "smartcampus-frontend=smartcampus-frontend:sha-$gitSha"
   kubectl rollout status deployment/smartcampus-frontend
   kubectl --context docker-desktop -n smartcampus-test port-forward svc/smartcampus-frontend 3000:80
   ```
   Ouvre ensuite `http://localhost:3000`. Sur Docker Desktop Kubernetes, l'image construite localement est généralement disponible au cluster. Pour un autre cluster, pousse l'image vers le registre configuré ou charge-la dans le cluster avant le rollout.

### Durcissement sécurité du Deployment backend (`SC-133`)

`k8s/deployment.yaml` est compatible avec le standard Kubernetes **Pod Security `restricted`** :
- **Pod `securityContext`** : `runAsNonRoot: true`, `runAsUser: 10001`, `runAsGroup: 10001`, `fsGroup: 10001`, `seccompProfile.type: RuntimeDefault`.
- **Conteneur `securityContext`** : `allowPrivilegeEscalation: false`, `readOnlyRootFilesystem: true`, `capabilities.drop: [ALL]`.
- **Espace temporaire** : volume `emptyDir` (`sizeLimit: 128Mi`) monté sur `/tmp` (aligné avec `-Djava.io.tmpdir=/tmp` de l'image).

> Une fois le Secret `smartcampus-db-secret` créé et les images construites, `kubectl apply -f k8s/` peut appliquer les manifestes (`configmap.yaml`, `postgres.yaml`, `deployment.yaml`, `service.yaml`, `frontend.yaml`). Cette commande ne lit pas le fichier `Kustomization` (sans extension). Les images doivent porter des tags réels, pas `sha-replace-me`; pour le frontend, l'adresse interne du backend doit avoir été définie au build. Les fichiers d'exemple dans `docs/k8s/` ne sont jamais appliqués par cette commande.

### Mode intégré Terraform + Kustomize (`SC-50`)

Lorsque le socle d'infrastructure (Namespace `smartcampus-test` et PVC `postgres-data`) est provisionné par Terraform (`infra/terraform/environments/smartcampus-k8s/`), **ne pas appliquer `k8s/postgres.yaml` directement** afin d'éviter qu'un même PVC soit administré simultanément par Terraform et `kubectl`.

Utiliser à la place l'overlay Kustomize dédié [`infra/k8s/terraform-lab/kustomization.yaml`](../../infra/k8s/terraform-lab/kustomization.yaml) et son script [`infra/k8s/scripts/deploy-terraform-lab.ps1`](../../infra/k8s/scripts/deploy-terraform-lab.ps1) :

- `k8s/Kustomization` (sans extension `.yaml`) préserve intégralement le mode autonome `kubectl apply -f k8s/` tout en permettant à Kustomize de composer les manifestes sans duplication.
- L'overlay `infra/k8s/terraform-lab` supprime `PersistentVolumeClaim/postgres-data` (`$patch: delete`) pour réutiliser le PVC provisionné par Terraform.
- Le script `deploy-terraform-lab.ps1` lit `terraform output -json`, interdit `sha-replace-me` et `:latest`, conserve intégralement tout Secret `smartcampus-db-secret` existant, refuse par défaut toute recréation de Secret sur une infrastructure existante ou en cas d'erreur `kubectl` (`Forbidden`, `Timeout`, cluster inaccessible), n'autorise la création atomique initiale qu'avec `-AllowInitialSecretCreation` sur un laboratoire neuf et vide (sans jamais afficher la valeur ni écraser en cas de course `AlreadyExists`), puis déploie PostgreSQL, backend Spring Boot et frontend Next.js dans cet ordre. Par défaut, il attend les images `smartcampus-backend:<tag>` et `smartcampus-frontend:<même tag>` locales ; l'image frontend doit être construite avec `SMARTCAMPUS_API_INTERNAL_URL=http://smartcampus:80`.

Voir [`infra/terraform/environments/smartcampus-k8s/README.md`](../../infra/terraform/environments/smartcampus-k8s/README.md) pour la procédure complète.

---

## 6. Vérifications sans divulgation des valeurs

Pour contrôler le déploiement sans jamais afficher, copier ou journaliser le mot de passe :

```bash
# Vérifier l'existence du Secret, son type et le nombre de clés (aucune valeur affichée)
kubectl get secret smartcampus-db-secret

# Vérifier les noms de clés et la taille en octets (aucune valeur affichée)
kubectl describe secret smartcampus-db-secret

# Vérifier les clés non sensibles du ConfigMap
kubectl get configmap smartcampus-config -o yaml

# Vérifier l'état des déploiements, pods et services
kubectl get deployments,pods,svc

# Vérifier l'état des sondes (readiness / liveness) sans exposer de secrets
kubectl rollout status deployment/postgres
kubectl rollout status deployment/smartcampus
kubectl rollout status deployment/smartcampus-frontend
```

### Commandes à proscrire dans les journaux, captures et tickets

- **Ne jamais exécuter en journalisation ou capture** : `kubectl get secret smartcampus-db-secret -o yaml` ou `-o json` ou `-o jsonpath='{.data.*}' | base64 -d`.
- Ne jamais coller de valeur encodée en Base64 dans un ticket Jira, une Pull Request ou un rapport.

---

## 7. Rotation d'un mot de passe compromis et base PostgreSQL déjà initialisée

> **Point critique — Base PostgreSQL déjà initialisée :**
> **Modifier uniquement le Secret Kubernetes `smartcampus-db-secret` ne change PAS automatiquement le mot de passe d'une base PostgreSQL déjà initialisée.**
>
> L'image officielle `postgres:17` n'utilise la variable `POSTGRES_PASSWORD` qu'au moment de la **toute première initialisation** d'un répertoire `/var/lib/postgresql/data` vide. Lorsque le `PersistentVolumeClaim` (`postgres-data`) contient déjà une base initialisée, PostgreSQL conserve l'ancien mot de passe interne. Mettre à jour uniquement le Secret Kubernetes casserait alors la connexion de Spring Boot (`password authentication failed`).

### Procédure de rotation sécurisée (sans supprimer le PVC `postgres-data`)

1. **Générer un nouveau mot de passe fort** (gestionnaire de secrets ou générateur cryptographique, jamais repris de l'historique Git).
2. **Mettre à jour le mot de passe dans PostgreSQL en interactif** (évite que le mot de passe apparaisse dans les arguments CLI ou l'historique shell) :
   ```bash
   kubectl exec -it deployment/postgres -- psql -U smartcampus -d smartcampus
   ```
   Puis, dans l'invite `psql`, utiliser la commande interactive (qui ne journalise pas le mot de passe en clair dans les arguments) :
   ```sql
   \password smartcampus
   ```
   Saisir deux fois le nouveau mot de passe, puis quitter avec `\q`.
3. **Mettre à jour le fichier local ou le gestionnaire de credentials**, puis mettre à jour le Secret Kubernetes `smartcampus-db-secret` (section 4) :
   ```bash
   kubectl create secret generic smartcampus-db-secret \
     --from-env-file=k8s/secret.env \
     --dry-run=client -o yaml | kubectl apply -f -
   ```
4. **Redémarrer progressivement le backend Spring Boot** pour recharger la variable d'environnement depuis le nouveau Secret :
   ```bash
   kubectl rollout restart deployment/smartcampus
   kubectl rollout status deployment/smartcampus
   ```
5. **Vérifier le bon fonctionnement** (pods `Running` / `Ready`, absence d'erreur d'authentification dans `kubectl logs deployment/smartcampus --tail=50`, vérification de santé `/actuator/health`).
6. **Révoquer l'ancien mot de passe** partout où il aurait été réutilisé (notamment `.env` local Docker Compose si identique) et purger/nettoyer les fichiers temporaires non nécessaires.

> **Rappel en cas de fuite dans l'historique Git :** supprimer un secret dans un nouveau commit empêche son exposition future dans la branche courante, mais l'ancienne valeur reste lisible dans l'historique Git tant qu'il n'est pas réécrit. **Toute valeur ayant été committée doit être considérée comme définitivement compromise et faire l'objet d'une rotation dès le déploiement sur un cluster.**

---

## 8. Intégration avec Jenkins Credentials et Livraison Continue (`SC-47`, `SC-49`)

La phase de livraison continue (CD) du backend sur `smartcampus-test` est implémentée dans le job déclaratif séparé **`SmartCampus-CD`** ([`infra/cd/Jenkinsfile.cd`](../../infra/cd/Jenkinsfile.cd)) et détaillée dans [`docs/ci/cd-pipeline.md`](../ci/cd-pipeline.md) :

- **Moindre privilège** : le déploiement CD utilise un `kubeconfig` dédié au ServiceAccount `smartcampus-cd-deployer` ([`infra/cd/rbac-smartcampus-cd.yaml`](../../infra/cd/rbac-smartcampus-cd.yaml)) stocké dans Jenkins Credentials (`smartcampus-k8s-cd-kubeconfig`), sans aucun accès `cluster-admin` et sans jamais recréer ni modifier `smartcampus-db-secret`, `smartcampus-config`, `postgres` ni le PVC `postgres-data`.
- **Retour arrière (`SC-49`)** : [`backend/scripts/cd-rollback-backend.ps1`](../../backend/scripts/cd-rollback-backend.ps1) restaure uniquement l'image applicative précédente vérifiée après contrôle de compatibilité Flyway (et bloque le rollback automatique si le schéma a évolué).

Pour le provisionnement initial hors CD (création du Secret PostgreSQL), le Secret Kubernetes doit être injecté exclusivement depuis le coffre **Jenkins Credentials**, jamais depuis le dépôt Git.

### Option recommandée — Credential de type *Secret file* (`smartcampus-k8s-secret-env`)

1. Dans Jenkins : **Manage Jenkins → Credentials → Add Credentials** :
   - Kind : **Secret file**
   - ID : `smartcampus-k8s-secret-env`
   - File : un fichier contenant uniquement `SPRING_DATASOURCE_PASSWORD=<valeur>`
2. Dans le `Jenkinsfile`, consommer ce fichier directement avec `--from-env-file` sans jamais afficher son contenu :

```groovy
stage('Deploy to Kubernetes') {
    steps {
        withCredentials([
            file(credentialsId: 'smartcampus-k8s-secret-env', variable: 'K8S_SECRET_ENV'),
            file(credentialsId: 'smartcampus-kubeconfig', variable: 'KUBECONFIG')
        ]) {
            sh '''
                set +x
                kubectl create secret generic smartcampus-db-secret \
                  --from-env-file="$K8S_SECRET_ENV" \
                  --dry-run=client -o yaml | kubectl apply -f -
                kubectl apply -f k8s/configmap.yaml
                kubectl apply -f k8s/postgres.yaml
                kubectl rollout status deployment/postgres --timeout=120s
                kubectl apply -f k8s/deployment.yaml
                kubectl apply -f k8s/service.yaml
                kubectl rollout status deployment/smartcampus --timeout=180s
            '''
        }
    }
}
```

### Variante — Credential de type *Secret text* (`smartcampus-db-password`)

Si le mot de passe est stocké en *Secret text* dans Jenkins, ne pas le passer avec `--from-literal`. L'écrire dans un fichier temporaire restreint (`umask 077`) puis supprimer systématiquement ce fichier dans un `trap` (Linux) ou bloc `try / finally` (PowerShell) :

```groovy
withCredentials([string(credentialsId: 'smartcampus-db-password', variable: 'DB_PASSWORD')]) {
    sh '''
        set +x
        umask 077
        TMP_ENV=$(mktemp)
        trap 'rm -f "$TMP_ENV"' EXIT
        printf 'SPRING_DATASOURCE_PASSWORD=%s\n' "$DB_PASSWORD" > "$TMP_ENV"
        kubectl create secret generic smartcampus-db-secret \
          --from-env-file="$TMP_ENV" \
          --dry-run=client -o yaml | kubectl apply -f -
    '''
}
```

### Bonnes pratiques CI/CD associées

- Toujours désactiver la trace des commandes (`set +x` sur Linux, `@echo off` sur Windows) autour des opérations sur secrets.
- Ne jamais archiver (`archiveArtifacts`) de fichier `.env`, `secret.yaml` ou `kubeconfig`.
- Séparer les credentials par environnement (développement, recette, production).

---

## 9. Sondes de santé (`SC-48`) et ressources CPU/mémoire

### Sondes Actuator et séparation liveness / readiness

Le backend expose exclusivement `GET`/`HEAD` sur `/actuator/health`, `/actuator/health/liveness` et `/actuator/health/readiness` sans authentification et sans aucun détail sensible (`show-details=never`, `show-components=never`, `denyAll()` maintenu sur le reste de `/actuator/**`) :

| Sonde | Workload | Mécanisme / Endpoint | Paramètres | Rôle |
| --- | --- | --- | --- | --- |
| `startupProbe` | `smartcampus` | `HTTP GET /actuator/health/liveness` (`port: http` / `8080`) | `initialDelaySeconds: 10`, `periodSeconds: 5`, `timeoutSeconds: 3`, `failureThreshold: 24` (fenêtre max 130 s) | Laisse le temps au démarrage JVM + migrations Flyway V1–V10 (y compris sérialisation entre 3 réplicas) avant d'activer `livenessProbe` et `readinessProbe`. |
| `readinessProbe` | `smartcampus` | `HTTP GET /actuator/health/readiness` (`port: http` / `8080`) | `periodSeconds: 5`, `timeoutSeconds: 3`, `failureThreshold: 3` | Vérifie `readinessState` **et** la connectivité PostgreSQL (`db`). Retire le pod du Service (`503 DOWN`) en cas de perte PostgreSQL sans redémarrer le conteneur. |
| `livenessProbe` | `smartcampus` | `HTTP GET /actuator/health/liveness` (`port: http` / `8080`) | `periodSeconds: 10`, `timeoutSeconds: 3`, `failureThreshold: 3` | Vérifie uniquement `livenessState` (processus JVM), indépendamment de PostgreSQL, afin d'éviter un redémarrage en cascade lors d'une coupure base. |
| `startup` / `readiness` / `liveness` | `postgres` | `pg_isready -h 127.0.0.1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"` | `startup`: `5s / 5s × 12` ; `readiness`: `5s × 3` ; `liveness`: `10s × 3` | Vérifie la disponibilité TCP réelle de PostgreSQL 17 avec les identifiants du pod. |

Cohérence des ports : Service `smartcampus` (`port: 80` → `targetPort: 8080`) ↔ Conteneur `smartcampus` (`name: http`, `containerPort: 8080`) ↔ Sondes (`port: http`). Service `postgres` (`port: 5432` → `targetPort: 5432`).

### Dimensionnement des ressources

| Workload | Réplicas | `requests` (CPU / Mémoire) | `limits` (CPU / Mémoire) | Justification |
| --- | :---: | --- | --- | --- |
| `smartcampus` | 3 | `200m` / `384Mi` | `1000m` / `768Mi` | Total de `600m` CPU / `1152Mi` RAM en requêtes : planifiable sur un cluster local (Docker Desktop, Minikube, Kind) tout en laissant suffisamment de marge JVM/Flyway/BCrypt sous `768Mi` sans OOMKill. |
| `postgres` | 1 | `100m` / `256Mi` | `500m` / `512Mi` | Suffisant pour PostgreSQL 17 avec index GiST et connexions des 3 réplicas, sans saturer la mémoire locale (`total cluster requests = 700m CPU / 1408Mi RAM`). |

---

## 10. Validations réalisées vs contrôles statiques et diagnostic

| Type de contrôle | Périmètre vérifié | Preuve / Statut |
| --- | --- | --- |
| **Contrôles statiques** | Syntaxe YAML et validation schéma API Kubernetes des manifests backend, frontend, ConfigMap et PostgreSQL | À valider après ajout du frontend |
| **Validation réelle en cluster local isolé** | Namespace jetable dédié sur Docker Desktop Kubernetes (`v1.36.1`), images backend + frontend, Secret temporaire : démarrage PostgreSQL et PVC `Bound`, 3 réplicas backend avec Flyway V1–V10, frontend Next.js Ready, accès au site via `port-forward`, proxy `/api/*` vers `Service/smartcampus`, persistance PostgreSQL | Le parcours frontend ajouté doit encore être exécuté en réel |
| **Reste à valider** | Ingress/accès frontal permanent (`SC-137`), intégration de build frontend au job CI/CD Jenkins (`SC-47`) et cluster distant | Non encore réalisés |

### Diagnostic rapide des erreurs fréquentes

- **Pod `smartcampus` en `CrashLoopBackOff` avec erreur Flyway `Found non-empty schema`** : le PVC `postgres-data` contient déjà des tables sans `flyway_schema_history`. Ne jamais supprimer le PVC : consulter [`backend/demo/docs/database-migrations.md`](../../backend/demo/docs/database-migrations.md) pour la sauvegarde et l'adoption.
- **Pod `smartcampus` `0/1 Ready` (`Running`)** : `liveness` est UP mais `readiness` retourne `503` (PostgreSQL indisponible ou mot de passe incohérent avec `smartcampus-db-secret`). Vérifier `kubectl describe pod` et `kubectl logs deployment/smartcampus` sans afficher de secret.
- **`ImagePullBackOff` sur le backend ou le frontend** : construire les images avec le même SHA Git ; pour le frontend, passer obligatoirement `--build-arg SMARTCAMPUS_API_INTERNAL_URL=http://smartcampus:80`. Les charger dans le cluster cible (`minikube image load ...` ou `kind load docker-image ...` ; directement partagées sous Docker Desktop Kubernetes), puis vérifier les références d'image et les rollouts. Voir [`docs/docker/README.md`](../docker/README.md).
