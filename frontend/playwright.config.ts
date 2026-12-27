import { defineConfig, devices, type PlaywrightTestConfig } from "@playwright/test";

const DEV_PORT = Number(process.env.PLAYWRIGHT_DEV_PORT ?? 3010);
const PROD_PORT = Number(process.env.PLAYWRIGHT_PROD_PORT ?? 3011);
const REAL_PORT = Number(process.env.PLAYWRIGHT_REAL_PORT ?? 3012);
const FIXED_DEMO_NOW = process.env.NEXT_PUBLIC_DEMO_NOW ?? "2027-01-04T08:00:00.000Z";
const REAL_API_TARGET = process.env.SMARTCAMPUS_API_INTERNAL_URL?.trim() || "";
const REAL_USE_PROD = process.env.PLAYWRIGHT_REAL_USE_PROD === "true";
const PROD_DIST_DIR = process.env.PLAYWRIGHT_PROD_DIST_DIR?.trim() || ".next";
const REAL_PROD_DIST_DIR = process.env.PLAYWRIGHT_REAL_DIST_DIR?.trim() || PROD_DIST_DIR;

const baseEnvWithoutInternalApi = { ...process.env };
delete baseEnvWithoutInternalApi.SMARTCAMPUS_API_INTERNAL_URL;

const projects: NonNullable<PlaywrightTestConfig["projects"]> = [
  {
    name: "dev-demo",
    testMatch: /.*\.dev\.spec\.ts/,
    use: {
      ...devices["Desktop Chrome"],
      baseURL: `http://127.0.0.1:${DEV_PORT}`,
    },
  },
  {
    name: "prod-guard",
    testMatch: /.*\.prod\.spec\.ts/,
    use: {
      ...devices["Desktop Chrome"],
      baseURL: `http://127.0.0.1:${PROD_PORT}`,
    },
  },
];

const webServer: NonNullable<PlaywrightTestConfig["webServer"]> = [
  {
    command: `npx next dev --hostname 127.0.0.1 --port ${DEV_PORT}`,
    url: `http://127.0.0.1:${DEV_PORT}/login`,
    reuseExistingServer: false,
    timeout: 120_000,
    stderr: "pipe",
    env: {
      ...baseEnvWithoutInternalApi,
      NEXT_DIST_DIR: ".next-dev",
      NEXT_PUBLIC_DEMO_MODE: "true",
      NEXT_PUBLIC_DEMO_NOW: FIXED_DEMO_NOW,
    },
  },
  {
    command: `npx next start --hostname 127.0.0.1 --port ${PROD_PORT}`,
    url: `http://127.0.0.1:${PROD_PORT}/login`,
    reuseExistingServer: false,
    timeout: 120_000,
    stderr: "pipe",
    env: {
      ...baseEnvWithoutInternalApi,
      NEXT_DIST_DIR: PROD_DIST_DIR,
    },
  },
];

if (REAL_API_TARGET) {
  projects.push({
    name: "real-api",
    testMatch: /.*\.real-api\.spec\.ts/,
    use: {
      ...devices["Desktop Chrome"],
      baseURL: `http://127.0.0.1:${REAL_PORT}`,
    },
  });
  webServer.push({
    command: REAL_USE_PROD
      ? `npx next start --hostname 127.0.0.1 --port ${REAL_PORT}`
      : `npx next dev --hostname 127.0.0.1 --port ${REAL_PORT}`,
    url: `http://127.0.0.1:${REAL_PORT}/login`,
    reuseExistingServer: false,
    timeout: 120_000,
    stderr: "pipe",
    env: REAL_USE_PROD
      ? {
          ...process.env,
          NEXT_DIST_DIR: REAL_PROD_DIST_DIR,
          SMARTCAMPUS_API_INTERNAL_URL: REAL_API_TARGET,
        }
      : {
          ...process.env,
          NEXT_DIST_DIR: ".next-real",
          NEXT_PUBLIC_DEMO_MODE: "false",
          SMARTCAMPUS_API_INTERNAL_URL: REAL_API_TARGET,
        },
  });
}

export default defineConfig({
  testDir: "./e2e",
  fullyParallel: false,
  forbidOnly: Boolean(process.env.CI),
  retries: 0,
  workers: 1,
  timeout: 45_000,
  expect: {
    timeout: 10_000,
  },
  reporter: [["list"], ["html", { open: "never" }]],
  use: {
    // Traces désactivées pour ne jamais enregistrer de mot de passe ou de jeton Bearer.
    trace: "off",
    screenshot: "only-on-failure",
  },
  projects,
  webServer,
});
