// Node 24+, built PWA, scripts/android_stand.py and the debug test APK.
// This script can speak only to the loopback test origin and an emulator.
import { readFileSync } from "node:fs";
import { execFileSync } from "node:child_process";
import { X509Certificate, createHash } from "node:crypto";
import { join } from "node:path";
import { chromium, expect } from "@playwright/test";
import { entryDefinitions } from "../src/entryConfig.ts";

const stand = process.env.NEROOPS_STAND_DIR;
const serial = process.env.ANDROID_SERIAL;
if (!stand || !/^emulator-\d+$/.test(serial ?? "")) throw new Error("Missing isolated stand or emulator");
const origin = "https://127.0.0.1:18443";
const password = readFileSync(join(stand, "test-assets/stand.txt"), "utf8");
const server = new X509Certificate(readFileSync(join(stand, "tls.pem")));
const pin = createHash("sha256").update(server.publicKey.export({ type: "spki", format: "der" })).digest("base64");
const sample = JSON.parse(readFileSync(new URL("../../tests/fixtures/android/diary.json", import.meta.url)));
const phase = process.argv[2] ?? "all";

function android(mode) {
  const output = execFileSync("adb", ["-s", serial, "shell", "am", "instrument", "-w", "-r",
    "-e", "class", "ru.neroops.InteropTest", "-e", "client", mode,
    "ru.neroops.debug.test/androidx.test.runner.AndroidJUnitRunner"], { timeout: 120000, encoding: "utf8" });
  if (!output.includes("OK (1 test)") || output.includes("STATUS_CODE: -3")) {
    throw new Error(output.split(password).join("***").slice(-2000));
  }
}

if (phase === "all" || phase === "start") {
  android("start");
  console.log("Android created and read back 9 distinct entries through the HTTPS API.");
}

if (phase === "all" || phase === "browser") {
  const browser = await chromium.launch({ channel: "chrome", headless: true,
    args: ["--ignore-certificate-errors-spki-list=" + pin] });
  try {
    const page = await browser.newPage({
      baseURL: origin, locale: "ru-RU", timezoneId: "Europe/Moscow",
      httpCredentials: { origin, username: "tester", password },
    });
    page.setDefaultTimeout(10000);
    await page.goto("/");
    await page.getByRole("button", { name: "История" }).click();
    const rows = page.locator(".entry-card");
    await expect(rows.filter({ hasText: "Android · " })).toHaveCount(9);
    await expect(rows.filter({ hasText: "Android · symptom" })).toContainText("Уши");
    console.log("Chrome rendered all Android entries including the ears category.");
    for (const { type, payload } of sample.recent_entries) {
      const definition = entryDefinitions[type];
      await page.getByRole("button", { name: "Добавить", exact: true }).click();
      const dialog = page.getByRole("dialog");
      await dialog.getByRole("button", { name: definition.shortLabel, exact: true }).click();
      const controls = dialog.locator(".dynamic-fields");
      for (const field of definition.fields) {
        const value = payload[field.name];
        if (value == null) continue;
        if (field.kind === "score") {
          await controls.getByRole("group", { name: field.label, exact: true })
            .getByRole("button", { name: String(value), exact: true }).click();
        } else if (field.kind === "select") {
          await controls.getByRole("combobox", { name: field.label }).selectOption(String(value));
        } else {
          await controls.getByLabel(field.label, { exact: true }).fill(Array.isArray(value) ? value.join(", ") : String(value));
        }
      }
      await dialog.locator("textarea").fill("Chrome · " + type);
      const [posted] = await Promise.all([
        page.waitForResponse((r) => r.url() === origin + "/api/v1/entries" && r.request().method() === "POST"),
        page.waitForResponse((r) => r.url().startsWith(origin + "/api/v1/entries?")),
        dialog.getByRole("button", { name: "Записать" }).click(),
      ]);
      expect(posted.status()).toBe(200);
      expect((await posted.json()).payload).toEqual(payload);
      await expect(rows.filter({ hasText: "Chrome · " + type })).toContainText("Сохранено");
      // Share the nginx five-request-per-second budget with the other client.
      await new Promise((resolve) => setTimeout(resolve, 850));
    }
    await expect(rows.filter({ hasText: "Chrome · " })).toHaveCount(9);
    console.log("All 9 browser forms returned the same normalized payloads as FastAPI and Kotlin.");

    // Exercise both orders of a concurrent edit through the real server.
    const visit = rows.filter({ hasText: "Android · vet_visit" });
    const dialog = page.getByRole("dialog");
    const editVisit = async (note) => {
      await visit.getByRole("button", { name: "Изменить" }).click();
      await expect(dialog.getByLabel("Диагноз")).toHaveValue("");
      await dialog.locator("textarea").fill(note);
    };
    const saveVisit = async (version, status) => {
      const [result] = await Promise.all([
        page.waitForResponse((r) => r.url().startsWith(origin + "/api/v1/entries/") && r.request().method() === "PATCH"),
        dialog.getByRole("button", { name: "Сохранить изменения" }).click(),
      ]);
      expect(result.request().headers()["if-match"]).toBe('"' + version + '"');
      expect(result.status()).toBe(status);
    };
    const draft = "Chrome · несохранённая правка";
    await editVisit(draft);
    android("compete");
    await saveVisit(1, 412);
    await expect(dialog.locator("textarea")).toHaveValue(draft);
    await expect(dialog).toContainText("обновите дневник");
    await dialog.getByRole("button", { name: "Закрыть" }).click();
    await page.getByRole("button", { name: "На связи" }).click();
    await expect(visit).toContainText("Android · vet_visit · 2");
    await editVisit("Android · vet_visit · 3");
    await saveVisit(2, 200);
    await expect(visit).toContainText("Android · vet_visit · 3");
    console.log("Chrome retained its draft after 412, then edited the reviewed Android version.");
  } finally {
    await browser.close();
  }
}
if (phase === "all" || phase === "finish") {
  android("finish");
  console.log("Android retained both variants after a stale edit, accepted Chrome's version and verified all 18 payloads in Room.");
}
