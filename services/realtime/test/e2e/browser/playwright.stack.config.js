import { defineConfig, devices } from "@playwright/test";

// Runs ./stack against a running postgres + core + realtime stack, local
// compose or the shared dev server, instead of cmd/realtime-dev.
export default defineConfig({
  testDir: "./stack",
  forbidOnly: !!process.env.CI,
  workers: 1,
  timeout: 60_000,
  expect: {
    timeout: 15_000,
  },
  reporter: [
    ["list"],
    ["html", { open: "never" }],
  ],
  use: {
    // The page origin realtime checks; it must match REALTIME_ORIGINS.
    baseURL: process.env.E2E_APP_ORIGIN ?? "http://localhost:3000",
    trace: "retain-on-failure",
    launchOptions: {
      args: [
        "--use-fake-device-for-media-stream",
        "--use-fake-ui-for-media-stream",
        // The page is served by the test on the app origin, so Chrome would
        // otherwise block its WebSocket to the local realtime.
        "--disable-features=LocalNetworkAccessChecks",
      ],
    },
  },
  projects: [
    {
      name: "Google Chrome",
      use: {
        ...devices["Desktop Chrome"],
        channel: "chrome",
      },
    },
  ],
});
