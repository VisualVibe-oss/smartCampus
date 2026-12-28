# syntax=docker/dockerfile:1

# ==============================================================================
# SmartCampus Frontend (Next.js 15 / Node 24) — build multi-stage durci
#
# Le rewrite serveur /api/:path* de next.config.ts est resolu AU BUILD via
# SMARTCAMPUS_API_INTERNAL_URL : il doit pointer vers l'origine du Service
# Kubernetes du backend (http://smartcampus:80), sans chemin ni registre distant.
# Le navigateur appelle uniquement /api/... en meme-origine du frontend.
# ==============================================================================

ARG NODE_IMAGE=node:24-bookworm-slim

FROM ${NODE_IMAGE} AS deps
WORKDIR /app
ENV NEXT_TELEMETRY_DISABLED=1
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund

# ==============================================================================
# Stage 2 — Verification reelle (lint, typecheck, tests Vitest) et build Next.js
# ==============================================================================
FROM ${NODE_IMAGE} AS builder
WORKDIR /app
ENV NEXT_TELEMETRY_DISABLED=1
ARG SMARTCAMPUS_API_INTERNAL_URL=http://smartcampus:80
ENV SMARTCAMPUS_API_INTERNAL_URL=${SMARTCAMPUS_API_INTERNAL_URL}
ENV NEXT_PUBLIC_API_BASE_URL=""
ENV NEXT_PUBLIC_AUTH_MODE=opaque

COPY --from=deps /app/node_modules ./node_modules
COPY frontend/package.json frontend/package-lock.json ./
COPY frontend/next.config.ts frontend/tsconfig.json frontend/next-env.d.ts \
     frontend/eslint.config.mjs frontend/vitest.config.ts ./
COPY frontend/src ./src
COPY frontend/public ./public

RUN npm run lint \
    && npm run typecheck \
    && npm test \
    && npm run build

# ==============================================================================
# Stage 3 — Runtime non-root (UID/GID 10001), dependances de production seules
# ==============================================================================
FROM ${NODE_IMAGE} AS runtime

ARG APP_UID=10001
ARG APP_GID=10001
ARG VCS_REF=unknown
ARG BUILD_DATE=unknown
ARG IMAGE_VERSION=dev

LABEL org.opencontainers.image.title="SmartCampus Frontend" \
      org.opencontainers.image.description="Interface Next.js SmartCampus (rewrite same-origin /api vers le backend Kubernetes)" \
      org.opencontainers.image.source="https://github.com/VisualVibe-oss/smartCampus" \
      org.opencontainers.image.revision="${VCS_REF}" \
      org.opencontainers.image.created="${BUILD_DATE}" \
      org.opencontainers.image.version="${IMAGE_VERSION}" \
      org.opencontainers.image.vendor="VisualVibe-oss" \
      org.opencontainers.image.base.name="docker.io/library/node:24-bookworm-slim"

ENV NODE_ENV=production \
    NEXT_TELEMETRY_DISABLED=1 \
    HOSTNAME=0.0.0.0 \
    PORT=3000

RUN groupadd --gid "${APP_GID}" smartcampus \
    && useradd --uid "${APP_UID}" --gid "${APP_GID}" --home-dir /app --shell /usr/sbin/nologin smartcampus \
    && mkdir -p /app \
    && chown root:smartcampus /app \
    && chmod 0550 /app

WORKDIR /app
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --omit=dev --no-audit --no-fund \
    && npm cache clean --force

COPY --from=builder --chown=root:10001 --chmod=0440 /app/.next ./.next
COPY --from=builder --chown=root:10001 --chmod=0440 /app/public ./public

USER 10001:10001

EXPOSE 3000

HEALTHCHECK --interval=15s --timeout=5s --start-period=30s --retries=5 \
    CMD ["node", "-e", "fetch('http://127.0.0.1:3000/').then(r => process.exit(r.ok ? 0 : 1)).catch(() => process.exit(1))"]

# next start (PID 1) recoit directement SIGTERM pour un arret propre
ENTRYPOINT ["node", "node_modules/next/dist/bin/next", "start", "--hostname", "0.0.0.0", "--port", "3000"]
