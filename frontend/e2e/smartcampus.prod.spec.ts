import { expect, test } from "@playwright/test";

test.describe("Build de production — zéro démo, mode API réel autorisé", () => {
  test("masque toute démo, refuse sans repli sur erreur API et autorise une vraie connexion", async ({
    page,
  }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto("/login");

    await expect(page.getByRole("heading", { name: "Connexion" })).toBeVisible();
    await expect(page.getByTestId("demo-access-panel")).toHaveCount(0);
    await expect(page.getByTestId("demo-mode-badge")).toHaveCount(0);
    await expect(page.getByText(/Accès de démonstration|Mode démonstration/i)).toHaveCount(0);

    // Aucun nom de maquette ni profil fictif dans le DOM de production
    const bodyText = await page.locator("body").innerText();
    for (const forbidden of [
      "Amina Bennani",
      "Yassine Bahra",
      "Salma Amrani",
      "Nadia Mansouri",
      "Karim El Fassi",
      "Hajar Berrada",
      "etudiant.demo@smartcampus.test",
    ]) {
      expect(bodyText).not.toContain(forbidden);
    }

    // 1) Échec API (401) : message générique, aucun repli sur un compte fictif
    await page.route("**/api/auth/login", async (route) => {
      await route.fulfill({
        status: 401,
        contentType: "application/json",
        body: JSON.stringify({
          status: 401,
          error: "Unauthorized",
          message: "Adresse e-mail ou mot de passe incorrect.",
        }),
      });
    });

    await page.getByLabel("Adresse e-mail", { exact: true }).fill("membre@smartcampus.test");
    await page.getByLabel("Mot de passe", { exact: true }).fill("MauvaisMotDePasse1!");
    await page.getByRole("button", { name: "Se connecter" }).click();
    await expect(page.getByTestId("login-error-banner")).toContainText(
      "Adresse e-mail ou mot de passe incorrect."
    );
    await expect(page).toHaveURL(/\/login$/);

    // 2) Accès protégé sans session -> redirection vers /login sans fausse session
    await page.goto("/admin");
    await expect(page).toHaveURL(/\/login\?next=%2Fadmin/);

    // 3) Connexion valide autorisée en production (API réelle simulée ici pour prod-guard)
    await page.unroute("**/api/auth/login");
    await page.route("**/api/auth/login", async (route) => {
      await route.fulfill({
        status: 200,
        contentType: "application/json",
        body: JSON.stringify({
          token: "prod-guard-ephemeral-token",
          tokenType: "Bearer",
          expiresAt: "2027-12-31T23:59:59Z",
          user: {
            id: "99999999-9999-9999-9999-999999999999",
            email: "admin.prodcheck@smartcampus.test",
            fullName: "Compte Prod Vérifié",
            role: "ADMIN",
            active: true,
            createdAt: "2027-01-01T08:00:00Z",
          },
        }),
      });
    });
    await page.route("**/api/admin/rooms", async (route) => {
      await route.fulfill({
        status: 200,
        contentType: "application/json",
        body: JSON.stringify([]),
      });
    });
    await page.route("**/api/auth/logout", async (route) => {
      await route.fulfill({ status: 204 });
    });

    await page
      .getByLabel("Adresse e-mail", { exact: true })
      .fill("admin.prodcheck@smartcampus.test");
    await page.getByLabel("Mot de passe", { exact: true }).fill("MotDePasseValide123!");
    await page.getByRole("button", { name: "Se connecter" }).click();

    await expect(page).toHaveURL(/\/admin$/);
    await expect(page.getByTestId("admin-server-verified")).toBeVisible();
    await expect(page.getByTestId("sidebar-user-name")).toHaveText("Compte Prod Vérifié");

    // Aucun jeton dans localStorage / sessionStorage
    const storageCounts = await page.evaluate(() => ({
      local: window.localStorage.length,
      session: window.sessionStorage.length,
    }));
    expect(storageCounts.local).toBe(0);
    expect(storageCounts.session).toBe(0);

    await page.getByRole("button", { name: "Déconnexion" }).click();
    await expect(page).toHaveURL(/\/login$/);
  });
});
