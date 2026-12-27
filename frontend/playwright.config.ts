import { defineConfig, devices } from "@playwright/test";

const DEV_PORT = Number(process.env.PLAYWRIGHT_DEV_PORT ?? 3000);
const PROD_PORT = Number(process.env.PLAYWRIGHT_PROD_PORT ?? 3001);
const FIXED_DEMO_NOW = process.env.NEXT_PUBLIC_DEMO_NOW ?? "2027-01-04T08:00:00.000Z";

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
    trace: "on-first-retry",
    screenshot: "only-on-failure",
  },
  projects: [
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
  ],
  webServer: [
    {
      command: `npx next dev --hostname 127.0.0.1 --port ${DEV_PORT}`,
      url: `http://127.0.0.1:${DEV_PORT}/login`,
      reuseExistingServer: !process.env.CI,
      timeout: 120_000,
      env: {
        ...process.env,
        NEXT_DIST_DIR: ".next-dev",
        NEXT_PUBLIC_DEMO_NOW: FIXED_DEMO_NOW,
      },
    },
    {
      command: `npx next start --hostname 127.0.0.1 --port ${PROD_PORT}`,
      url: `http://127.0.0.1:${PROD_PORT}/login`,
      reuseExistingServer: !process.env.CI,
      timeout: 60_000,
    },
  ],
});
