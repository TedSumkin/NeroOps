import { expect, test, type Page } from "@playwright/test";

const pet = {
  id: "575badbc-bca5-4263-9161-60e5087a8a77", name: "Неро", version: 1,
  species: "dog", breed: null, birth_date: null,
};
const sample = {
  id: "32574832-4bb1-47c1-a3db-b7f31395bea6", pet_id: pet.id, version: 1,
  name: "Рядом, шаг", videos: ["https://video.example/1", "https://video.example/2"],
};
async function setup(page: Page, initial: typeof sample[] = [], conflict = false) {
  let items = initial;
  const writes: string[] = [];
  const entries: { payload: { commands: string[] } }[] = [];
  await page.route("**/api/v1/**", async (route) => {
    const req = route.request();
    const path = new URL(req.url()).pathname;
    if (path.includes("/exercises")) {
      if (req.method() === "GET") return route.fulfill({ json: items });
      writes.push([req.method(), path, req.headers()["if-match"]].join(" ").trim());
      if (conflict) return route.fulfill({ status: 412, json: {} });
      if (req.method() === "DELETE") {
        items = [];
        return route.fulfill({ status: 204 });
      }
      const body = req.postDataJSON();
      expect(body.pet_id).toEqual(pet.id);
      items = [{ ...sample, ...body, version: req.method() === "PUT" ? 2 : 1 }];
      return route.fulfill({ json: items[0] });
    }
    if (path.endsWith("/health")) return route.fulfill({ json: { status: "ok" } });
    if (path.endsWith("/bootstrap")) return route.fulfill({ json: {
      pet, server_time: new Date().toISOString(), entry_types: [], recent_entries: entries,
      capabilities: { safe_retries: true, require_if_match: true },
    } });
    if (path.endsWith("/entries")) {
      if (req.method() === "POST") {
        const entry = { ...req.postDataJSON(), version: 1, attachments: [] };
        entries.push(entry);
        return route.fulfill({ json: entry });
      }
      return route.fulfill({ json: { total: entries.length, items: entries, limit: 200, offset: 0 } });
    }
    return route.fulfill({ status: 404, json: { detail: "Not found" } });
  });
  await page.goto("/");
  await page.getByRole("button", { name: /Ещё/ }).click();
  await page.getByRole("button", { name: "Упражнения", exact: true }).click({ timeout: 4000 });
  return { entries, writes };
}

test("manages exercises, opens safe links and snapshots a comma in one command", async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 760 });
  const { entries, writes } = await setup(page);
  await page.getByRole("button", { name: "Добавить упражнение" }).click();
  await page.getByLabel("Название упражнения").fill(sample.name);
  await page.getByLabel("Ссылки на видео").fill("javascript:alert(1)");
  await page.getByRole("button", { name: "Сохранить упражнение" }).click();
  await expect(page.getByText(/только HTTPS/i)).toBeVisible();
  expect(writes).toHaveLength(0);
  await page.getByLabel("Ссылки на видео").fill(sample.videos.join("\n"));
  await page.getByRole("button", { name: "Сохранить упражнение" }).click();
  for (const video of sample.videos) {
    const link = page.locator('a[href="' + video + '"]');
    await expect(link).toHaveAttribute("rel", /noreferrer/);
    await expect(link).toHaveAttribute("target", "_blank");
  }
  await page.getByRole("button", { name: /Сегодня/ }).click();
  await page.getByRole("button", { name: /Учились/ }).click();
  const dialog = page.getByRole("dialog");
  await dialog.getByLabel(/Длительность/).fill("15");
  await dialog.getByLabel(/Команды через запятую/).fill("Лежать");
  await dialog.getByRole("button", { name: "Упражнения" }).click();
  await dialog.getByLabel(sample.name).check();
  await dialog.getByRole("button", { name: "Записать" }).click();
  await expect.poll(() => entries[0]?.payload.commands).toEqual(["Лежать", sample.name]);
  await page.getByRole("button", { name: /Ещё/ }).click();
  await page.getByRole("button", { name: "Упражнения", exact: true }).click();
  await page.getByRole("button", { name: "Изменить упражнение" }).click();
  await page.getByLabel("Название упражнения").fill("У ноги");
  await page.getByLabel("Ссылки на видео").fill(sample.videos[1]);
  await page.getByRole("button", { name: "Сохранить упражнение" }).click();
  await expect(page.getByText("У ноги", { exact: true })).toBeVisible();
  await expect(page.locator('a[href="' + sample.videos[0] + '"]')).toHaveCount(0);
  await page.getByRole("button", { name: "Удалить упражнение" }).click();
  await page.getByRole("button", { name: "Отмена", exact: true }).click();
  await page.getByRole("button", { name: "Удалить упражнение" }).click();
  await page.getByRole("button", { name: "Да, удалить" }).click();
  await expect(page.getByText("Упражнений пока нет")).toBeVisible();
  expect(writes).toEqual(["POST /api/v1/exercises", 'PUT /api/v1/exercises/' + sample.id + ' "1"', 'DELETE /api/v1/exercises/' + sample.id + ' "2"']);
  await page.getByRole("button", { name: /История/ }).click();
  await expect(page.getByText(/Лежать, Рядом, шаг/)).toBeVisible();
});

test("keeps a conflicting draft and reads the exercise list offline", async ({ page, context }) => {
  await setup(page, [sample], true);
  await page.getByRole("button", { name: "Изменить упражнение" }).click();
  await page.getByLabel("Название упражнения").fill("Мой вариант");
  await page.getByRole("button", { name: "Сохранить упражнение" }).click();
  await expect(page.getByLabel("Название упражнения")).toHaveValue("Мой вариант");
  await expect(page.getByText(/обновите дневник/i)).toBeVisible();
  await page.getByRole("button", { name: /Сегодня/ }).click();
  await context.setOffline(true);
  await page.getByRole("button", { name: /Учились/ }).click();
  const form = page.getByRole("dialog");
  await form.getByRole("button", { name: "Упражнения" }).click();
  await expect(form.getByText(/сохранённая копия/i)).toBeVisible();
  await form.getByLabel(sample.name).check();
});
