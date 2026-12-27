import React from "react";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";
import AdminDashboardPage from "@/app/admin/page";
import LoginPage from "@/app/login/page";
import HomePage from "@/app/page";
import MyReservationsPage from "@/app/reservations/page";
import { SmartCampusProvider } from "@/context/SmartCampusContext";

const mockPush = vi.fn();
const mockReplace = vi.fn();
let mockPathname = "/";

vi.mock("next/navigation", () => ({
  useRouter: () => ({
    push: mockPush,
    replace: mockReplace,
  }),
  usePathname: () => mockPathname,
  useSearchParams: () => new URLSearchParams(),
}));

const FIXED_NOW = new Date("2027-01-04T08:00:00.000Z");

describe("Parcours composants SmartCampus (mode démo explicite)", () => {
  it("affiche le formulaire de connexion sans sélecteur de rôle et valide les champs", async () => {
    const user = userEvent.setup();
    mockPathname = "/login";
    render(
      <SmartCampusProvider
        mode="demo"
        initialNow={FIXED_NOW}
        initialProfileKey={null}
        disableAuthDelay
      >
        <LoginPage />
      </SmartCampusProvider>
    );

    expect(screen.getByRole("heading", { name: "Connexion" })).toBeInTheDocument();
    expect(screen.queryByRole("combobox")).not.toBeInTheDocument();

    const passwordInput = screen.getByLabelText("Mot de passe");
    expect(passwordInput).toHaveAttribute("type", "password");

    await user.click(screen.getByRole("button", { name: "Afficher le mot de passe" }));
    expect(passwordInput).toHaveAttribute("type", "text");

    await user.click(screen.getByRole("button", { name: "Se connecter" }));
    expect(screen.getByText("L'adresse e-mail est obligatoire.")).toBeInTheDocument();
    expect(screen.getByText("Le mot de passe est obligatoire.")).toBeInTheDocument();
  });

  it("masque Administration pour STUDENT et affiche Accès refusé (403) sur /admin", () => {
    mockPathname = "/admin";
    render(
      <SmartCampusProvider
        mode="demo"
        initialNow={FIXED_NOW}
        initialProfileKey="student"
        disableAuthDelay
      >
        <AdminDashboardPage />
      </SmartCampusProvider>
    );

    expect(screen.queryByRole("link", { name: "Administration" })).not.toBeInTheDocument();
    expect(screen.getByText(/403 · Accès refusé/)).toBeInTheDocument();
    expect(
      screen.getByRole("heading", { name: "Espace réservé à l'administration" })
    ).toBeInTheDocument();
  });

  it("affiche l'accueil adapté pour STAFF sans données étudiantes ni menu admin", () => {
    mockPathname = "/";
    render(
      <SmartCampusProvider
        mode="demo"
        initialNow={FIXED_NOW}
        initialProfileKey="staff"
        disableAuthDelay
      >
        <HomePage />
      </SmartCampusProvider>
    );

    expect(screen.getByRole("heading", { name: "Bonjour, Karim" })).toBeInTheDocument();
    expect(screen.getByText("Personnel")).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Administration" })).not.toBeInTheDocument();
    expect(screen.getByText("Salle ADM-102")).toBeInTheDocument();
    expect(screen.queryByText("Salle INFO-101")).not.toBeInTheDocument();
  });

  it("permet à STUDENT d'annuler sa réservation avec confirmation et met à jour le statut", async () => {
    const user = userEvent.setup();
    mockPathname = "/reservations";
    render(
      <SmartCampusProvider
        mode="demo"
        initialNow={FIXED_NOW}
        initialProfileKey="student"
        disableAuthDelay
      >
        <MyReservationsPage />
      </SmartCampusProvider>
    );

    const desktopRow = screen.getByTestId("my-res-row-res-demo-01");
    await user.click(within(desktopRow).getByRole("button", { name: "Annuler" }));

    const dialog = screen.getByRole("dialog");
    expect(
      within(dialog).getByRole("heading", { name: "Confirmer l'annulation" })
    ).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Confirmer l'annulation" }));

    expect(within(desktopRow).getByText("Annulée")).toBeInTheDocument();
    expect(within(desktopRow).queryByRole("button", { name: "Annuler" })).not.toBeInTheDocument();
  });

  it("affiche Administration pour ADMIN et confirme la révocation avec salle, titulaire et dates", async () => {
    const user = userEvent.setup();
    mockPathname = "/admin";
    render(
      <SmartCampusProvider
        mode="demo"
        initialNow={FIXED_NOW}
        initialProfileKey="admin"
        disableAuthDelay
      >
        <AdminDashboardPage />
      </SmartCampusProvider>
    );

    expect(screen.getByRole("link", { name: "Administration" })).toBeInTheDocument();
    const row = screen.getByTestId("admin-res-row-res-demo-01");
    await user.click(within(row).getByRole("button", { name: "Révoquer" }));

    const dialog = screen.getByRole("dialog");
    expect(within(dialog).getByText(/INFO-101/)).toBeInTheDocument();
    expect(within(dialog).getByText(/Nadia Mansouri/)).toBeInTheDocument();
    expect(within(dialog).getByText(/12 janv\. 2027/)).toBeInTheDocument();

    await user.click(within(dialog).getByRole("button", { name: "Confirmer la révocation" }));
    expect(within(row).getByText("Révoquée")).toBeInTheDocument();
  });
});
