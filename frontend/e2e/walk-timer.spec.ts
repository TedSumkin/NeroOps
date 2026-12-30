import { isDeepStrictEqual } from "node:util";
import { expect, test, type Page } from "@playwright/test";
import type { Entry } from "../src/types";

type Creation = Pick<Entry, "id" | "pet_id" | "type" | "occurred_at" | "note" | "payload">;

async function mockDiary(page: Page, { dropFirstReply = false } = {}) {
  const pet = { id: "040e5edf-304c-45a8-b69d-250411c76713", name: "Неро", species: "dog" };
  const entries: Entry[] = [];
  const attempts: Creation[] = [];
  // Match the API's creation journal. PATCH can change the returned entry but
  // an identical replay must still match the original POST.
  const originals = new Map<string, Creation>();
  function insert(body: Creation): Entry {
    originals.set(body.id, body);
    const entry = { ...body, version: 1, attachments: [] };
    entries.push(entry);
    return entry;
  }

  let offline = false;
  await page.context().route("**/api/v1/**", async (route) => {
    if (offline) return route.abort("connectionrefused");
    const request = route.request();
    const path = new URL(request.url()).pathname;
    if (path.endsWith("/auth/status")) return route.fulfill({ json: { enabled: false } });
    if (path.endsWith("/bootstrap")) return route.fulfill({ json: {
      pet, capabilities: { safe_retries: true, require_if_match: true },
      recent_entries: entries, entry_types: [],
    } });
    if (path.endsWith("/entries") && request.method() === "POST") {
      const body: Creation = request.postDataJSON();
      attempts.push(body);
      const original = originals.get(body.id);
      if (original && !isDeepStrictEqual(body, original)) {
        return route.fulfill({ status: 409, json: { detail: "This ID was used for a different request" } });
      }
      const entry = entries.find((item) => item.id === body.id) ?? insert(body);
      if (dropFirstReply && attempts.length === 1) return route.abort("connectionreset");
      return route.fulfill({ json: entry });
    }
    if (request.method() === "PATCH") {
      Object.assign(entries[0], request.postDataJSON(), { version: 2 });
      return route.fulfill({ json: entries[0] });
    }
    return route.fulfill({ json: { items: entries, total: entries.length } });
  });
  await page.goto("/");
  await expect(page.getByRole("heading", { name: "Неро", exact: true })).toBeVisible();
  return { entries, attempts, insert, offline(value: boolean) { offline = value; } };
}

const start = "Начать прогулку";
const stop = "Завершить прогулку";
const save = "Сохранить прогулку";
const minutes = "Длительность, минут";
const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });

test("walk survives offline restarts, retains a frozen stop time and syncs edited minutes", async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 720 });
  const diary = await mockDiary(page);
  const began = "2026-04-15T23:58:52.450Z";
  const ended = "2026-04-16T00:02:07.450Z";
  await page.clock.setFixedTime(new Date(began));
  diary.offline(true);
  await button(page, start).click();
  await expect(button(page, stop)).toBeVisible();
  await page.reload();
  await page.clock.setFixedTime(new Date(ended));
  await button(page, stop).click();
  await expect(page.getByLabel(minutes)).toHaveValue("3");
  await page.reload();
  await page.clock.setFixedTime(new Date("2026-04-16T00:10:00Z"));
  await expect(page.getByLabel(minutes)).toHaveValue("3");
  await page.getByLabel(minutes).fill("0");
  await button(page, save).click();
  await expect(page.getByLabel(minutes)).toBeVisible();
  await page.getByLabel(minutes).fill("6");
  await button(page, save).click();
  await expect(button(page, start)).toBeVisible();
  expect(diary.entries).toHaveLength(0);
  diary.offline(false);
  await page.reload();
  await page.getByRole("button", { name: /История/ }).click();
  await expect(page.getByText("Сохранено", { exact: true })).toBeVisible();
  expect(diary.entries).toHaveLength(1);
  expect(diary.attempts.length).toBeGreaterThan(0);
  for (const body of diary.attempts) expect(body).toEqual(diary.attempts[0]);
  await expect(page.locator(".entry-card")).toHaveCount(1);
  expect(diary.entries[0]).toMatchObject({
    type: "walk", occurred_at: began, payload: { duration_minutes: 6, ended_at: ended },
  });
  await button(page, "Изменить").click();
  await page.getByLabel(minutes).fill("4");
  await button(page, "Сохранить изменения").click();
  await expect(page.getByText(/4 мин/)).toBeVisible();
  expect(diary.entries[0].payload).toMatchObject({ duration_minutes: 4, ended_at: ended });
});

test("a lost create reply retries the same walk and leaves one entry", async ({ page }) => {
  const diary = await mockDiary(page, { dropFirstReply: true });
  await button(page, start).click();
  await button(page, stop).click();
  await page.getByLabel(minutes).fill("17");
  await button(page, save).click();
  await page.getByRole("button", { name: /История/ }).click();
  await expect(page.getByText("Не отправлено")).toBeVisible();
  await expect(button(page, "1 в очереди")).toBeVisible();
  expect(diary.attempts).toHaveLength(1);
  expect(diary.entries).toHaveLength(1);
  const original = diary.attempts[0];
  expect(original).toMatchObject({
    id: expect.any(String), type: "walk", payload: { duration_minutes: 17, ended_at: expect.any(String) },
  });

  await page.reload();
  await page.getByRole("button", { name: /История/ }).click();
  await expect(page.getByText("Сохранено", { exact: true })).toBeVisible();
  expect(diary.attempts).toEqual([original, original]);
  expect(diary.entries).toHaveLength(1);
  expect(diary.entries[0]).toMatchObject(original);
  await expect(page.locator(".entry-card")).toHaveCount(1);
  await expect(button(page, "1 в очереди")).toHaveCount(0);
});

test("a second tab cannot duplicate a walk and cancel leaves no entry", async ({ page }) => {
  const diary = await mockDiary(page);
  const other = await page.context().newPage();
  await other.goto("/");
  await expect(button(other, start)).toBeVisible();
  await button(page, start).click();
  await expect(button(other, stop)).toBeVisible();
  await button(other, stop).click();
  await expect(page.getByLabel(minutes)).toHaveValue("1");
  await button(page, save).click();
  await expect(button(other, start)).toBeVisible();
  await expect.poll(() => diary.entries.length).toBe(1);
  await button(other, start).click();
  other.once("dialog", (dialog) => dialog.accept());
  await button(other, "Отменить прогулку").click();
  await expect(button(page, start)).toBeVisible();
  expect(diary.entries).toHaveLength(1);
});

test("offline save refreshes another tab's queue and history without closing its form", async ({ page }) => {
  const diary = await mockDiary(page);
  const other = await page.context().newPage();
  await other.goto("/");
  await button(page, start).click();
  await button(page, stop).click();
  await expect(other.getByLabel(minutes)).toBeVisible();
  await button(other, "Добавить").click();
  await other.getByLabel("Заголовок").fill("Не потерять");
  diary.offline(true);
  await page.getByLabel(minutes).fill("17");
  await button(page, save).click();
  await expect(button(other, "1 в очереди")).toBeVisible();
  await expect(other.getByLabel("Заголовок")).toHaveValue("Не потерять");
  await button(other, "Закрыть").click();
  await other.getByRole("button", { name: /История/ }).click();
  await expect(other.getByText("17 мин", { exact: true })).toBeVisible();
  await button(page, start).click();
  await button(page, stop).click();
  await page.getByLabel(minutes).fill("23");
  await button(page, save).click();
  await expect(button(other, "2 в очереди")).toBeVisible();
  await expect(other.getByText("23 мин", { exact: true })).toBeVisible();
  expect(diary.entries).toHaveLength(0);
  diary.offline(false);
  await button(other, "2 в очереди").click();
  await expect(other.getByText("Сохранено", { exact: true })).toHaveCount(2);
  expect(diary.entries).toHaveLength(2);
  expect(diary.entries[0].id).not.toBe(diary.entries[1].id);
  expect(diary.entries.map((entry) => entry.payload.duration_minutes).sort()).toEqual([17, 23]);
});

test("focus refreshes offline history when broadcasts are unavailable", async ({ page }) => {
  const diary = await mockDiary(page);
  const other = await page.context().newPage();
  await other.addInitScript(() => Reflect.deleteProperty(window, "BroadcastChannel"));
  await other.goto("/");
  await other.getByRole("button", { name: /История/ }).click();
  diary.offline(true);
  await button(page, start).click();
  await button(page, stop).click();
  await button(page, save).click();
  await expect(button(page, "1 в очереди")).toBeVisible();
  await other.evaluate(() => window.dispatchEvent(new Event("focus")));
  await expect(button(other, "1 в очереди")).toBeVisible();
  await expect(other.getByText("1 мин", { exact: true })).toBeVisible();
});

test("walk conflict shows both finish times even if only fractions of a second differ", async ({ page }) => {
  const diary = await mockDiary(page);
  const localEnd = "2026-04-16T00:02:07.123Z";
  const remoteEnd = "2026-04-16T00:02:07.124000Z";
  await page.route("**/api/v1/entries*", async (route) => {
    if (route.request().method() !== "POST") return route.fallback();
    const entry = route.request().postDataJSON();
    diary.insert({ ...entry, payload: { ...entry.payload, ended_at: remoteEnd } });
    return route.fallback();
  });
  await page.route("**/api/v1/entries/*", (route) => route.fulfill({ json: diary.entries[0] }));
  await page.clock.setFixedTime(new Date("2026-04-16T00:01:07Z"));
  await button(page, start).click();
  await expect(button(page, stop)).toBeVisible();
  await page.clock.setFixedTime(new Date(localEnd));
  await button(page, stop).click();
  await button(page, save).click();
  await page.getByRole("button", { name: /История/ }).click();
  await button(page, "Сверить").click();
  expect(diary.entries).toHaveLength(1);
  for (const [title, value] of [["На устройстве", localEnd], ["На сервере", remoteEnd]]) {
    const variant = page.locator(".review-variant").filter({ hasText: title });
    await expect(variant).toContainText("Окончание");
    await expect(variant.locator("time")).toHaveAttribute("datetime", value);
    await expect(variant.locator("time")).toContainText(value.slice(20, 23));
  }
});
