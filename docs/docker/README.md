# Industrialisation Docker du backend SmartCampus (`SC-133`)

Ce guide documente la construction autonome multi-stage, le durcissement de l'image runtime, le contexte Docker filtré, la stratégie de versionnement, l'exécution Docker Compose et la compatibilité Kubernetes du backend Spring Boot SmartCampus (Java 21, Spring Boot 4.1.1, PostgreSQL 17, Flyway V1–V10).

---

## 1. Architecture du multi-stage build

Le fichier [`backend/Dockerfile`](../../backend/Dockerfile) sépare strictement la compilation et l'exécution en deux stages BuildKit (`# syntax=docker/dockerfile:1`) :

| Stage | Image de base | Rôle | Contenu embarqué dans l'image finale |
| --- | --- | --- | --- |
| `builder` | `eclipse-temurin:21-jdk-noble` (JDK 21 LTS) | Normalise les fins de ligne et permissions Linux de `./mvnw`, précharge les dépendances Maven via cache BuildKit (`--mount=type=cache,id=smartcampus-m2,target=/root/.m2`), copie `backend/demo/src`, exécute `./mvnw -B clean verify` (compilation Java 21 + suite complète des **232 tests H2**) et produit le JAR exécutable. | **Aucun** (stage jeté) |
| `runtime` | `eclipse-temurin:21-jre-alpine` (JRE 21 LTS) | Crée le groupe/utilisateur système déterministe `smartcampus` (`10001:10001`, shell `/sbin/nologin`), copie uniquement `/app/app.jar` en lecture seule (`root:10001`, `0440`), expose le port `8080`, déclare le `HEALTHCHECK` Actuator et lance la JVM en format `exec`. | JRE 21 Alpine + `/app/app.jar` uniquement |

### Principes clés

- **Build 100 % autonome depuis un clone propre** : aucune dépendance à un JAR précompilé sur le poste développeur (`backend/demo/target` est exclu du contexte Docker).
- **Séparation des tests** :
  - Les tests unitaires et d'intégration H2 (`maven-surefire-plugin`) s'exécutent pendant le stage `builder`.
  - Les tests d'intégration PostgreSQL 17 (`-Ppostgres-it`, Testcontainers) s'exécutent **séparément sur l'hôte ou en CI**, sans jamais monter le socket Docker (`/var/run/docker.sock`) dans le build d'image.
- **Zéro paquet système supplémentaire** : le stage `runtime` n'installe aucun paquet OS additionnel (`apk add` inutile) ; l'outil natif BusyBox `wget` présent dans `eclipse-temurin:21-jre-alpine` exécute le `HEALTHCHECK` HTTP sur `/actuator/health/readiness`.
- **Contexte Docker strict en liste blanche** : [`backend/Dockerfile.dockerignore`](../../backend/Dockerfile.dockerignore) (détecté automatiquement par BuildKit avec `-f backend/Dockerfile .`) n'envoie au moteur Docker que `backend/demo/pom.xml`, `backend/demo/mvnw`, `backend/demo/.mvn/wrapper/maven-wrapper.properties` et `backend/demo/src/**`. `.git`, `.idea`, `target`, `.env*`, clés privées (`*.pem`, `*.key`, `*.p12`, `*.jks`), secrets Kubernetes, états/variables Terraform, logs et dumps PostgreSQL sont systématiquement exclus (et également protégés dans [`.dockerignore`](../../.dockerignore) à la racine).

---

## 2. Prérequis

- **Docker Desktop** (ou Docker Engine avec BuildKit / Buildx activé).
- **PowerShell 5.1+** (Windows) ou shell POSIX (Linux/macOS).
- Accès réseau lors du premier build (ou après invalidation du cache Maven) pour télécharger les images de base Eclipse Temurin 21, la distribution Maven Wrapper et les dépendances Maven Central.
- Pour la suite PostgreSQL 17 sur l'hôte (`-Ppostgres-it`) : **JDK 21** + Docker Desktop actif.

---

## 3. Stratégie de versionnement des images

- **Proscrire `latest`** et **ne pas réutiliser** un tag fixe (comme `1.0`) pour de nouvelles livraisons.
- Utiliser un tag immuable basé sur le **SHA court Git** : `smartcampus-backend:sha-<short-sha>` (ex. `smartcampus-backend:sha-7498e0b`).
- Renseigner les arguments OCI (`VCS_REF`, `BUILD_DATE`, `IMAGE_VERSION`) lors de chaque build afin d'assurer la traçabilité complète dans `docker image inspect`.
- En développement local via `compose.yaml`, les variables `SMARTCAMPUS_IMAGE_NAME` (défaut `smartcampus-backend`) et `SMARTCAMPUS_IMAGE_TAG` (défaut `local`) permettent de cibler un tag dédié sans écraser d'éventuelles images locales historiques.

---

## 4. Commandes de construction (PowerShell)

Toutes les commandes ci-dessous s'exécutent depuis la **racine du dépôt** (`smartCampus`).

### Construction versionnée par SHA Git (recommandée)

```powershell
$env:DOCKER_BUILDKIT = '1'
$gitSha = (git rev-parse --short HEAD)
$buildDate = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
$imageTag = "sha-$gitSha"
$fullImage = "smartcampus-backend:$imageTag"

docker build `
  -f backend/Dockerfile `
  --build-arg "VCS_REF=$gitSha" `
  --build-arg "BUILD_DATE=$buildDate" `
  --build-arg "IMAGE_VERSION=$fullImage" `
  -t $fullImage `
  .
```

### Construction complète sans cache (vérification de reproductibilité)

```powershell
$env:DOCKER_BUILDKIT = '1'
$gitSha = (git rev-parse --short HEAD)
$buildDate = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')

docker build --no-cache `
  -f backend/Dockerfile `
  --build-arg "VCS_REF=$gitSha" `
  --build-arg "BUILD_DATE=$buildDate" `
  --build-arg "IMAGE_VERSION=sha-$gitSha" `
  -t "smartcampus-backend:sha-$gitSha" `
  .
```

### Construction via Docker Compose

```powershell
$env:DOCKER_BUILDKIT = '1'
$env:VCS_REF = (git rev-parse --short HEAD)
$env:BUILD_DATE = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
$env:SMARTCAMPUS_IMAGE_TAG = "sha-$($env:VCS_REF)"

docker compose build
```

---

## 5. Variables d'environnement

Copier [`.env.example`](../../.env.example) vers `.env` (ignoré par Git et Docker) puis renseigner un mot de passe robuste :

```powershell
Copy-Item .env.example .env
```

| Variable | Défaut | Rôle |
| --- | --- | --- |
| `POSTGRES_DB` | `smartcampus` | Nom de la base PostgreSQL 17 |
| `POSTGRES_USER` | `smartcampus` | Utilisateur applicatif PostgreSQL 17 |
| `POSTGRES_PASSWORD` | *(aucun — obligatoire)* | Mot de passe PostgreSQL externalisé (jamais codé en dur ni dans l'image) |
| `HOST_PORT` | `8080` | Port hôte mappé vers le port conteneur `8080` |
| `SMARTCAMPUS_IMAGE_NAME` | `smartcampus-backend` | Nom du dépôt d'image local |
| `SMARTCAMPUS_IMAGE_TAG` | `local` | Tag d'image (en livraison : `sha-<short-git-sha>`) |
| `SPRING_PROFILES_ACTIVE` | `postgres` | Profil Spring actif (`postgres` = Flyway V1–V10 + Hibernate `validate`, sans données `demo` ni JWT). Pour charger volontairement le seed local : `postgres,demo`. |

> **Sécurité** : ne jamais embarquer de fichier `.env`, de mot de passe ou de clé privée RSA dans l'image. Les clés JWT RS256, si le mode JWT est activé, doivent être injectées exclusivement au runtime via variables d'environnement ou montage de Secret en lecture seule.

---

## 6. Commandes de démarrage et d'exploitation (PowerShell)

### Démarrage standard (profil `postgres`)

```powershell
docker compose config --quiet
docker compose up -d --build
docker compose ps
docker compose logs -f api
```

### Vérification des endpoints de santé

```powershell
Invoke-RestMethod http://localhost:8080/actuator/health
Invoke-RestMethod http://localhost:8080/actuator/health/liveness
Invoke-RestMethod http://localhost:8080/actuator/health/readiness
```

### Arrêt propre (conservation des données PostgreSQL)

```powershell
docker compose stop api
docker compose down
```

> **Attention** : ne jamais ajouter `-v` sur votre environnement principal si vous souhaitez conserver les données du volume `smartcampus_postgres_data`.

### Exécution dans un projet Compose jetable isolé (pour tests)

```powershell
$env:POSTGRES_PASSWORD = 'TempIsolatedPassword_ChangeMe!'
$env:HOST_PORT = '18087'
$env:SMARTCAMPUS_IMAGE_TAG = "sha-$(git rev-parse --short HEAD)"

docker compose -p smartcampus-test up -d --no-build
# ... tests ...
docker compose -p smartcampus-test down -v
```

---

## 7. Contrôles de sécurité de l'image

L'image finale applique les contrôles suivants :

- **Utilisateur non-root déterministe** : `USER 10001:10001` (`smartcampus:smartcampus`, `/sbin/nologin`). L'usage d'UID/GID numériques permet à Kubernetes (`runAsNonRoot: true`) de valider l'image sans ambiguïté.
- **Permissions minimales** : `/app` en `0550` (`root:smartcampus`) et `/app/app.jar` en `0440` (`root:smartcampus`) ; le processus applicatif ne peut ni écrire dans `/app`, ni altérer son propre JAR.
- **Système de fichiers racine en lecture seule** : validé avec `read_only: true` + `tmpfs: /tmp:rw,noexec,nosuid,size=128m` dans `compose.yaml`, et `readOnlyRootFilesystem: true` + `emptyDir` sur `/tmp` dans `k8s/deployment.yaml`.
- **Capabilities et privilèges** : `cap_drop: [ALL]` et `no-new-privileges:true` dans Compose ; `capabilities.drop: [ALL]`, `allowPrivilegeEscalation: false` et `seccompProfile.type: RuntimeDefault` dans Kubernetes.
- **Surface minimale** : absence de `javac`, de JDK, de Maven/mvnw, de sources `.java`, de `/workspace`, de secrets et de paquets OS ajoutés.
- **Gestion propre de `SIGTERM`** : `ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-XX:+ExitOnOutOfMemoryError", "-Djava.io.tmpdir=/tmp", "-jar", "/app/app.jar"]` lance directement `java` en PID 1.

### Contrôle automatisé reproductible

Exécuter le script de vérification dédié après chaque build :

```powershell
.\backend\scripts\verify-docker-image.ps1 -Image "smartcampus-backend:sha-$(git rev-parse --short HEAD)"
```

---

## 8. Healthchecks

| Couche | Mécanisme | Endpoint / Commande | Paramètres |
| --- | --- | --- | --- |
| `backend/Dockerfile` (`HEALTHCHECK`) | `wget` BusyBox (format exec) | `http://127.0.0.1:8080/actuator/health/readiness` | `interval=15s`, `timeout=5s`, `start-period=45s`, `retries=5` |
| `compose.yaml` (`api`) | `wget` BusyBox (format exec) | `http://127.0.0.1:8080/actuator/health/readiness` | `interval=10s`, `timeout=5s`, `start_period=45s`, `retries=6` |
| `compose.yaml` (`postgres`) | `pg_isready` | `pg_isready -h 127.0.0.1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"` | `interval=5s`, `timeout=5s`, `start_period=10s`, `retries=10` |
| `k8s/deployment.yaml` | Sondes HTTP natives | `startup` + `liveness` sur `/actuator/health/liveness`, `readiness` sur `/actuator/health/readiness` | Sans dépendre d'un binaire dans le conteneur |

---

## 9. Compatibilité Kubernetes

Le manifeste [`k8s/deployment.yaml`](../../k8s/deployment.yaml) est aligné avec le standard Kubernetes **Pod Security `restricted`** (validé sans avertissement) :

- `pod.spec.securityContext` : `runAsNonRoot: true`, `runAsUser: 10001`, `runAsGroup: 10001`, `fsGroup: 10001`, `seccompProfile.type: RuntimeDefault`.
- `container.securityContext` : `allowPrivilegeEscalation: false`, `readOnlyRootFilesystem: true`, `capabilities.drop: [ALL]`.
- Montage `emptyDir` (`sizeLimit: 128Mi`) sur `/tmp` pour les fichiers temporaires JVM/Tomcat (`-Djava.io.tmpdir=/tmp`).
- Voir [`docs/k8s/README.md`](../k8s/README.md) pour la procédure complète de déploiement et de mise à jour d'image par SHA Git.

---

## 10. Protection des anciennes bases PostgreSQL

- `compose.yaml` conserve le nom de volume `postgres_data` (nom complet `smartcampus_postgres_data` pour le projet `smartcampus`) et ne monte plus `docs/schema.sql`.
- **Ne jamais exécuter** `docker compose down -v`, `docker volume rm smartcampus_postgres_data` ou `docker system prune --volumes` sur un poste contenant des données à préserver.
- Avant de démarrer le backend avec Flyway (`SPRING_PROFILES_ACTIVE=postgres`) sur un volume PostgreSQL antérieur à Flyway, **toujours effectuer une sauvegarde `pg_dump` et exécuter la procédure d'adoption** documentée dans [`backend/demo/docs/database-migrations.md`](../../backend/demo/docs/database-migrations.md).

---

## 11. Dépannage

| Symptôme | Cause probable | Résolution |
| --- | --- | --- |
| Échec du build `dependency:go-offline` ou `mvnw` | Absence d'accès réseau ou proxy Maven Central | Vérifier la connectivité Internet de Docker Desktop ; réessayer sans modifier le Dockerfile. |
| `compose up` échoue sur `POSTGRES_PASSWORD` | `.env` absent ou `POSTGRES_PASSWORD` vide | Copier `.env.example` vers `.env` et définir `POSTGRES_PASSWORD`. |
| Conteneur `api` `unhealthy` (`503` sur `/readiness`) | PostgreSQL indisponible, mauvais mot de passe ou erreur Flyway | Consulter `docker compose logs --tail 100 api` (sans afficher de secrets). |
| `Found non-empty schema` au démarrage | Base PostgreSQL existante sans table `flyway_schema_history` | Ne pas supprimer le volume ; suivre [`backend/demo/docs/database-migrations.md`](../../backend/demo/docs/database-migrations.md). |
| `Read-only file system` dans un profil H2 local | Le profil `postgres` a été désactivé et H2 tente d'écrire `./data/smartcampus` dans `/app` | Utiliser le profil `postgres` (par défaut) en conteneur ; pour H2 local, exécuter `.\mvnw.cmd spring-boot:run` sur l'hôte. |
| `ImagePullBackOff` dans Kubernetes | Image `smartcampus-backend:sha-<SHA>` absente du cluster local | Construire l'image et la charger (`minikube image load ...` ou `kind load docker-image ...`), puis mettre à jour l'image du déploiement (`kubectl set image`). |
