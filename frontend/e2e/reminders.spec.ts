import { expect, test, type Page } from "@playwright/test";
import { readFile } from "node:fs/promises";

const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });

async function setup(page: Page) {
  const pet = { id: "045e5edf-304c-45a8-b69d-250411c76713", name: "Рэй", species: "dog" };
  const writes: any[] = [];
  await page.context().route("**/api/v1/**", async (route) => {
    const path = new URL(route.request().url()).pathname;
    if (path.endsWith("/auth/status")) return route.fulfill({ json: { enabled: false } });
    if (path.endsWith("/bootstrap")) return route.fulfill({ json: {
      pet: { ...pet }, capabilities: { safe_retries: true, require_if_match: true },
      recent_entries: writes, entry_types: [],
    } });
    if (route.request().method() === "POST") {
      const entry = { ...route.request().postDataJSON(), version: 1, attachments: [] };
      writes.push(entry);
      return route.fulfill({ json: entry });
    }
    return route.fulfill({ json: { items: writes, total: writes.length } });
  });
  await page.clock.install({ time: new Date("2030-05-05T10:10:00Z") });
  await page.goto("/");
  await button(page, "Напоминания о лекарствах").click();
  await button(page, "Новое напоминание").click();
  await page.getByLabel("Название препарата").fill("Пример");
  await page.getByLabel("Дата и время напоминания").fill("2030-05-05T11:00");
  return { pet, writes };
}

test.use({ timezoneId: "UTC" });

test("a missed reminder survives reload and records medication only after explicit save", async ({ page }) => {
  const { writes, pet } = await setup(page);
  await button(page, "Сохранить напоминание").click();
  await expect(page.getByText("Пример", { exact: true })).toBeVisible();
  pet.id = "8a3f618e-2882-4c71-a147-55549da35721";
  pet.name = "Рита";
  await page.reload();
  await expect(page.getByRole("heading", {name:"Рита", exact:true})).toBeVisible();
  await button(page, "Напоминания о лекарствах").click();
  await expect(page.getByText("Пример", { exact: true })).toHaveCount(0);
  pet.id = "045e5edf-304c-45a8-b69d-250411c76713";
  pet.name = "Рэй";
  await page.clock.fastForward("03:00:00");
  await page.reload();
  await expect(page.getByText(/Пора проверить/)).toBeVisible();
  await button(page, "Напоминания о лекарствах").click();
  await button(page, "Записать приём").click();
  await expect(page.getByLabel("Название", { exact: true })).toHaveValue("Пример");
  await button(page, "Закрыть").click();
  expect(writes).toHaveLength(0);
  await button(page, "Записать приём").click();
  await page.getByLabel("Доза", {exact:true}).fill("1");
  await page.getByLabel("Единица").selectOption("mg");
  await button(page, "Записать").click();
  await expect.poll(() => writes.length).toBe(1);
  expect(writes[0]).toMatchObject({type:"medication",payload:{name:"Пример",dose:1,unit:"mg"}});
  await expect(page.getByText(/Пора проверить/)).toHaveCount(0);
  await expect(page.getByText("Завершено")).toBeVisible();
});

test("daily schedule can be paused, edited and exported without medication details", async ({ page }) => {
  await setup(page);
  await page.getByLabel("Ежедневно").check();
  await button(page, "Сохранить напоминание").click();
  await button(page, "Отключить").click();
  await expect(button(page, "Включить")).toBeVisible();
  await button(page, "Включить").click();
  await button(page, "Изменить напоминание").click();
  await page.getByLabel("Название препарата").fill("Другой");
  await button(page, "Сохранить напоминание").click();
  const download = page.waitForEvent("download");
  await button(page, "В календарь").click();
  const ics = await readFile(await (await download).path(), "utf8");
  expect(ics).toContain("RRULE:FREQ=DAILY");
  expect(ics).toContain("BEGIN:VALARM");
  expect(ics).not.toContain("Другой");
  page.once("dialog", dialog => dialog.accept());
  await button(page, "Удалить напоминание").click();
  await expect(page.getByText("Другой", { exact: true })).toHaveCount(0);
});

test("a due reminder notifies once across tabs without the drug name", async ({ page }) => {
  const shown: string[] = [];
  await page.context().exposeFunction("displayReminder", (text:string) => shown.push(text));
  await page.context().addInitScript(() => {
    class LocalNotification {
      static permission = "granted";
      constructor(label: string, data: unknown) {
        (window as any).displayReminder(JSON.stringify([label, data]));
      }
    }
    Object.defineProperty(window, "Notification", {value: LocalNotification});
  });
  await setup(page);
  await button(page, "Сохранить напоминание").click();
  const other = await page.context().newPage();
  await other.goto("/");
  await expect(button(other, "Напоминания о лекарствах")).toBeVisible();
  await page.clock.fastForward("01:00:00");
  await expect.poll(() => shown.length).toBe(1);
  await page.clock.fastForward("00:02:00");
  expect(shown).toHaveLength(1);
  expect(shown[0]).not.toContain("Пример");
});

test("denied notification permission leaves a visible in-app fallback", async ({ page }) => {
  await page.addInitScript(() => Object.defineProperty(window, "Notification", {
    value: { permission: "denied" },
  }));
  await setup(page);
  await expect(page.getByText(/Уведомления запрещены/)).toBeVisible();
  await button(page, "Сохранить напоминание").click();
  await page.clock.fastForward("01:00:00");
  await expect(button(page, "Записать приём")).toBeVisible();
});

test("renaming a paused daily reminder after it started keeps it disabled", async ({ page }) => {
  await setup(page);
  await page.getByLabel("Ежедневно").check();
  await button(page, "Сохранить напоминание").click();
  await button(page, "Отключить").click();
  await page.clock.fastForward("02:00:00");
  await button(page, "Изменить напоминание").click();
  await page.getByLabel("Название препарата").fill("Новое имя");
  await button(page, "Сохранить напоминание").click();
  await expect(page.getByText("Новое имя", { exact: true })).toBeVisible();
  await expect(button(page, "Включить")).toBeVisible();
  await expect(button(page, "Записать приём")).toHaveCount(0);
  await button(page, "Включить").click();
  await button(page, "Изменить напоминание").click();
  await page.getByLabel("Название препарата").fill("Снова");
  await button(page, "Сохранить напоминание").click();
  await expect(button(page, "Записать приём")).toBeVisible();
});

test("editing a future paused reminder does not reenable it", async ({ page }) => {
  await setup(page);
  await button(page, "Сохранить напоминание").click();
  await button(page, "Отключить").click();
  await button(page, "Изменить напоминание").click();
  await page.getByLabel("Дата и время напоминания").fill("2030-05-06T11:00");
  await button(page, "Сохранить напоминание").click();
  await expect(button(page, "Новое напоминание")).toBeVisible();
  await expect(button(page, "Включить")).toBeVisible();
});

test("two open forms cannot enqueue the same dose twice", async ({ page }) => {
  const { writes } = await setup(page);
  await button(page, "Сохранить напоминание").click();
  await page.clock.fastForward("02:00:00");
  const other = await page.context().newPage();
  await other.goto("/");
  await button(other, "Напоминания о лекарствах").click();
  for (const tab of [page, other]) {
    await button(tab, "Записать приём").click();
    await tab.getByLabel("Доза", { exact: true }).fill("1");
    await tab.getByLabel("Единица").selectOption("mg");
  }
  await Promise.all([page, other].map(tab => button(tab, "Записать").click()));
  await expect.poll(() => writes.length).toBe(1);
  await expect.poll(async () => {
    const errors = await Promise.all([page, other].map(tab =>
      tab.getByText(/Напоминание уже обработано или изменено/).count()));
    return errors[0] + errors[1];
  }).toBe(1);
  expect(writes).toHaveLength(1);
});
