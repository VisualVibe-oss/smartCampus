# Frontend SmartCampus (Next.js)
FROM node:22-alpine AS deps
WORKDIR /app
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci

FROM node:22-alpine AS builder
WORKDIR /app
COPY --from=deps /app/node_modules ./node_modules
COPY frontend/ .
# Variables publiques bakees au build (valeurs par defaut du projet)
ARG NEXT_PUBLIC_AUTH_MODE=opaque
ARG NEXT_PUBLIC_DEMO_MODE=false
ARG NEXT_PUBLIC_API_BASE_URL=
ENV NEXT_PUBLIC_AUTH_MODE=$NEXT_PUBLIC_AUTH_MODE
ENV NEXT_PUBLIC_DEMO_MODE=$NEXT_PUBLIC_DEMO_MODE
ENV NEXT_PUBLIC_API_BASE_URL=$NEXT_PUBLIC_API_BASE_URL
# URL interne utilisee par next.config.ts pour generer les rewrites /api/* au build
ARG SMARTCAMPUS_API_INTERNAL_URL=http://api:8080
ENV SMARTCAMPUS_API_INTERNAL_URL=$SMARTCAMPUS_API_INTERNAL_URL
# Distinct du volume dev .next pour eviter les conflits de permissions
ENV NEXT_DIST_DIR=.next-build
ENV SMARTCAMPUS_STANDALONE=1
RUN npm run build

FROM node:22-alpine AS runner
WORKDIR /app
ENV NODE_ENV=production
ENV NEXT_TELEMETRY_DISABLED=1
ENV HOSTNAME=0.0.0.0
ENV PORT=3000
# Le serveur autonome demarre directement avec Node. Pas de gestionnaire de paquets en production.
RUN rm -rf /usr/local/lib/node_modules/npm /usr/local/lib/node_modules/corepack /opt/yarn-* \
    && rm -f /usr/local/bin/npm /usr/local/bin/npx /usr/local/bin/corepack /usr/local/bin/yarn /usr/local/bin/yarnpkg
COPY --from=builder --chown=node:node /app/.next-build/standalone ./
COPY --from=builder --chown=node:node /app/.next-build/static ./.next-build/static
COPY --from=builder --chown=node:node /app/public ./public
USER node
EXPOSE 3000
CMD ["node", "server.js"]
