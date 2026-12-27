import React from "react";
import Link from "next/link";
import { Compass } from "lucide-react";
import { BrandLogo } from "@/components/BrandLogo";

export default function NotFoundPage() {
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
      <section className="card card-pad state-box" style={{ width: "100%", maxWidth: 480 }}>
        <div className="state-icon" aria-hidden="true">
          <Compass size={26} />
        </div>
        <span className="badge badge-cancelled">
          <span className="badge-dot" aria-hidden="true" />
          <span>404 · Page introuvable</span>
        </span>
        <h1 style={{ fontSize: 24, fontWeight: 800 }}>Cette page n&apos;existe pas</h1>
        <p style={{ fontSize: 14.5, color: "var(--sc-text-secondary)" }}>
          Le lien suivi est invalide ou a été déplacé. Reviens vers ton tableau de bord ou vers la
          page de connexion.
        </p>
        <div style={{ display: "flex", gap: 10, flexWrap: "wrap", justifyContent: "center" }}>
          <Link href="/" className="btn btn-primary">
            Aller à l&apos;accueil
          </Link>
          <Link href="/login" className="btn btn-secondary">
            Connexion
          </Link>
        </div>
      </section>
    </div>
  );
}
