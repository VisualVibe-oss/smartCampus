import React from "react";
import Link from "next/link";
import { AlertTriangle, Inbox, Info, ShieldAlert } from "lucide-react";

interface EmptyStateProps {
  title: string;
  description: string;
  actionLabel?: string;
  actionHref?: string;
  onAction?: () => void;
}

export function EmptyState({
  title,
  description,
  actionLabel,
  actionHref,
  onAction,
}: EmptyStateProps) {
  return (
    <div className="state-box" role="status">
      <div className="state-icon" aria-hidden="true">
        <Inbox size={24} />
      </div>
      <h2 style={{ fontSize: 18, fontWeight: 700 }}>{title}</h2>
      <p style={{ maxWidth: 420, fontSize: 14, color: "var(--sc-text-secondary)" }}>
        {description}
      </p>
      {actionLabel && actionHref ? (
        <Link href={actionHref} className="btn btn-primary btn-sm" style={{ marginTop: 4 }}>
          {actionLabel}
        </Link>
      ) : actionLabel && onAction ? (
        <button
          type="button"
          className="btn btn-secondary btn-sm"
          style={{ marginTop: 4 }}
          onClick={onAction}
        >
          {actionLabel}
        </button>
      ) : null}
    </div>
  );
}

interface ApiUnavailableStateProps {
  title: string;
  description: string;
  endpointHint: string;
  actionLabel?: string;
  actionHref?: string;
}

export function ApiUnavailableState({
  title,
  description,
  endpointHint,
  actionLabel = "Retour à l'accueil",
  actionHref = "/",
}: ApiUnavailableStateProps) {
  return (
    <section className="card card-pad state-box" role="status" data-testid="api-data-unavailable">
      <div className="state-icon" aria-hidden="true">
        <Info size={24} />
      </div>
      <span className="badge badge-demo">
        <span>Données métier non raccordées</span>
      </span>
      <h2 style={{ fontSize: 19, fontWeight: 700 }}>{title}</h2>
      <p style={{ maxWidth: 500, fontSize: 14, color: "var(--sc-text-secondary)" }}>
        {description}
      </p>
      <p style={{ fontSize: 12.5, color: "var(--sc-text-secondary)" }}>
        Contrat prévu : <code>{endpointHint}</code> — aucune donnée de démonstration n&apos;est
        affichée sous une session réelle.
      </p>
      <Link href={actionHref} className="btn btn-secondary btn-sm" style={{ marginTop: 4 }}>
        {actionLabel}
      </Link>
    </section>
  );
}

interface ErrorStateProps {
  title?: string;
  description: string;
  onRetry?: () => void;
  retryLabel?: string;
}

export function ErrorState({
  title = "Une erreur est survenue",
  description,
  onRetry,
  retryLabel = "Réessayer",
}: ErrorStateProps) {
  return (
    <div className="card card-pad state-box" role="alert">
      <div className="state-icon danger" aria-hidden="true">
        <AlertTriangle size={24} />
      </div>
      <h2 style={{ fontSize: 19, fontWeight: 700 }}>{title}</h2>
      <p style={{ maxWidth: 460, fontSize: 14, color: "var(--sc-text-secondary)" }}>
        {description}
      </p>
      {onRetry ? (
        <button type="button" className="btn btn-primary btn-sm" onClick={onRetry}>
          {retryLabel}
        </button>
      ) : null}
    </div>
  );
}

export function AccessDeniedState({
  roleLabel,
  serverMessage,
}: {
  roleLabel: string;
  serverMessage?: string | null;
}) {
  return (
    <section
      className="card card-pad state-box"
      role="alert"
      aria-labelledby="access-denied-title"
      data-testid="access-denied-view"
    >
      <div className="state-icon danger" aria-hidden="true">
        <ShieldAlert size={26} />
      </div>
      <span className="badge badge-revoked">
        <span className="badge-dot" aria-hidden="true" />
        <span>403 · Accès refusé</span>
      </span>
      <h1 id="access-denied-title" style={{ fontSize: 24, fontWeight: 800 }}>
        Espace réservé à l&apos;administration
      </h1>
      <p style={{ maxWidth: 520, fontSize: 14.5, color: "var(--sc-text-secondary)" }}>
        {serverMessage ? (
          <>
            Réponse du serveur : <strong>{serverMessage}</strong>
            <br />
          </>
        ) : null}
        Ton profil actuel (<strong>{roleLabel}</strong>) ne dispose pas des autorisations
        nécessaires pour consulter ou modifier l&apos;espace Administration. Ta session reste
        active ; le contrôle d&apos;accès est appliqué côté serveur Spring Boot (HTTP 403 Forbidden
        sur <code>/api/admin/**</code>).
      </p>
      <div
        style={{
          display: "flex",
          gap: 10,
          flexWrap: "wrap",
          justifyContent: "center",
          marginTop: 6,
        }}
      >
        <Link href="/" className="btn btn-primary">
          Retour à l&apos;accueil
        </Link>
        <Link href="/reservations" className="btn btn-secondary">
          Voir mes réservations
        </Link>
      </div>
    </section>
  );
}

export function LoadingPageSkeleton({
  label = "Chargement de l'espace SmartCampus…",
}: {
  label?: string;
}) {
  return (
    <div
      style={{
        minHeight: "100vh",
        display: "flex",
        alignItems: "center",
        justifyContent: "center",
        padding: 24,
        backgroundColor: "var(--sc-bg)",
      }}
      role="status"
      aria-live="polite"
    >
      <div
        className="card card-pad"
        style={{ width: "100%", maxWidth: 420, display: "flex", flexDirection: "column", gap: 14 }}
      >
        <p style={{ fontWeight: 600, fontSize: 14.5, color: "var(--sc-ink)" }}>{label}</p>
        <div className="skeleton-line" style={{ width: "80%" }} />
        <div className="skeleton-line" style={{ width: "100%" }} />
        <div className="skeleton-line" style={{ width: "65%" }} />
      </div>
    </div>
  );
}
