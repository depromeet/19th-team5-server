import { defineConfig, devices } from "@playwright/test";

const HTTP_PORT = 18080;
const VOICE_UDP_PORT = 50080;
const VOICE_TCP_PORT = 50080;

export default defineConfig({
  testDir: "./tests",
  forbidOnly: !!process.env.CI,
  fullyParallel: false,
  workers: 1,
  timeout: 45_000,
  expect: {
    timeout: 15_000,
  },
  reporter: [
    ["list"],
    ["html", { open: "never" }],
  ],
  use: {
    baseURL: `http://localhost:${HTTP_PORT}`,
    permissions: ["microphone"],
    trace: "retain-on-failure",
    launchOptions: {
      args: [
        "--use-fake-device-for-media-stream",
        "--use-fake-ui-for-media-stream",
        "--autoplay-policy=no-user-gesture-required",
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
  webServer: {
    command: `go run ./cmd/realtime-dev -http_addr 127.0.0.1:${HTTP_PORT} -voice_udp_addr 127.0.0.1:${VOICE_UDP_PORT} -voice_tcp_addr 127.0.0.1:${VOICE_TCP_PORT} -start_delay 0s`,
    cwd: "../../..",
    url: `http://localhost:${HTTP_PORT}`,
    reuseExistingServer: false,
    stdout: "ignore",
    stderr: "pipe",
    timeout: 30_000,
  },
});
