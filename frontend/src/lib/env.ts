/**
 * Le mode démonstration est strictement réservé au développement et aux tests.
 * Next.js remplace statiquement process.env.NODE_ENV par "production" lors du build
 * de production, rendant IS_DEMO_MODE toujours égal à false en production.
 */
export const IS_DEMO_MODE: boolean = process.env.NODE_ENV !== "production";

/**
 * Retourne l'horloge de référence :
 * - En mode démo/test, accepte une horloge fixe injectée via NEXT_PUBLIC_DEMO_NOW
 *   (ISO 8601) afin de garantir des rendus et tests déterministes.
 * - Sinon, utilise l'horloge courante du navigateur/serveur.
 */
export function getReferenceNow(override?: Date): Date {
  if (override) {
    return new Date(override.getTime());
  }
  if (IS_DEMO_MODE) {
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
