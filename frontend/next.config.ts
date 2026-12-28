import type { NextConfig } from "next";

/**
 * Résout une origine serveur fixe et contrôlée pour la réécriture même-origine
 * `/api/:path*` → `<origine>/api/:path*`.
 * Strictement limitée aux schémas http/https sans chemin arbitraire (aucun proxy ouvert).
 */
function resolveInternalApiOrigin(): string | null {
  const raw = process.env.SMARTCAMPUS_API_INTERNAL_URL?.trim();
  if (!raw) {
    return null;
  }
  let parsed: URL;
  try {
    parsed = new URL(raw);
  } catch {
    throw new Error(
      "SMARTCAMPUS_API_INTERNAL_URL invalide : fournissez une origine http:// ou https:// (ex. http://127.0.0.1:8080)."
    );
  }
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw new Error("SMARTCAMPUS_API_INTERNAL_URL doit utiliser le protocole http:// ou https://.");
  }
  if (parsed.pathname !== "/" || parsed.search || parsed.hash) {
    throw new Error(
      "SMARTCAMPUS_API_INTERNAL_URL ne doit contenir que l'origine (schéma, hôte et port), sans chemin ni paramètre."
    );
  }
  return parsed.origin;
}

const internalApiOrigin = resolveInternalApiOrigin();

const nextConfig: NextConfig = {
  // Le serveur autonome est reserve a l'image Docker. npm start reste utilisable en local.
  ...(process.env.SMARTCAMPUS_STANDALONE === "1" ? { output: "standalone" as const } : {}),
  distDir: process.env.NEXT_DIST_DIR || ".next",
  reactStrictMode: true,
  poweredByHeader: false,
  images: {
    unoptimized: true,
  },
  async rewrites() {
    if (!internalApiOrigin) {
      return [];
    }
    return [
      {
        source: "/api/:path*",
        destination: `${internalApiOrigin}/api/:path*`,
      },
    ];
  },
};

export default nextConfig;
