import { expect, test, type Page } from "@playwright/test";

async function mockDiary(page: Page) {
  const pet = { id: "040e5edf-304c-45a8-b69d-250411c76713", name: "Неро", species: "dog" };
  const entries: any[] = [];
  let offline = false;
  await page.context().route("**/api/v1/**", async (route) => {
    if (offline) return route.abort("connectionrefused");
    const request = route.request();
    const path = new URL(request.url()).pathname;
    if (path.endsWith("/bootstrap")) return route.fulfill({ json: {
      pet, capabilities: { safe_retries: true, require_if_match: true },
      recent_entries: entries, entry_types: [],
    } });
    if (request.method() === "POST") {
      const entry = { ...request.postDataJSON(), version: 1, attachments: [] };
      entries.push(entry);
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
  return { entries, offline(value: boolean) { offline = value; } };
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
  expect(diary.entries[0]).toMatchObject({
    type: "walk", occurred_at: began, payload: { duration_minutes: 6, ended_at: ended },
  });
  await button(page, "Изменить").click();
  await page.getByLabel(minutes).fill("4");
  await button(page, "Сохранить изменения").click();
  await expect(page.getByText(/4 мин/)).toBeVisible();
  expect(diary.entries[0].payload).toMatchObject({ duration_minutes: 4, ended_at: ended });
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
