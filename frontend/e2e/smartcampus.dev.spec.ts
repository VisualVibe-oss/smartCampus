import fs from "node:fs";
import path from "node:path";
import { expect, test, type Page } from "@playwright/test";

const SCREENSHOTS_DIR = process.env.SMARTCAMPUS_SCREENSHOTS_DIR || "";

async function maybeCapture(page: Page, filename: string) {
  if (!SCREENSHOTS_DIR) {
    return;
  }
  fs.mkdirSync(SCREENSHOTS_DIR, { recursive: true });
  await page.screenshot({
    path: path.join(SCREENSHOTS_DIR, filename),
    fullPage: true,
  });
}

const VIEWPORTS = [
  { name: "mobile-360", width: 360, height: 800 },
  { name: "tablet-768", width: 768, height: 1024 },
  { name: "desktop-1440", width: 1440, height: 900 },
] as const;

async function assertNoHorizontalOverflow(page: Page, contextLabel: string) {
  const metrics = await page.evaluate(() => ({
    scrollWidth: document.documentElement.scrollWidth,
    clientWidth: document.documentElement.clientWidth,
  }));
  expect(
    metrics.scrollWidth,
    `Débordement horizontal détecté (${contextLabel}) : scrollWidth=${metrics.scrollWidth}, clientWidth=${metrics.clientWidth}`
  ).toBeLessThanOrEqual(metrics.clientWidth);
}

test.describe("Parcours SmartCampus en mode développement (démo)", () => {
  test("formulaire /login : validation, affichage mot de passe, erreur générique et connexion", async ({
    page,
  }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto("/login");

    await expect(page.getByRole("heading", { name: "Connexion" })).toBeVisible();
    await expect(page.getByTestId("demo-access-panel")).toBeVisible();
    // Aucun sélecteur de rôle, inscription ou récupération fictive
    await expect(page.getByRole("combobox")).toHaveCount(0);
    await expect(page.getByText(/Mot de passe oublié|Créer un compte|S'inscrire/i)).toHaveCount(0);

    // Validation champs vides
    await page.getByRole("button", { name: "Se connecter" }).click();
    await expect(page.getByText("L'adresse e-mail est obligatoire.")).toBeVisible();
    await expect(page.getByText("Le mot de passe est obligatoire.")).toBeVisible();

    // Bascule afficher/masquer le mot de passe
    const passwordInput = page.getByLabel("Mot de passe", { exact: true });
    await passwordInput.fill("DemoPass123!");
    await expect(passwordInput).toHaveAttribute("type", "password");
    await page.getByRole("button", { name: "Afficher le mot de passe" }).click();
    await expect(passwordInput).toHaveAttribute("type", "text");
    await page.getByRole("button", { name: "Masquer le mot de passe" }).click();
    await expect(passwordInput).toHaveAttribute("type", "password");

    // Erreur générique sur identifiant inconnu
    await page.getByLabel("Adresse e-mail").fill("inconnu@universite.ma");
    await page.getByRole("button", { name: "Se connecter" }).click();
    await expect(page.getByTestId("login-error-banner")).toContainText(
      "Adresse e-mail ou mot de passe incorrect."
    );

    // Connexion réussie via le formulaire avec l'e-mail démo étudiant
    await page.getByLabel("Adresse e-mail").fill("etudiant.demo@smartcampus.test");
    await page.getByRole("button", { name: "Se connecter" }).click();
    await expect(page).toHaveURL(/\/$/);
    await expect(page.getByRole("heading", { name: "Bonjour, Nadia" })).toBeVisible();
  });

  test("parcours STUDENT : accueil, catalogue, fiche 168 h, annulation, refus /admin et déconnexion", async ({
    page,
  }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto("/login");
    await page.getByTestId("demo-login-student").click();
    await expect(page).toHaveURL(/\/$/);

    // Accueil STUDENT + absence de menu Administration
    await expect(page.getByRole("heading", { name: "Bonjour, Nadia" })).toBeVisible();
    await expect(page.getByText("Étudiant")).toBeVisible();
    await expect(page.getByRole("link", { name: "Administration" })).toHaveCount(0);
    await expect(page.getByText("Salle INFO-101")).toBeVisible();
    await expect(page.getByText(/Fin après 168 h/)).toBeVisible();

    // Trouver une salle -> Catalogue + filtres + fiche salle 168 h
    await page.getByRole("link", { name: "Trouver une salle" }).click();
    await expect(page).toHaveURL(/\/rooms$/);
    await expect(page.getByRole("heading", { name: "Catalogue des salles" })).toBeVisible();
    // Une salle désactivée (ADM-201) n'apparaît pas dans le catalogue public
    await expect(page.getByText("ADM-201")).toHaveCount(0);

    await page.getByLabel("Capacité minimale").fill("100");
    await expect(page.getByText("LET-201")).toBeVisible();
    await expect(page.getByText("SCI-301")).toBeVisible();
    await expect(page.getByText("ADM-101")).toHaveCount(0);

    await page.getByLabel("Capacité minimale").fill("999");
    await expect(page.getByText("Aucune salle ne correspond à ces critères")).toBeVisible();
    await page.getByRole("button", { name: "Réinitialiser les filtres" }).first().click();

    await page.getByRole("link", { name: "Voir la fiche et la disponibilité" }).first().click();
    await expect(page).toHaveURL(/\/rooms\//);
    await expect(page.getByText(/Disponibilité sur 168 h/)).toBeVisible();
    await expect(page.getByText("Fin (+168 h)")).toBeVisible();

    // Mes réservations : filtre + annulation avec confirmation -> mise à jour accueil
    await page.getByRole("link", { name: "Mes réservations" }).click();
    await expect(page).toHaveURL(/\/reservations$/);
    await expect(page.getByText("ADM-102")).toHaveCount(0); // isolation profils

    await page.getByLabel("Filtrer par statut").selectOption("COMPLETED");
    await expect(page.locator("table").getByText("Terminée")).toBeVisible();
    await page.getByLabel("Filtrer par statut").selectOption("ALL");

    const row = page.getByTestId("my-res-row-res-demo-01");
    await row.getByRole("button", { name: "Annuler" }).click();
    const dialog = page.getByRole("dialog");
    await expect(dialog).toContainText("Confirmer l'annulation");
    await dialog.getByRole("button", { name: "Confirmer l'annulation" }).click();
    await expect(row).toContainText("Annulée");

    // Retour Accueil : message adapté en l'absence de réservation à venir
    await page.getByRole("link", { name: "Accueil" }).first().click();
    await expect(page).toHaveURL(/\/$/);
    await expect(page.getByText("Aucune réservation à venir")).toBeVisible();

    // Accès direct /admin refusé pour STUDENT
    await page.goto("/admin");
    await expect(page.getByText("403 · Accès refusé")).toBeVisible();
    await page.getByRole("link", { name: "Retour à l'accueil" }).click();
    await expect(page).toHaveURL(/\/$/);

    // Déconnexion -> retour /login et protection de /
    await page.getByRole("button", { name: "Déconnexion" }).click();
    await expect(page).toHaveURL(/\/login$/);
    await page.goto("/");
    await expect(page).toHaveURL(/\/login/);
  });

  test("parcours STAFF : identité adaptée, données isolées et accès /admin refusé", async ({
    page,
  }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto("/login");
    await page.getByTestId("demo-login-staff").click();
    await expect(page).toHaveURL(/\/$/);

    await expect(page.getByRole("heading", { name: "Bonjour, Karim" })).toBeVisible();
    await expect(page.getByText("Personnel")).toBeVisible();
    await expect(page.getByText("Salle ADM-102")).toBeVisible();
    await expect(page.getByText("Salle INFO-101")).toHaveCount(0);
    await expect(page.getByRole("link", { name: "Administration" })).toHaveCount(0);

    await page.goto("/admin");
    await expect(page.getByText("403 · Accès refusé")).toBeVisible();
  });

  test("parcours ADMIN : onglets Réservations et Salles, révocation, modification et désactivation", async ({
    page,
  }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto("/login");
    await page.getByTestId("demo-login-admin").click();
    await expect(page).toHaveURL(/\/$/);

    await page.getByRole("link", { name: "Administration" }).click();
    await expect(page).toHaveURL(/\/admin$/);
    await expect(page.getByRole("heading", { name: "Gestion du campus" })).toBeVisible();

    // Nom long visible dans le tableau
    await expect(page.locator("table").getByText("Abdelrahman Benabdellah-Chraibi")).toBeVisible();

    // Recherche + révocation avec confirmation complète (salle, titulaire, dates)
    await page.getByPlaceholder("Rechercher un titulaire ou une salle").fill("Nadia");
    const row = page.getByTestId("admin-res-row-res-demo-01");
    await expect(row).toBeVisible();
    await row.getByRole("button", { name: "Révoquer" }).click();

    const revokeDialog = page.getByRole("dialog");
    await expect(revokeDialog).toContainText("INFO-101");
    await expect(revokeDialog).toContainText("Nadia Mansouri");
    await expect(revokeDialog).toContainText("12 janv. 2027");
    await revokeDialog.getByLabel("Motif de révocation (facultatif)").fill("Maintenance programmée");
    await revokeDialog.getByRole("button", { name: "Confirmer la révocation" }).click();
    await expect(row).toContainText("Révoquée");
    await expect(row.getByRole("button", { name: "Révoquer" })).toHaveCount(0);

    // Onglet Salles : modifier + désactiver avec confirmation
    await page.getByRole("tab", { name: "Salles" }).click();
    const roomRow = page.getByTestId("admin-room-row-rm-adm-101");
    await expect(roomRow).toBeVisible();

    await roomRow.getByRole("button", { name: "Modifier" }).click();
    const editDialog = page.getByRole("dialog");
    await editDialog.getByLabel("Capacité").fill("16");
    await editDialog.getByRole("button", { name: "Enregistrer les modifications" }).click();
    await expect(roomRow).toContainText("16 places");

    await roomRow.getByRole("button", { name: "Désactiver" }).click();
    const disableDialog = page.getByRole("dialog");
    await expect(disableDialog).toContainText("ADM-101");
    await disableDialog.getByRole("button", { name: "Confirmer la désactivation" }).click();
    await expect(roomRow).toContainText("Désactivée");

    // Vérifie que la salle désactivée disparaît immédiatement du catalogue public
    await page.getByRole("link", { name: "Catalogue des salles" }).click();
    await expect(page.getByText("ADM-101")).toHaveCount(0);
  });

  test("responsive 360, 768 et 1440 px sans débordement horizontal sur tous les écrans", async ({
    page,
  }) => {
    for (const vp of VIEWPORTS) {
      await page.setViewportSize({ width: vp.width, height: vp.height });
      await page.goto("/login");
      await expect(page.getByRole("heading", { name: "Connexion" })).toBeVisible();
      await assertNoHorizontalOverflow(page, `/login @ ${vp.name}`);
      if (vp.name === "desktop-1440" || vp.name === "mobile-360") {
        await maybeCapture(page, `connexion-${vp.name}.png`);
      }

      await page.getByTestId("demo-login-student").click();
      await expect(page).toHaveURL(/\/$/);
      await expect(page.getByRole("heading", { name: "Bonjour, Nadia" })).toBeVisible();
      await assertNoHorizontalOverflow(page, `/ (STUDENT) @ ${vp.name}`);
      if (vp.name === "desktop-1440" || vp.name === "mobile-360") {
        await maybeCapture(page, `accueil-student-${vp.name}.png`);
      }

      if (vp.width <= 960) {
        await page.getByRole("button", { name: "Ouvrir le menu de navigation" }).click();
        await page.getByRole("button", { name: "Déconnexion" }).click();
      } else {
        await page.getByRole("button", { name: "Déconnexion" }).click();
      }
      await expect(page).toHaveURL(/\/login$/);

      await page.getByTestId("demo-login-admin").click();
      await expect(page).toHaveURL(/\/$/);
      await expect(page.getByRole("heading", { name: "Bonjour, Hajar" })).toBeVisible();
      await assertNoHorizontalOverflow(page, `/ (ADMIN) @ ${vp.name}`);

      await page.goto("/rooms");
      await expect(page.getByRole("heading", { name: "Catalogue des salles" })).toBeVisible();
      await assertNoHorizontalOverflow(page, `/rooms @ ${vp.name}`);

      await page.goto("/reservations");
      await expect(page.getByRole("heading", { name: "Mes réservations" })).toBeVisible();
      await assertNoHorizontalOverflow(page, `/reservations @ ${vp.name}`);

      await page.goto("/admin");
      await expect(page.getByRole("heading", { name: "Gestion du campus" })).toBeVisible();
      await assertNoHorizontalOverflow(page, `/admin @ ${vp.name}`);
      if (vp.name === "desktop-1440" || vp.name === "mobile-360") {
        await maybeCapture(page, `administration-${vp.name}.png`);
      }

      await page.getByRole("tab", { name: "Salles" }).click();
      await assertNoHorizontalOverflow(page, `/admin?tab=salles @ ${vp.name}`);

      // Nettoie la session avant le viewport suivant
      if (vp.width <= 960) {
        await page.getByRole("button", { name: "Ouvrir le menu de navigation" }).click();
        await page.getByRole("button", { name: "Déconnexion" }).click();
      } else {
        await page.getByRole("button", { name: "Déconnexion" }).click();
      }
      await expect(page).toHaveURL(/\/login$/);
    }
  });
});
