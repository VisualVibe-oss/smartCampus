"use client";

import React, { Suspense, useEffect, useId, useState } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import { AlertCircle, ArrowRight, Eye, EyeOff, Lock, Mail } from "lucide-react";
import { BrandLogo } from "@/components/BrandLogo";
import { LoadingPageSkeleton } from "@/components/StateView";
import { useSmartCampus } from "@/context/SmartCampusContext";
import { ApiBoundaryError } from "@/lib/api-boundary";
import type { DemoProfileKey } from "@/lib/demo-data";
import { getDemoRoleSummary, getRoleLabel } from "@/lib/format";
import { validateLoginForm, type LoginValidationErrors } from "@/lib/validation";

function getSafeNextPath(rawNext: string | null): string {
  if (!rawNext || !rawNext.startsWith("/") || rawNext.startsWith("//") || rawNext === "/login") {
    return "/";
  }
  return rawNext;
}

function LoginPageContent() {
  const router = useRouter();
  const searchParams = useSearchParams();
  const { isDemoMode, hydrated, currentUser, demoUsers, loginWithCredentials, loginAsDemoProfile } =
    useSmartCampus();

  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [fieldErrors, setFieldErrors] = useState<LoginValidationErrors>({});
  const [formError, setFormError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  const emailId = useId();
  const emailErrorId = useId();
  const passwordId = useId();
  const passwordErrorId = useId();

  const nextPath = getSafeNextPath(searchParams.get("next"));

  useEffect(() => {
    if (hydrated && currentUser) {
      router.replace(nextPath);
    }
  }, [hydrated, currentUser, nextPath, router]);

  const handleSubmit = async (event: React.FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setFormError(null);

    const validation = validateLoginForm({ email, password });
    setFieldErrors(validation);
    if (validation.email || validation.password) {
      return;
    }

    setSubmitting(true);
    try {
      await loginWithCredentials(email, password);
      router.replace(nextPath);
    } catch (error) {
      if (error instanceof ApiBoundaryError) {
        setFormError(error.message);
      } else {
        setFormError("Impossible de procéder à la connexion pour le moment.");
      }
    } finally {
      setSubmitting(false);
    }
  };

  const handleDemoQuickLogin = async (profileKey: DemoProfileKey) => {
    setFormError(null);
    setFieldErrors({});
    setSubmitting(true);
    try {
      await loginAsDemoProfile(profileKey);
      router.replace(nextPath);
    } catch (error) {
      if (error instanceof ApiBoundaryError) {
        setFormError(error.message);
      } else {
        setFormError("Impossible d'ouvrir le profil de démonstration.");
      }
    } finally {
      setSubmitting(false);
    }
  };

  if (!hydrated) {
    return <LoadingPageSkeleton label="Préparation de l'écran de connexion…" />;
  }

  return (
    <>
      <a href="#login-form-section" className="skip-link">
        Aller au formulaire de connexion
      </a>

      <div className="login-page">
        <section className="login-visual-panel" aria-label="Présentation de SmartCampus">
          <div className="login-visual-content">
            <div className="login-desktop-brand">
              <BrandLogo />
            </div>
            <h2 className="login-hero-title">Ton campus, à portée de main.</h2>
            <p className="login-hero-subtitle">
              Trouve une salle et suis tes réservations depuis ton espace personnel.
            </p>
          </div>

          <div className="login-illustration-wrap">
            <img
              src="/images/campus.svg"
              alt="Illustration du campus universitaire SmartCampus"
              className="login-illustration"
            />
          </div>
        </section>

        <main id="login-form-section" className="login-form-column" tabIndex={-1}>
          <div className="login-form-shell">
            <div className="login-mobile-brand">
              <BrandLogo />
            </div>

            <div>
              <h1 className="login-heading">Connexion</h1>
              <p className="login-subheading">Utilise les identifiants de ton établissement.</p>
            </div>

            {formError ? (
              <div className="alert alert-error" role="alert" data-testid="login-error-banner">
                <AlertCircle size={18} aria-hidden="true" style={{ flexShrink: 0, marginTop: 1 }} />
                <span>{formError}</span>
              </div>
            ) : null}

            <form className="login-form" onSubmit={handleSubmit} noValidate>
              <div className="field">
                <label htmlFor={emailId} className="field-label">
                  Adresse e-mail
                </label>
                <div className="input-wrap">
                  <span className="input-icon" aria-hidden="true">
                    <Mail size={17} />
                  </span>
                  <input
                    id={emailId}
                    name="email"
                    type="email"
                    autoComplete="username"
                    placeholder="prenom.nom@universite.ma"
                    className="input has-left-icon"
                    value={email}
                    disabled={submitting}
                    aria-invalid={Boolean(fieldErrors.email)}
                    aria-describedby={fieldErrors.email ? emailErrorId : undefined}
                    onChange={(event) => {
                      setEmail(event.target.value);
                      if (fieldErrors.email) {
                        setFieldErrors((prev) => ({ ...prev, email: undefined }));
                      }
                    }}
                  />
                </div>
                {fieldErrors.email ? (
                  <p id={emailErrorId} className="field-error" role="alert">
                    {fieldErrors.email}
                  </p>
                ) : null}
              </div>

              <div className="field">
                <label htmlFor={passwordId} className="field-label">
                  Mot de passe
                </label>
                <div className="input-wrap">
                  <span className="input-icon" aria-hidden="true">
                    <Lock size={17} />
                  </span>
                  <input
                    id={passwordId}
                    name="password"
                    type={showPassword ? "text" : "password"}
                    autoComplete="current-password"
                    placeholder="Saisis ton mot de passe"
                    className="input has-left-icon has-right-action"
                    value={password}
                    disabled={submitting}
                    aria-invalid={Boolean(fieldErrors.password)}
                    aria-describedby={fieldErrors.password ? passwordErrorId : undefined}
                    onChange={(event) => {
                      setPassword(event.target.value);
                      if (fieldErrors.password) {
                        setFieldErrors((prev) => ({ ...prev, password: undefined }));
                      }
                    }}
                  />
                  <button
                    type="button"
                    className="input-toggle-btn"
                    onClick={() => setShowPassword((prev) => !prev)}
                    aria-label={
                      showPassword ? "Masquer le mot de passe" : "Afficher le mot de passe"
                    }
                    aria-pressed={showPassword}
                    disabled={submitting}
                  >
                    {showPassword ? (
                      <EyeOff size={18} aria-hidden="true" />
                    ) : (
                      <Eye size={18} aria-hidden="true" />
                    )}
                  </button>
                </div>
                {fieldErrors.password ? (
                  <p id={passwordErrorId} className="field-error" role="alert">
                    {fieldErrors.password}
                  </p>
                ) : null}
              </div>

              <button
                type="submit"
                className="btn btn-primary btn-full"
                disabled={submitting}
                aria-busy={submitting}
                style={{ marginTop: 4 }}
              >
                <span>{submitting ? "Connexion en cours…" : "Se connecter"}</span>
                {!submitting ? <ArrowRight size={17} aria-hidden="true" /> : null}
              </button>
            </form>

            <p className="login-help-footer">
              Un problème de connexion ?<br />
              Contacte le service informatique de ton établissement.
            </p>

            {process.env.NODE_ENV !== "production" && isDemoMode && demoUsers ? (
              <section
                className="demo-access-panel"
                aria-label="Accès de démonstration réservé au développement"
                data-testid="demo-access-panel"
              >
                <div className="demo-access-header">
                  <span className="demo-access-title">Accès de démonstration local</span>
                  <span className="badge badge-demo">Développement uniquement</span>
                </div>
                <p style={{ fontSize: 12.5, color: "var(--sc-text-secondary)" }}>
                  Hors formulaire principal : ouvre un profil fictif en mémoire sans appel API ni
                  compte réel (indisponible en build de production).
                </p>
                <div className="demo-profile-grid">
                  {(["student", "staff", "admin"] as DemoProfileKey[]).map((key) => {
                    const user = demoUsers[key];
                    return (
                      <button
                        key={key}
                        type="button"
                        className="demo-profile-btn"
                        disabled={submitting}
                        onClick={() => handleDemoQuickLogin(key)}
                        data-testid={`demo-login-${key}`}
                      >
                        <span style={{ minWidth: 0 }}>
                          <span className="demo-profile-name" style={{ display: "block" }}>
                            {getRoleLabel(user.role)} · {user.fullName}
                          </span>
                          <span className="demo-profile-meta" style={{ display: "block" }}>
                            {user.email} — {getDemoRoleSummary(user.role)}
                          </span>
                        </span>
                        <ArrowRight
                          size={16}
                          aria-hidden="true"
                          style={{ color: "var(--sc-primary)", flexShrink: 0 }}
                        />
                      </button>
                    );
                  })}
                </div>
              </section>
            ) : null}
          </div>
        </main>
      </div>
    </>
  );
}

export default function LoginPage() {
  return (
    <Suspense fallback={<LoadingPageSkeleton label="Chargement de la connexion…" />}>
      <LoginPageContent />
    </Suspense>
  );
}
