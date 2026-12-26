import { defineConfig } from "@playwright/test";
export default defineConfig({
  testDir: "tests",
  use: { baseURL: "http://127.0.0.1:18762" },
  webServer: {
    command:
      "../.venv/bin/uvicorn nightshift.main:app --app-dir ../backend --port 18762",
    env: { SARVAM_API_KEY: "" },
    url: "http://127.0.0.1:18762/api/state",
  },
});
