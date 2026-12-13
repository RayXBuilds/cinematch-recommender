import { defineConfig, devices } from "@playwright/test";

// The admin and training flows mutate global data. Only parallelize projects
// when the packaged app has its own JVM, database and model directory.
const split = process.env.CINEMATCH_E2E_SPLIT === "true";
const packaged = "http://127.0.0.1:18083";
const backend = (packagedApp: boolean) => ({
  command:
    "node ../scripts/e2e-server.mjs" + (packagedApp ? " --packaged" : ""),
  url: (packagedApp ? packaged : "http://127.0.0.1:18081") + "/api/session",
  reuseExistingServer: false,
  timeout: 90_000,
  gracefulShutdown: { signal: "SIGTERM" as const, timeout: 5000 },
});

export default defineConfig({
  testDir: "./e2e",
  timeout: 45_000,
  expect: { timeout: 10_000 },
  fullyParallel: false,
  workers: split ? 2 : 1,
  retries: process.env.CI ? 1 : 0,
  reporter: [["list"], ["html", { open: "never" }]],
  use: {
    baseURL: "http://127.0.0.1:18080",
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
    launchOptions: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH
      ? { executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH }
      : {},
  },
  projects: [
    {
      name: "desktop",
      workers: 1,
      use: {
        ...devices["Desktop Chrome"],
        viewport: { width: 1440, height: 1000 },
      },
    },
    {
      name: "mobile",
      workers: 1,
      use: {
        ...devices["Pixel 7"],
        viewport: { width: 390, height: 844 },
        ...(split ? { baseURL: packaged } : {}),
      },
    },
  ],
  webServer: [
    backend(false),
    ...(split ? [backend(true)] : []),
    {
      command: "npm run dev -- --port 18080",
      url: "http://127.0.0.1:18080",
      reuseExistingServer: false,
      env: { CINEMATCH_API_TARGET: "http://127.0.0.1:18081" },
      gracefulShutdown: { signal: "SIGTERM", timeout: 5000 },
    },
  ],
});
