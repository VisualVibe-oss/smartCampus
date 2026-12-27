export type AppMode = "api" | "demo";
export type AuthProtocolMode = "opaque" | "jwt";

/**
 * Le mode démonstration exige une activation explicite (NEXT_PUBLIC_DEMO_MODE=true)
 * ET n'est jamais disponible en build de production (process.env.NODE_ENV === "production").
 * En dehors de cette activation explicite, l'application fonctionne en mode API réel.
 */
export const IS_DEMO_MODE: boolean =
  process.env.NODE_ENV !== "production" && process.env.NEXT_PUBLIC_DEMO_MODE === "true";

export const APP_MODE: AppMode = IS_DEMO_MODE ? "demo" : "api";

/**
 * Mode d'authentification aligné sur la propriété Spring Boot `smartcampus.security.jwt.enabled` :
 * - "opaque" (par défaut sur f8520ee) : Bearer opaque en mémoire uniquement, sans /csrf ni /refresh.
 * - "jwt" : JWT d'accès en mémoire + cookie HttpOnly de Refresh Token + CSRF Double Submit Cookie.
 */
export const AUTH_PROTOCOL_MODE: AuthProtocolMode =
  process.env.NEXT_PUBLIC_AUTH_MODE?.trim().toLowerCase() === "jwt" ? "jwt" : "opaque";

/**
 * Base URL publique optionnelle pour appels CORS directs vers Spring Boot
 * (ex. `http://localhost:8080` lorsque le frontend est ouvert sur `http://localhost:3000`).
 * Laisser vide pour utiliser les appels même-origine `/api/...` (avec réécriture Next.js contrôlée).
 */
export function getApiBaseUrl(): string {
  const raw = process.env.NEXT_PUBLIC_API_BASE_URL?.trim();
  if (!raw) {
    return "";
  }
  return raw.replace(/\/+$/, "");
}

/**
 * Retourne l'horloge de référence :
 * - En mode démo/test, accepte une horloge fixe injectée via NEXT_PUBLIC_DEMO_NOW (ISO 8601).
 * - Sinon, utilise l'horloge courante du navigateur/serveur.
 */
export function getReferenceNow(override?: Date): Date {
  if (override) {
    return new Date(override.getTime());
  }
  if (process.env.NODE_ENV !== "production") {
    const fixedIso = process.env.NEXT_PUBLIC_DEMO_NOW;
    if (fixedIso) {
      const parsed = Date.parse(fixedIso);
      if (!Number.isNaN(parsed)) {
        return new Date(parsed);
      }
    }
  }
  return new Date();
}
