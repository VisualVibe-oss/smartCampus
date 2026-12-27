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
    await expect(page.getByTestId("dashboard-personal-stats")).toBeVisible();
    await expect(page.getByTestId("dashboard-next-reservation")).toBeVisible();
    await assertNoBrowserStorageTokens(page);

    // 3) Appel réel GET /api/auth/me -> HTTP 200
    const meRespPromise = page.waitForResponse((res) => res.url().includes("/api/auth/me"));
    await page.getByRole("button", { name: /Vérifier la session/ }).click();
    const meResp = await meRespPromise;
    expect(meResp.status()).toBe(200);
    await expect(page.getByTestId("me-verification-feedback")).toContainText("Étudiant Démo");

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

    const oldTokenCheck = await request.get("/api/auth/me", {
      headers: { Authorization: `Bearer ${capturedToken}` },
    });
    expect(oldTokenCheck.status()).toBe(401);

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
    await expect(page.getByRole("link", { name: "Administration", exact: true })).toHaveCount(0);

    // STAFF accède normalement au catalogue réel des salles (GET /api/rooms -> 200)
    await page.getByRole("link", { name: "Catalogue des salles" }).click();
    await expect(page).toHaveURL(/\/rooms$/);
    await expect(page.getByTestId("rooms-result-count")).toContainText("10 salles actives");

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
    const mainNav = page.getByRole("navigation", { name: "Navigation principale" });
    await expect(mainNav.getByRole("link", { name: "Administration", exact: true })).toBeVisible();

    const adminProbePromise = page.waitForResponse((res) => res.url().includes("/api/admin/rooms"));
    await mainNav.getByRole("link", { name: "Administration", exact: true }).click();
    const adminProbe = await adminProbePromise;
    expect(adminProbe.status()).toBe(200);

    await expect(page).toHaveURL(/\/admin$/);
    await expect(page.getByTestId("admin-server-verified")).toBeVisible();

    for (const vp of viewports) {
      await page.setViewportSize({ width: vp.width, height: vp.height });
      await assertNoHorizontalOverflow(page, `/admin real API @ ${vp.name}`);
    }

    await assertNoBrowserStorageTokens(page);
    await page.getByRole("button", { name: "Ouvrir le menu de navigation" }).click();
    await page.getByRole("button", { name: "Déconnexion" }).click();
    await expect(page).toHaveURL(/\/login$/);
  });

  test("UI-03 Catalogue réel, filtres combinés, retour fiche, 3 états de disponibilité (chevauchement + adjacent 168 h) et responsive", async ({
    page,
    request,
  }) => {
    // Préparation isolée sur la base H2 jetable uniquement :
    // - récupère l'UUID de SCI-101 (active) et ADM-201 (désactivée) via l'API réelle
    // - crée UNE réservation de test sur SCI-101 [2027-06-01T08:00:00Z, 2027-06-08T08:00:00Z)
    //   afin de valider contre Spring Boot réel OCCUPIED (chevauchement) et AVAILABLE (adjacent)
    const adminLoginRes = await request.post("/api/auth/login", {
      data: { email: ACCOUNTS.admin.email, password: ACCOUNTS.admin.password },
    });
    expect(adminLoginRes.status()).toBe(200);
    const adminToken = ((await adminLoginRes.json()) as { token: string }).token;

    const adminRoomsRes = await request.get("/api/admin/rooms", {
      headers: { Authorization: `Bearer ${adminToken}` },
    });
    expect(adminRoomsRes.status()).toBe(200);
    const allRooms = (await adminRoomsRes.json()) as Array<{
      id: string;
      code: string;
      active: boolean;
    }>;
    const sci101 = allRooms.find((r) => r.code === "SCI-101");
    const adm201 = allRooms.find((r) => r.code === "ADM-201" && !r.active);
    expect(sci101).toBeDefined();
    expect(adm201).toBeDefined();

    const seedRes = await request.post("/api/reservations", {
      headers: { Authorization: `Bearer ${adminToken}` },
      data: { roomId: sci101!.id, startAt: "2027-06-01T08:00:00Z" },
    });
    expect([201, 409]).toContain(seedRes.status());

    // Déconnecte le jeton de préparation
    await request.post("/api/auth/logout", {
      headers: { Authorization: `Bearer ${adminToken}` },
    });

    // Parcours navigateur réel en tant que STUDENT
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto("/login");
    await page.getByLabel("Adresse e-mail", { exact: true }).fill(ACCOUNTS.student.email);
    await page.getByLabel("Mot de passe", { exact: true }).fill(ACCOUNTS.student.password);
    await page.getByRole("button", { name: "Se connecter" }).click();
    await expect(page).toHaveURL(/\/$/);

    // Ouvre le catalogue par lien interne Next.js (conserve la session en mémoire)
    const initialRoomsPromise = page.waitForResponse(
      (res) => res.url().endsWith("/api/rooms") && res.status() === 200
    );
    await page.getByRole("link", { name: "Trouver une salle" }).click();
    await initialRoomsPromise;
    await expect(page).toHaveURL(/\/rooms$/);

    // 10 salles actives, aucune salle désactivée (ADM-201 / INFO-201 absentes)
    await expect(page.getByTestId("rooms-result-count")).toContainText("10 salles actives");
    await expect(page.getByTestId("room-card-ADM-101")).toBeVisible();
    await expect(page.getByTestId("room-card-SCI-301")).toBeVisible();
    await expect(page.getByTestId("room-card-ADM-201")).toHaveCount(0);
    await expect(page.getByTestId("room-card-INFO-201")).toHaveCount(0);

    // Filtres combinés : bâtiment Sciences + capacité min 35 + équipement Projecteur
    await page.getByLabel("Bâtiment", { exact: true }).selectOption("Sciences");
    await page.getByLabel("Capacité minimale", { exact: true }).fill("35");
    await page.getByLabel("Équipement", { exact: true }).selectOption({ label: "Projecteur" });
    await page.getByRole("button", { name: "Filtrer" }).click();

    await expect(page.getByTestId("rooms-result-count")).toContainText("2 salles actives");
    await expect(page.getByTestId("room-card-SCI-101")).toBeVisible();
    await expect(page.getByTestId("room-card-SCI-301")).toBeVisible();
    await expect(page.getByTestId("room-card-ADM-101")).toHaveCount(0);
    await maybeCapture(page, "ui03-real-catalogue-filtered-1440.png");

    // Accès fiche SCI-101 + retour au catalogue en conservant les filtres
    await page
      .getByTestId("room-card-SCI-101")
      .getByRole("link", { name: "Voir la fiche et la disponibilité" })
      .click();
    await expect(page).toHaveURL(new RegExp(`/rooms/${sci101!.id}`));
    await expect(page.getByTestId("room-detail-card")).toContainText("Salle de cours Lavoisier");
    await expect(page.getByTestId("room-detail-equipments")).toContainText("Projecteur");
    await expect(page.getByText(/ne bloque pas le créneau/i)).toBeVisible();

    // 1) Chevauchement réel [2027-06-03, 2027-06-10) vs [2027-06-01, 2027-06-08) -> OCCUPIED
    await page.getByLabel("Date de début").fill("2027-06-03");
    await page.getByLabel("Heure de début").fill("10:00");
    await page.getByLabel("Fuseau horaire explicite").selectOption("Z");
    const occPromise = page.waitForResponse(
      (res) => res.url().includes("/availability?") && res.status() === 200
    );
    await page.getByTestId("check-availability-btn").click();
    await occPromise;
    await expect(page.getByTestId("availability-result-box")).toContainText("Occupée");
    await maybeCapture(page, "ui03-real-room-occupied-1440.png");

    // 2) Créneau adjacent exact [2027-06-08T08:00:00Z, 2027-06-15T08:00:00Z) -> efface l'ancien résultat puis AVAILABLE
    await page.getByLabel("Date de début").fill("2027-06-08");
    await expect(page.getByTestId("availability-result-box")).toHaveCount(0);
    await page.getByLabel("Heure de début").fill("08:00");
    const availPromise = page.waitForResponse(
      (res) => res.url().includes("/availability?") && res.status() === 200
    );
    await page.getByTestId("check-availability-btn").click();
    await availPromise;
    await expect(page.getByTestId("availability-result-box")).toContainText("Disponible (libre)");
    await expect(page.getByTestId("availability-end")).toContainText("15 juin 2027");
    await maybeCapture(page, "ui03-real-room-available-1440.png");

    // 3) Date passée -> erreur de validation explicite
    await page.getByLabel("Date de début").fill("2020-01-01");
    await page.getByTestId("check-availability-btn").click();
    await expect(page.getByTestId("availability-error-banner")).toContainText("futur");

    // Retour au catalogue -> les filtres Sciences + 35 + Projecteur sont conservés !
    await page.getByTestId("back-to-catalogue").click();
    await expect(page).toHaveURL(/\/rooms\?.*building=Sciences/);
    await expect(page.getByLabel("Bâtiment")).toHaveValue("Sciences");
    await expect(page.getByLabel("Capacité minimale")).toHaveValue("35");
    await expect(page.getByTestId("rooms-result-count")).toContainText("2 salles actives");

    // Recherche vide + réinitialisation (validation clavier Entrée)
    const nameInput = page.getByLabel("Nom de salle");
    await nameInput.fill("IntrouvableXYZ");
    await nameInput.press("Enter");
    await expect(page.getByText("Aucune salle ne correspond à ces critères")).toBeVisible();
    await page.getByRole("button", { name: "Réinitialiser les filtres" }).first().click();
    await expect(page.getByTestId("rooms-result-count")).toContainText("10 salles actives");

    // Vérification responsive 360 / 768 / 1440 px sur /rooms
    for (const vp of [
      { name: "mobile-360", width: 360, height: 800 },
      { name: "tablet-768", width: 768, height: 1024 },
      { name: "desktop-1440", width: 1440, height: 900 },
    ] as const) {
      await page.setViewportSize({ width: vp.width, height: vp.height });
      await assertNoHorizontalOverflow(page, `/rooms real API @ ${vp.name}`);
      if (vp.name === "mobile-360") {
        await maybeCapture(page, "ui03-real-catalogue-mobile-360.png");
      }
    }

    // 4) Salle désactivée (ADM-201) -> accès par lien direct protégé -> connexion -> fiche Désactivée + UNAVAILABLE confirmé par Spring Boot
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto(`/rooms/${adm201!.id}`);
    await expect(page).toHaveURL(new RegExp(`/login\\?next=%2Frooms%2F${adm201!.id}`));
    await page.getByLabel("Adresse e-mail", { exact: true }).fill(ACCOUNTS.student.email);
    await page.getByLabel("Mot de passe", { exact: true }).fill(ACCOUNTS.student.password);
    await page.getByRole("button", { name: "Se connecter" }).click();
    await expect(page).toHaveURL(new RegExp(`/rooms/${adm201!.id}$`));
    await expect(page.getByTestId("room-inactive-banner")).toBeVisible();
    await page.getByLabel("Date de début").fill("2027-06-15");
    await page.getByLabel("Heure de début").fill("08:00");
    const unavailPromise = page.waitForResponse(
      (res) => res.url().includes("/availability?") && res.status() === 200
    );
    await page.getByTestId("check-availability-btn").click();
    await unavailPromise;
    await expect(page.getByTestId("availability-result-box")).toContainText(
      "Indisponible (désactivée)"
    );
    await maybeCapture(page, "ui03-real-room-unavailable-1440.png");

    await assertNoBrowserStorageTokens(page);
    await page.getByRole("button", { name: "Déconnexion" }).click();
    await expect(page).toHaveURL(/\/login$/);
  });

  test("UI-04 Parcours complet réservations réelles : création 168 h, adjacent, conflit concurrent 409, dashboard, Mes réservations, annulation, libération de créneau, isolation 2 comptes et responsive", async ({
    page,
    request,
  }) => {
    // Récupère l'UUID réel de SCI-101 et ADM-201 via l'API
    const adminLoginRes = await request.post("/api/auth/login", {
      data: { email: ACCOUNTS.admin.email, password: ACCOUNTS.admin.password },
    });
    expect(adminLoginRes.status()).toBe(200);
    const adminToken = ((await adminLoginRes.json()) as { token: string }).token;

    const adminRoomsRes = await request.get("/api/admin/rooms", {
      headers: { Authorization: `Bearer ${adminToken}` },
    });
    expect(adminRoomsRes.status()).toBe(200);
    const allRooms = (await adminRoomsRes.json()) as Array<{
      id: string;
      code: string;
      active: boolean;
    }>;
    const sci101 = allRooms.find((r) => r.code === "SCI-101");
    expect(sci101).toBeDefined();
    await request.post("/api/auth/logout", {
      headers: { Authorization: `Bearer ${adminToken}` },
    });

    // 1) Connexion STUDENT et création d'une réservation réelle de 168 h depuis la fiche SCI-101
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto("/login");
    await page.getByLabel("Adresse e-mail", { exact: true }).fill(ACCOUNTS.student.email);
    await page.getByLabel("Mot de passe", { exact: true }).fill(ACCOUNTS.student.password);
    await page.getByRole("button", { name: "Se connecter" }).click();
    await expect(page).toHaveURL(/\/$/);

    await page.getByRole("link", { name: "Trouver une salle" }).click();
    await expect(page).toHaveURL(/\/rooms$/);
    await page
      .getByTestId("room-card-SCI-101")
      .getByRole("link", { name: "Voir la fiche et la disponibilité" })
      .click();
    await expect(page).toHaveURL(new RegExp(`/rooms/${sci101!.id}`));

    // Créneau A : [2027-08-02T08:00:00Z, 2027-08-09T08:00:00Z)
    await page.getByLabel("Date de début").fill("2027-08-02");
    await page.getByLabel("Heure de début").fill("08:00");
    await page.getByLabel("Fuseau horaire explicite").selectOption("Z");
    await expect(page.getByTestId("preview-end")).toContainText("9 août 2027");

    await page.getByTestId("check-availability-btn").click();
    await expect(page.getByTestId("availability-result-box")).toContainText("Disponible (libre)");

    await page.getByTestId("open-booking-modal-btn").click();
    const bookingDialog = page.getByRole("dialog");
    await expect(bookingDialog).toContainText("Confirmer la réservation");
    await expect(bookingDialog).toContainText("168 heures écoulées");

    const createReqPromise = page.waitForRequest(
      (req) => req.url().endsWith("/api/reservations") && req.method() === "POST"
    );
    const createResPromise = page.waitForResponse(
      (res) => res.url().endsWith("/api/reservations") && res.request().method() === "POST"
    );
    await page.getByTestId("confirm-booking-btn").click();

    const createReq = await createReqPromise;
    const rawPayload = JSON.parse(createReq.postData() ?? "{}") as Record<string, unknown>;
    expect(Object.keys(rawPayload).sort()).toEqual(["roomId", "startAt"]);
    expect(rawPayload).toEqual({
      roomId: sci101!.id,
      startAt: "2027-08-02T08:00:00Z",
    });

    const createRes = await createResPromise;
    expect(createRes.status()).toBe(201);
    const createdA = (await createRes.json()) as {
      id: string;
      startAt: string;
      endAt: string;
      status: string;
    };
    expect(createdA.status).toBe("CONFIRMED");
    expect(Date.parse(createdA.endAt) - Date.parse(createdA.startAt)).toBe(168 * 60 * 60 * 1000);

    await expect(page.getByTestId("booking-success-banner")).toContainText(
      "Réservation confirmée pour SCI-101"
    );
    // Disponibilité automatiquement rafraîchie en Occupée
    await expect(page.getByTestId("availability-result-box")).toContainText("Occupée");
    await maybeCapture(page, "ui04-real-room-booked-1440.png");

    // 2) Créneau adjacent exact [2027-08-09T08:00:00Z, 2027-08-16T08:00:00Z) -> accepté (201)
    await page.getByLabel("Date de début").fill("2027-08-09");
    await page.getByLabel("Heure de début").fill("08:00");
    await page.getByTestId("check-availability-btn").click();
    await expect(page.getByTestId("availability-result-box")).toContainText("Disponible (libre)");
    await page.getByTestId("open-booking-modal-btn").click();
    const adjacentResPromise = page.waitForResponse(
      (res) => res.url().endsWith("/api/reservations") && res.request().method() === "POST"
    );
    await page.getByTestId("confirm-booking-btn").click();
    const adjacentRes = await adjacentResPromise;
    expect(adjacentRes.status()).toBe(201);
    const createdAdjacent = (await adjacentRes.json()) as { id: string };

    // 3) Tableau de bord réel (/) : statistiques personnelles et prochaine réservation
    await page.getByRole("link", { name: "Accueil" }).first().click();
    await expect(page).toHaveURL(/\/$/);
    await expect(page.getByTestId("dashboard-next-reservation")).toContainText("Salle SCI-101");
    await expect(page.getByTestId("dash-stat-active")).toHaveText("2");
    await maybeCapture(page, "ui04-real-dashboard-1440.png");

    for (const vp of [
      { name: "mobile-360", width: 360, height: 800 },
      { name: "tablet-768", width: 768, height: 1024 },
      { name: "desktop-1440", width: 1440, height: 900 },
    ] as const) {
      await page.setViewportSize({ width: vp.width, height: vp.height });
      await assertNoHorizontalOverflow(page, `/ dashboard UI-04 @ ${vp.name}`);
      if (vp.name === "mobile-360") {
        await maybeCapture(page, "ui04-real-dashboard-360.png");
      }
    }

    // 4) Page Mes réservations (/reservations) : consultation, filtres, responsive et annulation réelle
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.getByRole("link", { name: "Mes réservations" }).first().click();
    await expect(page).toHaveURL(/\/reservations$/);
    await expect(page.getByTestId(`my-res-row-${createdA.id}`)).toBeVisible();
    await expect(page.getByTestId(`my-res-row-${createdAdjacent.id}`)).toBeVisible();
    await maybeCapture(page, "ui04-real-reservations-1440.png");

    for (const vp of [
      { name: "mobile-360", width: 360, height: 800 },
      { name: "tablet-768", width: 768, height: 1024 },
      { name: "desktop-1440", width: 1440, height: 900 },
    ] as const) {
      await page.setViewportSize({ width: vp.width, height: vp.height });
      await assertNoHorizontalOverflow(page, `/reservations UI-04 @ ${vp.name}`);
      if (vp.name === "mobile-360") {
        await maybeCapture(page, "ui04-real-reservations-360.png");
      }
    }

    // Annule la réservation A (2027-08-02) via la modale de confirmation
    await page.setViewportSize({ width: 1440, height: 900 });
    await page
      .getByTestId(`my-res-row-${createdA.id}`)
      .getByRole("button", { name: "Annuler" })
      .click();
    const cancelResPromise = page.waitForResponse(
      (res) =>
        res.url().includes(`/api/reservations/${createdA.id}/cancel`) &&
        res.request().method() === "PATCH"
    );
    await page.getByTestId("confirm-cancel-btn").click();
    const cancelRes = await cancelResPromise;
    expect(cancelRes.status()).toBe(200);

    await expect(page.getByTestId("reservations-feedback")).toContainText("annulée");
    await expect(page.getByTestId(`my-res-row-${createdA.id}`)).toContainText("Annulée");
    await expect(page.getByTestId("kpi-active-count")).toHaveText("1");

    // 5) Contrôle réel de propriété (STAFF -> 403 sur annulation d'autrui) + conflit concurrent réel (1×201, 1×409)
    const [studentApiLogin, staffApiLogin] = await Promise.all([
      request.post("/api/auth/login", {
        data: { email: ACCOUNTS.student.email, password: ACCOUNTS.student.password },
      }),
      request.post("/api/auth/login", {
        data: { email: ACCOUNTS.staff.email, password: ACCOUNTS.staff.password },
      }),
    ]);
    const studentApiToken = ((await studentApiLogin.json()) as { token: string }).token;
    const staffApiToken = ((await staffApiLogin.json()) as { token: string }).token;

    // STAFF ne peut pas annuler la réservation de STUDENT -> HTTP 403
    const forbiddenCancelRes = await request.patch(
      `/api/reservations/${createdAdjacent.id}/cancel`,
      { headers: { Authorization: `Bearer ${staffApiToken}` } }
    );
    expect(forbiddenCancelRes.status()).toBe(403);

    // Deux réservations réellement concurrentes sur le même créneau [2027-09-01, +168 h) -> exactement 1×201 et 1×409
    const [raceStudent, raceStaff] = await Promise.all([
      request.post("/api/reservations", {
        headers: { Authorization: `Bearer ${studentApiToken}` },
        data: { roomId: sci101!.id, startAt: "2027-09-01T08:00:00Z" },
      }),
      request.post("/api/reservations", {
        headers: { Authorization: `Bearer ${staffApiToken}` },
        data: { roomId: sci101!.id, startAt: "2027-09-01T08:00:00Z" },
      }),
    ]);
    expect([raceStudent.status(), raceStaff.status()].sort((a, b) => a - b)).toEqual([201, 409]);

    await Promise.all([
      request.post("/api/auth/logout", { headers: { Authorization: `Bearer ${studentApiToken}` } }),
      request.post("/api/auth/logout", { headers: { Authorization: `Bearer ${staffApiToken}` } }),
    ]);

    // 6) Déconnexion STUDENT -> connexion STAFF : isolation totale + reprise du créneau libéré (2027-08-02)
    await page.getByRole("button", { name: "Déconnexion" }).click();
    await expect(page).toHaveURL(/\/login$/);

    await page.getByLabel("Adresse e-mail", { exact: true }).fill(ACCOUNTS.staff.email);
    await page.getByLabel("Mot de passe", { exact: true }).fill(ACCOUNTS.staff.password);
    await page.getByRole("button", { name: "Se connecter" }).click();
    await expect(page).toHaveURL(/\/$/);

    // STAFF ne voit aucune réservation de STUDENT sur /reservations
    await page.getByRole("link", { name: "Mes réservations" }).first().click();
    await expect(page).toHaveURL(/\/reservations$/);
    await expect(page.getByTestId(`my-res-row-${createdA.id}`)).toHaveCount(0);
    await expect(page.getByTestId(`my-res-row-${createdAdjacent.id}`)).toHaveCount(0);

    // Le créneau annulé par STUDENT (2027-08-02) est bien libéré et réservable par STAFF !
    await page.getByRole("link", { name: "Catalogue des salles" }).click();
    await page
      .getByTestId("room-card-SCI-101")
      .getByRole("link", { name: "Voir la fiche et la disponibilité" })
      .click();
    await page.getByLabel("Date de début").fill("2027-08-02");
    await page.getByLabel("Heure de début").fill("08:00");
    await page.getByTestId("check-availability-btn").click();
    await expect(page.getByTestId("availability-result-box")).toContainText("Disponible (libre)");
    await page.getByTestId("open-booking-modal-btn").click();
    const staffBookPromise = page.waitForResponse(
      (res) => res.url().endsWith("/api/reservations") && res.request().method() === "POST"
    );
    await page.getByTestId("confirm-booking-btn").click();
    const staffBookRes = await staffBookPromise;
    expect(staffBookRes.status()).toBe(201);

    await assertNoBrowserStorageTokens(page);
    await page.getByRole("button", { name: "Déconnexion" }).click();
    await expect(page).toHaveURL(/\/login$/);
  });

  test("UI-05 Administration réelle : RBAC, équipements (CRUD + 409), salles (création, PATCH minimal, désactivation/réactivation + maintien réservation), réservations (filtres + révocation visible titulaire + libération créneau) et responsive", async ({
    page,
    request,
  }) => {
    // Dates relatives dans le futur (aucune date fixe périmée)
    const futureDate = new Date(Date.now() + 120 * 24 * 60 * 60 * 1000);
    futureDate.setUTCHours(10, 0, 0, 0);
    const pad = (n: number) => String(n).padStart(2, "0");
    const dateStr = `${futureDate.getUTCFullYear()}-${pad(futureDate.getUTCMonth() + 1)}-${pad(
      futureDate.getUTCDate()
    )}`;
    const startAtIso = `${dateStr}T10:00:00Z`;
    const uniqueSuffix = String(Date.now()).slice(-4);
    const eqInitialName = `Oscilloscope UI05 ${uniqueSuffix}`;
    const eqRenamedName = `Oscilloscope Pro ${uniqueSuffix}`;
    const roomCode = `UI05-${uniqueSuffix}`;

    // 1) Vérification RBAC serveur : STUDENT lit GET /api/equipment (200) mais est refusé (403) sur écritures et /api/admin/**
    const studentLoginRes = await request.post("/api/auth/login", {
      data: { email: ACCOUNTS.student.email, password: ACCOUNTS.student.password },
    });
    expect(studentLoginRes.status()).toBe(200);
    const studentToken = ((await studentLoginRes.json()) as { token: string }).token;

    const studentEqGet = await request.get("/api/equipment", {
      headers: { Authorization: `Bearer ${studentToken}` },
    });
    expect(studentEqGet.status()).toBe(200);
    const studentEqPost = await request.post("/api/equipment", {
      headers: { Authorization: `Bearer ${studentToken}` },
      data: { name: "Interdit" },
    });
    expect(studentEqPost.status()).toBe(403);
    const studentAdminRes = await request.get("/api/admin/reservations", {
      headers: { Authorization: `Bearer ${studentToken}` },
    });
    expect(studentAdminRes.status()).toBe(403);

    // 2) Connexion ADMIN dans le navigateur -> /admin
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto("/login");
    await page.getByLabel("Adresse e-mail", { exact: true }).fill(ACCOUNTS.admin.email);
    await page.getByLabel("Mot de passe", { exact: true }).fill(ACCOUNTS.admin.password);
    await page.getByRole("button", { name: "Se connecter" }).click();
    await expect(page).toHaveURL(/\/$/);

    await page
      .getByRole("navigation", { name: "Navigation principale" })
      .getByRole("link", { name: "Administration", exact: true })
      .click();
    await expect(page).toHaveURL(/\/admin$/);
    await expect(page.getByTestId("admin-server-verified")).toHaveText("Espace administrateur");
    // Aucun message technique sur le raccordement API ni badge HTTP 200
    await expect(page.getByText(/HTTP 200/)).toHaveCount(0);
    await expect(page.getByText(/Authentification raccordée/)).toHaveCount(0);
    // Toutes les salles actives ET désactivées (ADM-201) sont visibles en administration
    await expect(page.getByTestId("admin-room-row-SCI-101")).toBeVisible();
    await expect(page.getByTestId("admin-room-row-ADM-201")).toBeVisible();

    // Contrôle géométrique Salles à 1440 px : « Administration » et « Informatique » restent sur 1 ligne sans coupure en milieu de mot
    const buildingMetrics1440 = await page.evaluate(() => {
      const rows = Array.from(document.querySelectorAll<HTMLTableRowElement>(".admin-rooms-table tbody tr"));
      return rows
        .map((row) => {
          const cell = row.cells[1];
          if (!cell) return null;
          const range = document.createRange();
          range.selectNodeContents(cell);
          const lineRects = Array.from(range.getClientRects()).filter((r) => r.width > 0 && r.height > 0);
          const distinctTops = new Set(lineRects.map((r) => Math.round(r.top)));
          return {
            text: cell.textContent?.trim() ?? "",
            lineCount: distinctTops.size,
            scrollWidth: cell.scrollWidth,
            clientWidth: cell.clientWidth,
          };
        })
        .filter((x): x is NonNullable<typeof x> => x !== null && ["Administration", "Informatique"].includes(x.text));
    });
    expect(buildingMetrics1440.length).toBeGreaterThan(0);
    for (const cell of buildingMetrics1440) {
      expect(cell.scrollWidth, `Débordement cellule bâtiment ${cell.text}`).toBeLessThanOrEqual(
        cell.clientWidth + 1
      );
      expect(cell.lineCount, `Coupure multi-ligne sur ${cell.text}`).toBe(1);
    }
    await maybeCapture(page, "ui05b-real-admin-rooms-1440.png");

    // 3) Onglet Équipements : création, doublon 409, renommage, conflit suppression 409 sur Projecteur
    await page.getByTestId("admin-tab-equipments").click();
    await expect(page.getByTestId("admin-add-equipment-btn")).toBeVisible();

    await page.getByTestId("admin-add-equipment-btn").click();
    await page.getByLabel("Nom de l'équipement").fill(eqInitialName);
    const createEqResPromise = page.waitForResponse(
      (res) => res.url().endsWith("/api/equipment") && res.request().method() === "POST"
    );
    await page.getByTestId("admin-eq-modal-submit").click();
    const createEqRes = await createEqResPromise;
    expect(createEqRes.status()).toBe(201);
    const createdEq = (await createEqRes.json()) as { id: string; name: string };
    await expect(page.getByTestId(`admin-eq-row-${createdEq.id}`)).toContainText(eqInitialName);

    // Doublon 409
    await page.getByTestId("admin-add-equipment-btn").click();
    await page.getByLabel("Nom de l'équipement").fill(eqInitialName);
    await page.getByTestId("admin-eq-modal-submit").click();
    await expect(page.getByTestId("admin-eq-modal-error")).toContainText("déjà ce nom");
    await page.getByRole("dialog").getByRole("button", { name: "Annuler" }).click();

    // Renommage PUT /api/equipment/{id}
    await page
      .getByTestId(`admin-eq-row-${createdEq.id}`)
      .getByRole("button", { name: "Renommer" })
      .click();
    await page.getByLabel("Nom de l'équipement").fill(eqRenamedName);
    await page.getByTestId("admin-eq-modal-submit").click();
    await expect(page.getByTestId(`admin-eq-row-${createdEq.id}`)).toContainText(eqRenamedName);
    await maybeCapture(page, "ui05b-real-admin-equipments-1440.png");

    // 4) Onglet Salles : création avec nouvel équipement, conflit suppression équipement 409, PATCH minimal, suppression équipement 204
    await page.getByTestId("admin-tab-rooms").click();
    await page.getByTestId("admin-add-room-btn").click();
    const createRoomDialog = page.getByRole("dialog");
    await createRoomDialog.getByLabel("Code salle").fill(roomCode);
    await createRoomDialog.getByLabel("Nom de la salle").fill("Salle Validation UI05");
    await createRoomDialog.getByLabel("Bâtiment").fill("Sciences");
    await createRoomDialog.getByLabel("Capacité").fill("24");
    await createRoomDialog.getByLabel(eqRenamedName).check();

    const createRoomResPromise = page.waitForResponse(
      (res) => res.url().endsWith("/api/admin/rooms") && res.request().method() === "POST"
    );
    await page.getByTestId("admin-room-modal-submit").click();
    const createRoomRes = await createRoomResPromise;
    expect(createRoomRes.status()).toBe(201);
    const createdRoom = (await createRoomRes.json()) as { id: string; code: string };
    await expect(page.getByTestId(`admin-room-row-${roomCode}`)).toBeVisible();

    // Conflit suppression 409 tant que l'équipement est associé à la salle créée
    await page.getByTestId("admin-tab-equipments").click();
    await page
      .getByTestId(`admin-eq-row-${createdEq.id}`)
      .getByRole("button", { name: "Supprimer" })
      .click();
    await page.getByTestId("admin-confirm-delete-eq-btn").click();
    await expect(page.getByTestId("admin-eq-delete-error")).toContainText("associé à une salle");
    await page.getByRole("dialog").getByRole("button", { name: "Annuler" }).click();

    // PATCH partiel minimal sur la salle : capacity 24 -> 36 et equipmentIds: []
    await page.getByTestId("admin-tab-rooms").click();
    await page
      .getByTestId(`admin-room-row-${roomCode}`)
      .getByRole("button", { name: "Modifier" })
      .click();
    const editRoomDialog = page.getByRole("dialog");
    await editRoomDialog.getByLabel("Capacité").fill("36");
    await editRoomDialog.getByLabel(eqRenamedName).uncheck();

    const patchReqPromise = page.waitForRequest(
      (req) => req.url().endsWith(`/api/admin/rooms/${createdRoom.id}`) && req.method() === "PATCH"
    );
    const patchResPromise = page.waitForResponse(
      (res) => res.url().endsWith(`/api/admin/rooms/${createdRoom.id}`) && res.request().method() === "PATCH"
    );
    await page.getByTestId("admin-room-modal-submit").click();
    const patchReq = await patchReqPromise;
    expect(JSON.parse(patchReq.postData() ?? "{}")).toEqual({
      capacity: 36,
      equipmentIds: [],
    });
    expect((await patchResPromise).status()).toBe(200);
    await expect(page.getByTestId(`admin-room-row-${roomCode}`)).toContainText("36 places");

    // Maintenant que l'équipement n'est plus associé, sa suppression réussit (204)
    await page.getByTestId("admin-tab-equipments").click();
    await page
      .getByTestId(`admin-eq-row-${createdEq.id}`)
      .getByRole("button", { name: "Supprimer" })
      .click();
    await page.getByTestId("admin-confirm-delete-eq-btn").click();
    await expect(page.getByTestId(`admin-eq-row-${createdEq.id}`)).toHaveCount(0);

    // 5) STUDENT réserve la salle UI05-9xx, puis ADMIN la désactive :
    //    - nouvelle réservation bloquée (400),
    //    - réservation confirmée existante CONSERVÉE,
    //    - réactivation rétablit la visibilité dans le catalogue
    const studentBookRes = await request.post("/api/reservations", {
      headers: { Authorization: `Bearer ${studentToken}` },
      data: { roomId: createdRoom.id, startAt: startAtIso },
    });
    expect(studentBookRes.status()).toBe(201);
    const studentReservation = (await studentBookRes.json()) as { id: string };

    await page.getByTestId("admin-tab-rooms").click();
    await page
      .getByTestId(`admin-room-row-${roomCode}`)
      .getByRole("button", { name: "Désactiver" })
      .click();
    await page.getByTestId("admin-confirm-toggle-room-btn").click();
    await expect(page.getByTestId(`admin-room-row-${roomCode}`)).toContainText("Désactivée");

    // Nouvelle réservation sur la salle désactivée -> refusée (400)
    const blockedBookRes = await request.post("/api/reservations", {
      headers: { Authorization: `Bearer ${studentToken}` },
      data: {
        roomId: createdRoom.id,
        startAt: new Date(futureDate.getTime() + 14 * 24 * 60 * 60 * 1000).toISOString(),
      },
    });
    expect(blockedBookRes.status()).toBe(400);

    // Réservation existante conservée CONFIRMED
    const existingResCheck = await request.get(`/api/reservations/${studentReservation.id}`, {
      headers: { Authorization: `Bearer ${studentToken}` },
    });
    expect(existingResCheck.status()).toBe(200);
    expect(((await existingResCheck.json()) as { status: string }).status).toBe("CONFIRMED");

    // Réactivation -> réapparaît dans GET /api/rooms + bannière de succès qui doit disparaître au changement d'onglet
    await page
      .getByTestId(`admin-room-row-${roomCode}`)
      .getByRole("button", { name: "Réactiver" })
      .click();
    await page.getByTestId("admin-confirm-toggle-room-btn").click();
    await expect(page.getByTestId(`admin-room-row-${roomCode}`)).toContainText("Active");
    await expect(page.getByTestId("admin-feedback")).toBeVisible();

    // 6) Onglet Réservations : bannière Salles effacée + filtres clairs + Filtres avancés Période + révocation visible titulaire
    await page.getByTestId("admin-tab-reservations").click();
    await expect(page.getByTestId("admin-feedback")).toHaveCount(0);

    await page.getByLabel("Salle").selectOption(createdRoom.id);
    await expect(page.getByTestId("admin-selected-room-hint")).toContainText(roomCode);
    await page.getByTestId("admin-res-filter-submit").click();
    await expect(page.getByTestId(`admin-res-row-${studentReservation.id}`)).toBeVisible();
    await maybeCapture(page, "ui05b-real-admin-reservations-1440.png");

    // Vue desktop des filtres avancés ouverts (Période + explication + Statut enregistré + Titulaire)
    await page.getByTestId("admin-res-advanced-toggle").click();
    await expect(page.getByLabel("Statut enregistré")).toBeVisible();
    await expect(
      page.getByText(/Les réservations terminées peuvent rester enregistrées comme confirmées/i)
    ).toBeVisible();
    await expect(page.getByText("Période", { exact: true })).toBeVisible();
    await expect(page.getByLabel("Date de début")).toBeVisible();
    await expect(page.getByLabel("Heure de début")).toBeVisible();
    await expect(page.getByLabel("Date de fin")).toBeVisible();
    await expect(page.getByLabel("Heure de fin")).toBeVisible();
    await expect(page.getByLabel("Fuseau horaire")).toBeVisible();
    await expect(
      page.getByText(/chevauchent la période choisie et exclut la borne de fin/i)
    ).toBeVisible();
    await maybeCapture(page, "ui05b-real-admin-filters-open-1440.png");
    await page.getByTestId("admin-res-advanced-toggle").click();

    await page
      .getByTestId(`admin-res-row-${studentReservation.id}`)
      .getByRole("button", { name: "Révoquer" })
      .click();
    // Vérifie le piège clavier Shift+Tab dans la modale de révocation
    await page.keyboard.press("Shift+Tab");
    const focusInRevokeDialog = await page.evaluate(() => {
      const d = document.querySelector('[role="dialog"]');
      return Boolean(d && d.contains(document.activeElement));
    });
    expect(focusInRevokeDialog).toBe(true);
    await page
      .getByRole("dialog")
      .getByLabel("Motif de révocation (facultatif)")
      .fill("Audit sécurité UI-05");
    const revokeResPromise = page.waitForResponse(
      (res) =>
        res.url().endsWith(`/api/admin/reservations/${studentReservation.id}/revoke`) &&
        res.request().method() === "PATCH"
    );
    await page.getByTestId("admin-confirm-revoke-btn").click();
    expect((await revokeResPromise).status()).toBe(200);
    await expect(page.getByTestId("admin-feedback")).toContainText(
      `Réservation révoquée pour Étudiant Démo. Le créneau de la salle ${roomCode} a été libéré.`
    );

    // La ligne préserve le nom du titulaire et bascule en Révoquée avec le motif
    const revokedRow = page.getByTestId(`admin-res-row-${studentReservation.id}`);
    await expect(revokedRow).toContainText("Révoquée");
    await expect(revokedRow).toContainText("Étudiant Démo");
    await expect(revokedRow).toContainText("Audit sécurité UI-05");

    // Vérifications géométriques & accessibilité à 360, 768 et 1440 px sur les 3 onglets
    const assertAdminTabsGeometry = async (vpLabel: string, isMobile: boolean) => {
      const tabChecks = await page.evaluate(() => {
        const vw = document.documentElement.clientWidth;
        const tablist = document.querySelector<HTMLElement>('[role="tablist"]');
        const listRect = tablist?.getBoundingClientRect();
        const tabs = Array.from(document.querySelectorAll<HTMLButtonElement>('[role="tab"]'));
        return tabs.map((tab) => {
          const rect = tab.getBoundingClientRect();
          const labelSpan = tab.querySelector("span");
          const spanRect = labelSpan?.getBoundingClientRect();
          return {
            text: tab.textContent?.trim() ?? "",
            left: rect.left,
            right: rect.right,
            height: rect.height,
            scrollWidth: tab.scrollWidth,
            clientWidth: tab.clientWidth,
            spanScrollWidth: labelSpan?.scrollWidth ?? 0,
            spanClientWidth: labelSpan?.clientWidth ?? 0,
            spanRight: spanRect?.right ?? rect.right,
            listRight: listRect?.right ?? vw,
            viewportWidth: vw,
          };
        });
      });

      expect(tabChecks.map((t) => t.text)).toEqual(["Salles", "Réservations", "Équipements"]);
      for (const tab of tabChecks) {
        expect(tab.left, `Onglet ${tab.text} hors bord gauche @ ${vpLabel}`).toBeGreaterThanOrEqual(0);
        expect(tab.right, `Onglet ${tab.text} dépasse viewport @ ${vpLabel}`).toBeLessThanOrEqual(
          tab.viewportWidth + 1
        );
        expect(tab.right, `Onglet ${tab.text} dépasse tablist @ ${vpLabel}`).toBeLessThanOrEqual(
          tab.listRight + 1
        );
        expect(tab.scrollWidth, `Onglet ${tab.text} tronqué @ ${vpLabel}`).toBeLessThanOrEqual(
          tab.clientWidth + 1
        );
        expect(
          tab.spanScrollWidth,
          `Libellé ${tab.text} tronqué @ ${vpLabel}`
        ).toBeLessThanOrEqual(tab.spanClientWidth + 1);
        if (isMobile) {
          expect(tab.height, `Zone tactile onglet ${tab.text} @ ${vpLabel}`).toBeGreaterThanOrEqual(
            44
          );
        }
      }
    };

    for (const vp of [
      { name: "mobile-360", width: 360, height: 800, isMobile: true },
      { name: "tablet-768", width: 768, height: 1024, isMobile: false },
      { name: "desktop-1440", width: 1440, height: 900, isMobile: false },
    ] as const) {
      await page.setViewportSize({ width: vp.width, height: vp.height });
      await assertAdminTabsGeometry(vp.name, vp.isMobile);
      await assertNoHorizontalOverflow(page, `/admin Réservations @ ${vp.name}`);

      // Vérifie qu'aucune heure (.time-nowrap, ex. "10 h 00") ne passe sur 2 lignes
      const timeHeights = await page.evaluate(() =>
        Array.from(document.querySelectorAll<HTMLElement>(".time-nowrap"))
          .filter((el) => el.getBoundingClientRect().height > 0)
          .map((el) => ({ text: el.textContent?.trim() ?? "", height: el.getBoundingClientRect().height }))
      );
      for (const item of timeHeights) {
        expect(item.height, `Heure coupée "${item.text}" @ ${vp.name}`).toBeLessThanOrEqual(28);
      }

      if (vp.name === "mobile-360") {
        // Sur mobile, filtres repliés par défaut avec indicateur du nombre d'actifs et résumé lisible
        const resToggle = page.getByTestId("admin-res-filters-toggle");
        await expect(resToggle).toBeVisible();
        await expect(resToggle).toHaveAttribute("aria-expanded", "false");
        await expect(resToggle).toContainText("Filtres (1 actif)");
        await expect(page.getByTestId("admin-res-collapsed-summary")).toContainText(roomCode);
        await maybeCapture(page, "ui05b-real-admin-reservations-360.png");

        // Déplie filtres + filtres avancés sur mobile pour vérifier l'ergonomie et capturer
        await resToggle.click();
        await page.getByTestId("admin-res-advanced-toggle").click();
        await assertNoHorizontalOverflow(page, "/admin Réservations filtres ouverts @ mobile-360");
        await maybeCapture(page, "ui05b-real-admin-filters-open-360.png");
        await page.getByTestId("admin-res-advanced-toggle").click();
        await resToggle.click();
      }

      // Navigation clavier des onglets (ArrowLeft -> Salles, puis ArrowRight -> Réservations -> Équipements)
      const resTab = page.getByTestId("admin-tab-reservations");
      await resTab.focus();
      await page.keyboard.press("ArrowLeft");
      await expect(page.getByTestId("admin-tab-rooms")).toHaveAttribute("aria-selected", "true");
      await assertNoHorizontalOverflow(page, `/admin Salles @ ${vp.name}`);
      if (vp.name === "mobile-360") {
        await maybeCapture(page, "ui05b-real-admin-rooms-360.png");
      }

      await page.keyboard.press("ArrowRight");
      await page.keyboard.press("ArrowRight");
      await expect(page.getByTestId("admin-tab-equipments")).toHaveAttribute("aria-selected", "true");
      await assertNoHorizontalOverflow(page, `/admin Équipements @ ${vp.name}`);
      if (vp.name === "mobile-360") {
        await maybeCapture(page, "ui05b-real-admin-equipments-360.png");
      }

      await page.keyboard.press("ArrowLeft");
      await expect(page.getByTestId("admin-tab-reservations")).toHaveAttribute("aria-selected", "true");
    }

    // 7) Côté titulaire (STUDENT) : voit la réservation Révoquée + motif ET le créneau est libéré (AVAILABLE)
    await request.post("/api/auth/logout", {
      headers: { Authorization: `Bearer ${studentToken}` },
    });
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.getByRole("button", { name: "Déconnexion" }).click();
    await expect(page).toHaveURL(/\/login$/);

    await page.getByLabel("Adresse e-mail", { exact: true }).fill(ACCOUNTS.student.email);
    await page.getByLabel("Mot de passe", { exact: true }).fill(ACCOUNTS.student.password);
    await page.getByRole("button", { name: "Se connecter" }).click();
    await expect(page).toHaveURL(/\/$/);

    await page.getByRole("link", { name: "Mes réservations" }).first().click();
    await expect(page.getByTestId(`my-res-row-${studentReservation.id}`)).toContainText("Révoquée");
    await expect(page.getByTestId(`my-res-row-${studentReservation.id}`)).toContainText(
      "Audit sécurité UI-05"
    );

    // Vérifie la libération réelle du créneau sur la fiche salle
    await page.getByRole("link", { name: "Catalogue des salles" }).click();
    await page
      .getByTestId(`room-card-${roomCode}`)
      .getByRole("link", { name: "Voir la fiche et la disponibilité" })
      .click();
    await page.getByLabel("Date de début").fill(dateStr);
    await page.getByLabel("Heure de début").fill("10:00");
    await page.getByLabel("Fuseau horaire explicite").selectOption("Z");
    await page.getByTestId("check-availability-btn").click();
    await expect(page.getByTestId("availability-result-box")).toContainText("Disponible (libre)");

    await assertNoBrowserStorageTokens(page);
    await page.getByRole("button", { name: "Déconnexion" }).click();
    await expect(page).toHaveURL(/\/login$/);
  });
});
