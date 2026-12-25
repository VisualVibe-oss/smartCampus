# Déploiement Kubernetes SmartCampus — Gestion sécurisée des ConfigMaps et Secrets

Ce guide documente la séparation entre la configuration non sensible (`ConfigMap`) et les identifiants sensibles (`Secret`) pour le déploiement Kubernetes de SmartCampus (tickets Jira `SC-46`, `SC-135`, `SC-160`).

---

## 1. Architecture de configuration et principes de sécurité

| Ressource Kubernetes | Nom | Contenu | Suivi dans Git |
| --- | --- | --- | --- |
| `ConfigMap` | `smartcampus-config` | `SPRING_APPLICATION_NAME`, `SERVER_PORT`, `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` | Oui (`k8s/configmap.yaml`) |
| `Secret` (`Opaque`) | `smartcampus-db-secret` | `SPRING_DATASOURCE_PASSWORD` | **Non** (créé hors Git) |

Les deux workloads consomment exactement le même `Secret` (`smartcampus-db-secret`) et la même clé (`SPRING_DATASOURCE_PASSWORD`) :

- **PostgreSQL** (`k8s/postgres.yaml`) :
  - `POSTGRES_USER` ← `ConfigMap` `smartcampus-config` / clé `SPRING_DATASOURCE_USERNAME`
  - `POSTGRES_PASSWORD` ← `Secret` `smartcampus-db-secret` / clé `SPRING_DATASOURCE_PASSWORD`
- **Backend Spring Boot** (`k8s/deployment.yaml`) :
  - `envFrom` ← `ConfigMap` `smartcampus-config` + `Secret` `smartcampus-db-secret` (injecte `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `SPRING_APPLICATION_NAME`, `SERVER_PORT`).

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
- L'image applicative `smartcampus:1.0` construite et accessible par le cluster (conformément à `k8s/deployment.yaml`).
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
4. **Déployer l'API SmartCampus et son Service** :
   ```bash
   kubectl apply -f k8s/deployment.yaml
   kubectl apply -f k8s/service.yaml
   kubectl rollout status deployment/smartcampus
   ```

> Une fois le Secret `smartcampus-db-secret` créé dans le cluster, `kubectl apply -f k8s/` peut également être exécuté : le répertoire `k8s/` ne contient que les manifestes non sensibles (`configmap.yaml`, `postgres.yaml`, `deployment.yaml`, `service.yaml`). Les fichiers d'exemple dans `docs/k8s/` ne sont jamais appliqués par cette commande.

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

## 8. Intégration future avec Jenkins Credentials

Pour le futur pipeline CD Jenkins (Sprint 7 / `SC-47`), le Secret Kubernetes doit être injecté exclusivement depuis le coffre **Jenkins Credentials**, jamais depuis le dépôt Git.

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
