"use client";

import React from "react";
import Link from "next/link";
import { BrandLogo } from "@/components/BrandLogo";
import { ErrorState } from "@/components/StateView";

export default function GlobalError({
  reset,
}: {
  error: Error & { digest?: string };
  reset: () => void;
}) {
  return (
    <div
      style={{
        minHeight: "100vh",
        display: "flex",
        flexDirection: "column",
        alignItems: "center",
        justifyContent: "center",
        padding: 24,
        gap: 20,
        backgroundColor: "var(--sc-bg)",
      }}
    >
      <BrandLogo />
      <div style={{ width: "100%", maxWidth: 520 }}>
        <ErrorState
          title="Un incident inattendu s'est produit"
          description="L'affichage de cette vue a été interrompu. Tu peux relancer le chargement ou revenir à l'accueil."
          onRetry={reset}
          retryLabel="Recharger la page"
        />
      </div>
      <Link href="/" className="text-link">
        Retourner à l&apos;accueil
      </Link>
    </div>
  );
}
