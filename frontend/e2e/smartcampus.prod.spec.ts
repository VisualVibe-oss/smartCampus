import { expect, test } from "@playwright/test";

test.describe("Sécurité du build de production (absence totale du mode démo)", () => {
  test("masque le mode démo et refuse toute connexion sans raccordement API Spring Boot", async ({
    page,
  }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto("/login");

    await expect(page.getByRole("heading", { name: "Connexion" })).toBeVisible();
    await expect(page.getByTestId("demo-access-panel")).toHaveCount(0);
    await expect(page.getByTestId("demo-mode-badge")).toHaveCount(0);
    await expect(page.getByText(/Accès de démonstration|Mode démonstration/i)).toHaveCount(0);

    // Aucun nom d'exemple des maquettes ni profil fictif dans le DOM de production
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

    // Une tentative de connexion en production est refusée proprement sans fausse session
    await page.getByLabel("Adresse e-mail", { exact: true }).fill("utilisateur@universite.ma");
    await page.getByLabel("Mot de passe", { exact: true }).fill("MotDePasseTest123!");
    await page.getByRole("button", { name: "Se connecter" }).click();

    await expect(page.getByTestId("login-error-banner")).toContainText("SC-68");
    await expect(page).toHaveURL(/\/login$/);

    // L'accès direct à / ou /admin en production redirige vers /login sans session fictive
    await page.goto("/");
    await expect(page).toHaveURL(/\/login/);

    await page.goto("/admin");
    await expect(page).toHaveURL(/\/login\?next=%2Fadmin/);
  });
});
