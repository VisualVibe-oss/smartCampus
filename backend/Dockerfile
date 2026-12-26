# syntax=docker/dockerfile:1

ARG BUILDER_IMAGE=eclipse-temurin:21-jdk-noble
ARG RUNTIME_IMAGE=eclipse-temurin:21-jre-alpine

# ==============================================================================
# Stage 1 — Compilation et tests unitaires/H2 depuis un clone propre
# ==============================================================================
FROM ${BUILDER_IMAGE} AS builder

WORKDIR /workspace/backend/demo

# 1. Copier uniquement le Maven Wrapper et le POM pour optimiser le cache Docker
COPY backend/demo/mvnw ./mvnw
COPY backend/demo/.mvn ./.mvn
COPY backend/demo/pom.xml ./pom.xml

# Normaliser les fins de ligne LF et garantir les droits d'execution sous Linux
RUN sed -i 's/\r$//' ./mvnw ./.mvn/wrapper/maven-wrapper.properties \
    && chmod 0755 ./mvnw

# Precharger les dependances Maven (couche mise en cache tant que pom.xml ne change pas)
RUN --mount=type=cache,id=smartcampus-m2,target=/root/.m2 \
    ./mvnw -B dependency:go-offline

# 2. Copier les sources applicatives et de test (aucun JAR precompile ni secret)
COPY backend/demo/src ./src

# Compiler, executer la suite de tests unitaires/H2 (Surefire) et produire le JAR Spring Boot.
# Selectionne deterministement un unique JAR Spring Boot executable (contenant BOOT-INF/classes/)
# et echoue explicitement si aucun ou plusieurs JAR executables sont trouves.
# Les tests d'integration PostgreSQL 17 (-Ppostgres-it / Testcontainers) s'executent sur l'hote
# ou en CI separement, sans jamais monter le socket Docker dans le build d'image.
RUN --mount=type=cache,id=smartcampus-m2,target=/root/.m2 \
    ./mvnw -B clean verify \
    && sh -eu -c ' \
        matched=""; \
        count=0; \
        for candidate in target/*.jar; do \
            [ -f "$candidate" ] || continue; \
            case "$candidate" in \
                *-sources.jar|*-javadoc.jar|*-tests.jar|*-plain.jar) continue ;; \
            esac; \
            if jar tf "$candidate" | grep -E "^BOOT-INF/classes/" >/dev/null; then \
                matched="$candidate"; \
                count=$((count + 1)); \
            fi; \
        done; \
        if [ "$count" -ne 1 ]; then \
            echo "ERROR: Expected exactly 1 executable Spring Boot JAR in target/, found $count" >&2; \
            ls -la target/ >&2; \
            exit 1; \
        fi; \
        echo "Selected executable Spring Boot JAR: $matched"; \
        cp "$matched" /workspace/app.jar \
    '

# ==============================================================================
# Stage 2 — Image d'execution minimale, non-root et durcie (JRE 21 uniquement)
# ==============================================================================
FROM ${RUNTIME_IMAGE} AS runtime

ARG APP_UID=10001
ARG APP_GID=10001
ARG VCS_REF=unknown
ARG BUILD_DATE=unknown
ARG IMAGE_VERSION=dev

LABEL org.opencontainers.image.title="SmartCampus Backend API" \
      org.opencontainers.image.description="API REST Spring Boot SmartCampus (Java 21, PostgreSQL 17, Flyway)" \
      org.opencontainers.image.source="https://github.com/VisualVibe-oss/smartCampus" \
      org.opencontainers.image.revision="${VCS_REF}" \
      org.opencontainers.image.created="${BUILD_DATE}" \
      org.opencontainers.image.version="${IMAGE_VERSION}" \
      org.opencontainers.image.vendor="VisualVibe-oss" \
      org.opencontainers.image.base.name="docker.io/library/eclipse-temurin:21-jre-alpine"

# Aucun paquet systeme supplementaire installe : BusyBox wget natif assure le HEALTHCHECK
# sur /actuator/health/readiness, minimisant ainsi la surface d'attaque de l'image runtime.
RUN addgroup -g "${APP_GID}" -S smartcampus \
    && adduser -u "${APP_UID}" -S -G smartcampus -h /app -s /sbin/nologin smartcampus \
    && mkdir -p /app \
    && chown root:smartcampus /app \
    && chmod 0550 /app

WORKDIR /app

# Copier uniquement le JAR executable en lecture seule pour le groupe applicatif
COPY --from=builder --chown=root:10001 --chmod=0440 /workspace/app.jar /app/app.jar

# Execution en utilisateur non-root deterministe (UID/GID numeriques compatibles Kubernetes runAsNonRoot)
USER 10001:10001

EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=5s --start-period=45s --retries=5 \
    CMD ["wget", "-q", "-O", "/dev/null", "-T", "3", "http://127.0.0.1:8080/actuator/health/readiness"]

# Format exec : java est PID 1 et recoit directement SIGTERM pour un arret propre
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-XX:+ExitOnOutOfMemoryError", "-Djava.io.tmpdir=/tmp", "-jar", "/app/app.jar"]
