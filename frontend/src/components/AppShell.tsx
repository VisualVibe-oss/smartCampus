"use client";

import React, { useEffect, useRef, useState } from "react";
import Link from "next/link";
import { usePathname, useRouter } from "next/navigation";
import {
  Calendar,
  CalendarDays,
  DoorOpen,
  Home,
  LogOut,
  Menu,
  ShieldCheck,
  X,
} from "lucide-react";
import { BrandLogo } from "@/components/BrandLogo";
import { AccessDeniedState, LoadingPageSkeleton } from "@/components/StateView";
import { useSmartCampus } from "@/context/SmartCampusContext";
import { formatFrenchLongDate, getInitials, getRoleLabel } from "@/lib/format";

interface AppShellProps {
  pageTitle: string;
  requireAdmin?: boolean;
  children: React.ReactNode;
}

interface NavItem {
  href: string;
  label: string;
  icon: React.ComponentType<{ size?: number; "aria-hidden"?: boolean }>;
  isActive: (pathname: string) => boolean;
}

export function AppShell({ pageTitle, requireAdmin = false, children }: AppShellProps) {
  const router = useRouter();
  const pathname = usePathname();
  const { currentUser, hydrated, isDemoMode, sessionExpired, now, logout } = useSmartCampus();
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [loggingOut, setLoggingOut] = useState(false);
  const explicitLogoutRef = useRef(false);
  const menuButtonRef = useRef<HTMLButtonElement>(null);
  const mobileDrawerRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (hydrated && !currentUser) {
      if (explicitLogoutRef.current) {
        router.replace("/login");
        return;
      }
      const params = new URLSearchParams();
      if (pathname && pathname !== "/") {
        params.set("next", pathname);
      }
      if (sessionExpired) {
        params.set("reason", "expired");
      }
      const query = params.toString();
      router.replace(query ? `/login?${query}` : "/login");
    }
  }, [hydrated, currentUser, pathname, sessionExpired, router]);

  useEffect(() => {
    setDrawerOpen(false);
  }, [pathname]);

  useEffect(() => {
    if (!drawerOpen) {
      return;
    }
    const triggerButton = menuButtonRef.current;
    const drawer = mobileDrawerRef.current;
    const selector =
      'a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])';

    const getDrawerFocusables = () =>
      drawer
        ? Array.from(drawer.querySelectorAll<HTMLElement>(selector)).filter(
            (el) => !el.hasAttribute("disabled") && el.getAttribute("aria-hidden") !== "true"
          )
        : [];

    const initialFocusables = getDrawerFocusables();
    const preferredClose = drawer?.querySelector<HTMLElement>('button[aria-label="Fermer le menu"]');
    (preferredClose ?? initialFocusables[0] ?? drawer)?.focus();

    const desktopMedia =
      typeof window !== "undefined" && typeof window.matchMedia === "function"
        ? window.matchMedia("(min-width: 961px)")
        : null;

    const handleViewportChange = (event: MediaQueryListEvent) => {
      if (event.matches) {
        setDrawerOpen(false);
      }
    };

    if (desktopMedia?.matches) {
      setDrawerOpen(false);
    } else {
      desktopMedia?.addEventListener("change", handleViewportChange);
    }

    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        event.preventDefault();
        setDrawerOpen(false);
        return;
      }
      if (event.key === "Tab" && drawer) {
        const focusables = getDrawerFocusables();
        if (focusables.length === 0) {
          event.preventDefault();
          drawer.focus();
          return;
        }
        const first = focusables[0]!;
        const last = focusables[focusables.length - 1]!;
        const active = document.activeElement as HTMLElement | null;
        if (!active || !drawer.contains(active)) {
          event.preventDefault();
          (event.shiftKey ? last : first).focus();
        } else if (event.shiftKey && (active === first || active === drawer)) {
          event.preventDefault();
          last.focus();
        } else if (!event.shiftKey && active === last) {
          event.preventDefault();
          first.focus();
        }
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => {
      window.removeEventListener("keydown", onKeyDown);
      desktopMedia?.removeEventListener("change", handleViewportChange);
      const isDesktopNow = Boolean(
        typeof window !== "undefined" &&
          typeof window.matchMedia === "function" &&
          window.matchMedia("(min-width: 961px)").matches
      );
      const triggerVisible =
        Boolean(triggerButton?.isConnected) &&
        !isDesktopNow &&
        window.getComputedStyle(triggerButton!).display !== "none";
      if (triggerVisible) {
        triggerButton!.focus();
      } else {
        document.getElementById("main-content")?.focus();
      }
    };
  }, [drawerOpen]);

  if (!hydrated) {
    return <LoadingPageSkeleton />;
  }

  if (!currentUser) {
    return <LoadingPageSkeleton label="Redirection vers la page de connexion…" />;
  }

  const navItems: NavItem[] = [
    {
      href: "/",
      label: "Accueil",
      icon: Home,
      isActive: (path) => path === "/",
    },
    {
      href: "/rooms",
      label: "Catalogue des salles",
      icon: DoorOpen,
      isActive: (path) => path === "/rooms" || path.startsWith("/rooms/"),
    },
    {
      href: "/reservations",
      label: "Mes réservations",
      icon: CalendarDays,
      isActive: (path) => path === "/reservations" || path.startsWith("/reservations/"),
    },
  ];

  if (currentUser.role === "ADMIN") {
    navItems.push({
      href: "/admin",
      label: "Administration",
      icon: ShieldCheck,
      isActive: (path) => path === "/admin" || path.startsWith("/admin/"),
    });
  }

  const roleLabel = getRoleLabel(currentUser.role);
  const formattedToday = formatFrenchLongDate(now);

  const handleLogout = async () => {
    if (loggingOut) {
      return;
    }
    explicitLogoutRef.current = true;
    setLoggingOut(true);
    try {
      await logout();
    } finally {
      router.replace("/login");
    }
  };

  const renderNavLinks = (navLabel: string) => (
    <nav aria-label={navLabel}>
      <p className="sidebar-section-label">Mon espace</p>
      <ul className="nav-list">
        {navItems.map((item) => {
          const Icon = item.icon;
          const active = item.isActive(pathname);
          return (
            <li key={item.href}>
              <Link
                href={item.href}
                className={`nav-link${active ? " active" : ""}`}
                aria-current={active ? "page" : undefined}
              >
                <Icon size={18} aria-hidden={true} />
                <span>{item.label}</span>
              </Link>
            </li>
          );
        })}
      </ul>
    </nav>
  );

  const renderUserFooter = () => (
    <div className="sidebar-footer">
      <div className="user-pill">
        <span className="user-avatar" aria-hidden="true">
          {getInitials(currentUser.fullName)}
        </span>
        <div className="user-identity">
          <span className="user-name" data-testid="sidebar-user-name">
            {currentUser.fullName}
          </span>
          <span className="user-role" data-testid="sidebar-user-role">
            {roleLabel}
          </span>
        </div>
      </div>
      <button
        type="button"
        className="logout-btn"
        onClick={handleLogout}
        disabled={loggingOut}
      >
        <LogOut size={17} aria-hidden="true" />
        <span>{loggingOut ? "Déconnexion…" : "Déconnexion"}</span>
      </button>
    </div>
  );

  return (
    <>
      <a href="#main-content" className="skip-link">
        Aller au contenu principal
      </a>

      <div className="app-shell">
        <aside className="sidebar" aria-label="Barre latérale SmartCampus">
          <div className="sidebar-brand">
            <Link href="/" aria-label="SmartCampus — Accueil">
              <BrandLogo />
            </Link>
          </div>
          {renderNavLinks("Navigation principale")}
          {renderUserFooter()}
        </aside>

        {drawerOpen ? (
          <div
            className="mobile-drawer-backdrop"
            role="presentation"
            onMouseDown={(event) => {
              if (event.target === event.currentTarget) {
                event.preventDefault();
                setDrawerOpen(false);
              }
            }}
          >
            <div
              ref={mobileDrawerRef}
              className="mobile-drawer"
              role="dialog"
              aria-modal="true"
              aria-label="Menu de navigation"
              tabIndex={-1}
            >
              <div className="mobile-drawer-head">
                <Link href="/" onClick={() => setDrawerOpen(false)}>
                  <BrandLogo size="sm" />
                </Link>
                <button
                  type="button"
                  className="btn btn-ghost btn-sm"
                  aria-label="Fermer le menu"
                  onClick={() => setDrawerOpen(false)}
                  style={{ width: 36, padding: 6 }}
                >
                  <X size={18} aria-hidden="true" />
                </button>
              </div>
              {renderNavLinks("Navigation mobile")}
              {renderUserFooter()}
            </div>
          </div>
        ) : null}

        <div className="app-main-column">
          <header className="topbar">
            <div className="topbar-left">
              <button
                ref={menuButtonRef}
                type="button"
                className="mobile-menu-btn"
                aria-label="Ouvrir le menu de navigation"
                aria-expanded={drawerOpen}
                onClick={() => setDrawerOpen(true)}
              >
                <Menu size={20} aria-hidden="true" />
              </button>
              <span className="topbar-title">{pageTitle}</span>
            </div>

            <div className="topbar-right">
              {process.env.NODE_ENV !== "production" && isDemoMode ? (
                <span className="badge badge-demo" data-testid="demo-mode-badge">
                  Mode démonstration (dev)
                </span>
              ) : null}
              <span className="topbar-date">
                <Calendar size={15} aria-hidden="true" />
                <span>{formattedToday}</span>
              </span>
            </div>
          </header>

          <main id="main-content" className="app-content" tabIndex={-1}>
            {requireAdmin && currentUser.role !== "ADMIN" ? (
              <AccessDeniedState roleLabel={roleLabel} />
            ) : (
              children
            )}
          </main>

          <footer className="app-footer">
            <span>SmartCampus · Gestion des salles et réservations (durée fixe 168 h)</span>
            {process.env.NODE_ENV !== "production" && isDemoMode ? (
              <span>Données locales en mémoire — aucun appel API réel ni compte de production</span>
            ) : (
              <span>Portail universitaire SmartCampus</span>
            )}
          </footer>
        </div>
      </div>
    </>
  );
}
