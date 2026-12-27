import fs from "node:fs";
import path from "node:path";
import { expect, test, type Page } from "@playwright/test";

const SCREENSHOTS_DIR = process.env.SMARTCAMPUS_REAL_SCREENSHOTS_DIR || "";

const ACCOUNTS = {
  student: {
    email: process.env.E2E_STUDENT_EMAIL ?? "student.demo@smartcampus.test",
    password: process.env.E2E_STUDENT_PASSWORD ?? "DemoStudent123!",
    expectedName: "Étudiant Démo",
    expectedRole: "Étudiant",
  },
  staff: {
    email: process.env.E2E_STAFF_EMAIL ?? "staff.demo@smartcampus.test",
    password: process.env.E2E_STAFF_PASSWORD ?? "DemoStaff123!",
    expectedName: "Personnel Démo",
    expectedRole: "Personnel",
  },
  admin: {
    email: process.env.E2E_ADMIN_EMAIL ?? "admin.demo@smartcampus.test",
    password: process.env.E2E_ADMIN_PASSWORD ?? "DemoAdmin123!",
    expectedName: "Administrateur Démo",
    expectedRole: "Administrateur",
  },
};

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

async function assertNoHorizontalOverflow(page: Page, label: string) {
  const metrics = await page.evaluate(() => ({
    scrollWidth: document.documentElement.scrollWidth,
    clientWidth: document.documentElement.clientWidth,
  }));
  expect(
    metrics.scrollWidth,
    `Débordement horizontal (${label}) : scrollWidth=${metrics.scrollWidth}, clientWidth=${metrics.clientWidth}`
  ).toBeLessThanOrEqual(metrics.clientWidth);
}

async function assertNoBrowserStorageTokens(page: Page) {
  const counts = await page.evaluate(() => ({
    local: window.localStorage.length,
    session: window.sessionStorage.length,
  }));
  expect(counts.local).toBe(0);
  expect(counts.session).toBe(0);
}

test.describe("Intégration réelle Next.js ↔ Spring Boot (mode opaque par défaut)", () => {
  test("STUDENT : erreur 401, connexion réelle, /me, refus serveur 403 sur /admin sans fermer session, déconnexion et invalidation du jeton", async ({
    page,
    request,
  }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto("/login");

    await expect(page.getByTestId("demo-access-panel")).toHaveCount(0);
    await maybeCapture(page, "ui02-real-login-1440.png");

    // 1) Mauvais identifiants -> vrai 401 Spring Boot
    await page.getByLabel("Adresse e-mail", { exact: true }).fill(ACCOUNTS.student.email);
    await page.getByLabel("Mot de passe", { exact: true }).fill("WrongPassword999!");
    const badLoginRespPromise = page.waitForResponse(
      (res) => res.url().includes("/api/auth/login") && res.request().method() === "POST"
    );
    await page.getByRole("button", { name: "Se connecter" }).click();
    const badLoginResp = await badLoginRespPromise;
    expect(badLoginResp.status()).toBe(401);
    await expect(page.getByTestId("login-error-banner")).toContainText(
      "Adresse e-mail ou mot de passe incorrect."
    );

    // 2) Connexion réelle STUDENT
    await page.getByLabel("Mot de passe", { exact: true }).fill(ACCOUNTS.student.password);
    const okLoginRespPromise = page.waitForResponse(
      (res) => res.url().includes("/api/auth/login") && res.request().method() === "POST"
    );
    await page.getByRole("button", { name: "Se connecter" }).click();
    const okLoginResp = await okLoginRespPromise;
    expect(okLoginResp.status()).toBe(200);

    await expect(page).toHaveURL(/\/$/);
    await expect(page.getByTestId("sidebar-user-name")).toHaveText(ACCOUNTS.student.expectedName);
    await expect(page.getByTestId("sidebar-user-role")).toHaveText(ACCOUNTS.student.expectedRole);
    await expect(page.getByRole("link", { name: "Administration", exact: true })).toHaveCount(0);
    await expect(page.getByTestId("api-reservations-unavailable")).toBeVisible();
    await assertNoBrowserStorageTokens(page);

    // 3) Appel réel GET /api/auth/me -> HTTP 200
    const meRespPromise = page.waitForResponse((res) => res.url().includes("/api/auth/me"));
    await page.getByRole("button", { name: /Vérifier la session/ }).click();
    const meResp = await meRespPromise;
    expect(meResp.status()).toBe(200);
    await expect(page.getByTestId("me-verification-feedback")).toContainText("Étudiant Démo");
    await maybeCapture(page, "ui02-real-home-student-1440.png");

    // 4) Rechargement complet en mode opaque -> redirection /login?next=%2Fadmin puis connexion STUDENT -> vrai 403 serveur sur /admin
    await page.goto("/admin");
    await expect(page).toHaveURL(/\/login\?next=%2Fadmin/);

    await page.getByLabel("Adresse e-mail", { exact: true }).fill(ACCOUNTS.student.email);
    await page.getByLabel("Mot de passe", { exact: true }).fill(ACCOUNTS.student.password);
    const secondLoginRespPromise = page.waitForResponse(
      (res) => res.url().includes("/api/auth/login") && res.request().method() === "POST"
    );
    const adminProbePromise = page.waitForResponse((res) => res.url().includes("/api/admin/rooms"));
    await page.getByRole("button", { name: "Se connecter" }).click();
    const secondLoginResp = await secondLoginRespPromise;
    expect(secondLoginResp.status()).toBe(200);
    const loginPayload = (await secondLoginResp.json()) as { token: string };
    const capturedToken = loginPayload.token;
    expect(capturedToken.length).toBeGreaterThan(10);
    const adminProbe = await adminProbePromise;
    expect(adminProbe.status()).toBe(403);

    await expect(page).toHaveURL(/\/admin$/);
    await expect(page.getByTestId("access-denied-view")).toBeVisible();
    await expect(page.getByText("403 · Accès refusé")).toBeVisible();
    await maybeCapture(page, "ui02-real-admin-403-student-1440.png");

    // La session reste active après le 403 : retour à l'accueil toujours connecté !
    await page.getByRole("link", { name: "Retour à l'accueil" }).click();
    await expect(page).toHaveURL(/\/$/);
    await expect(page.getByTestId("sidebar-user-name")).toHaveText(ACCOUNTS.student.expectedName);

    // 5) Déconnexion serveur (POST /api/auth/logout -> 204) + invalidation réelle de l'ancien jeton
    const logoutRespPromise = page.waitForResponse(
      (res) => res.url().includes("/api/auth/logout") && res.request().method() === "POST"
    );
    await page.getByRole("button", { name: "Déconnexion" }).click();
    const logoutResp = await logoutRespPromise;
    expect(logoutResp.status()).toBe(204);
    await expect(page).toHaveURL(/\/login$/);

    // L'ancien jeton (capturé avant logout) est désormais refusé par Spring Boot (401)
    const oldTokenCheck = await request.get("/api/auth/me", {
      headers: { Authorization: `Bearer ${capturedToken}` },
    });
    expect(oldTokenCheck.status()).toBe(401);

    // Retour sur une page protégée -> redirigé vers /login
    await page.goto("/");
    await expect(page).toHaveURL(/\/login/);
  });

  test("STAFF : connexion réelle, absence de menu admin et vrai refus 403 serveur sur /admin", async ({
    page,
  }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto("/admin");
    await expect(page).toHaveURL(/\/login\?next=%2Fadmin/);

    await page.getByLabel("Adresse e-mail", { exact: true }).fill(ACCOUNTS.staff.email);
    await page.getByLabel("Mot de passe", { exact: true }).fill(ACCOUNTS.staff.password);
    const adminProbePromise = page.waitForResponse((res) => res.url().includes("/api/admin/rooms"));
    await page.getByRole("button", { name: "Se connecter" }).click();
    const adminProbe = await adminProbePromise;
    expect(adminProbe.status()).toBe(403);

    await expect(page.getByTestId("access-denied-view")).toBeVisible();
    await expect(page.getByTestId("sidebar-user-name")).toHaveText(ACCOUNTS.staff.expectedName);
    await expect(page.getByTestId("sidebar-user-role")).toHaveText(ACCOUNTS.staff.expectedRole);
    await expect(page.getByRole("link", { name: "Administration" })).toHaveCount(0);

    await page.getByRole("button", { name: "Déconnexion" }).click();
    await expect(page).toHaveURL(/\/login$/);
  });

  test("ADMIN : connexion réelle, menu Administration visible, HTTP 200 serveur et responsive 360/768/1440 px", async ({
    page,
  }) => {
    const viewports = [
      { name: "desktop-1440", width: 1440, height: 900 },
      { name: "tablet-768", width: 768, height: 1024 },
      { name: "mobile-360", width: 360, height: 800 },
    ] as const;

    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto("/login");
    await page.getByLabel("Adresse e-mail", { exact: true }).fill(ACCOUNTS.admin.email);
    await page.getByLabel("Mot de passe", { exact: true }).fill(ACCOUNTS.admin.password);
    await page.getByRole("button", { name: "Se connecter" }).click();

    await expect(page).toHaveURL(/\/$/);
    await expect(page.getByTestId("sidebar-user-name")).toHaveText(ACCOUNTS.admin.expectedName);
    await expect(page.getByTestId("sidebar-user-role")).toHaveText(ACCOUNTS.admin.expectedRole);
    await expect(page.getByRole("link", { name: "Administration", exact: true })).toBeVisible();

    const adminProbePromise = page.waitForResponse((res) => res.url().includes("/api/admin/rooms"));
    await page.getByRole("link", { name: "Administration", exact: true }).click();
    const adminProbe = await adminProbePromise;
    expect(adminProbe.status()).toBe(200);

    await expect(page).toHaveURL(/\/admin$/);
    await expect(page.getByTestId("admin-server-verified")).toBeVisible();
    await maybeCapture(page, "ui02-real-admin-200-1440.png");

    for (const vp of viewports) {
      await page.setViewportSize({ width: vp.width, height: vp.height });
      await assertNoHorizontalOverflow(page, `/admin real API @ ${vp.name}`);
      if (vp.name === "mobile-360") {
        await maybeCapture(page, "ui02-real-admin-200-360.png");
      }
    }

    await assertNoBrowserStorageTokens(page);
    await page.getByRole("button", { name: "Ouvrir le menu de navigation" }).click();
    await page.getByRole("button", { name: "Déconnexion" }).click();
    await expect(page).toHaveURL(/\/login$/);
  });
});
