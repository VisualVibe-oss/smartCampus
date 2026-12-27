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
});
