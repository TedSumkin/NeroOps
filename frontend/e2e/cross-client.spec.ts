import { expect, test, type Page, type Route } from "@playwright/test";
import type { Attachment } from "../src/types";

const pet = {
  id: "575badbc-bca5-4263-9161-60e5087a8a77", name: "Неро", version: 1,
  species: "dog", breed: null, birth_date: null,
};
const event = {
  id: "32574832-4bb1-47c1-a3db-b7f31395bea6", pet_id: pet.id, type: "feeding",
  occurred_at: "2026-04-01T23:59:48.123456Z", note: "С телефона", version: 3,
  payload: { food: "Рис", amount: null, unit: null, appetite: null, reaction: null },
  attachments: [],
};

async function reads(route: Route, entries: unknown[], safe = true) {
  const path = new URL(route.request().url()).pathname;
  if (path.endsWith("/bootstrap")) {
    return route.fulfill({ json: {
      pet, entry_types: [], recent_entries: entries, server_time: new Date().toISOString(),
      capabilities: safe ? { safe_retries: true, require_if_match: true } : undefined,
    } });
  }
  if (path.endsWith("/entries") && route.request().method() === "GET") {
    return route.fulfill({ json: { total: entries.length, items: entries, limit: 200, offset: 0 } });
  }
  if (path.endsWith("/health")) return route.fulfill({ json: { status: "ok" } });
  return route.fulfill({ status: 404, json: { detail: "Not found" } });
}

async function history(page: Page) {
  await page.goto("/");
  await page.getByRole("button", { name: "История" }).click();
}

test("edits an Android feeding with empty fields, retains precise time and keeps a stale draft", async ({ page }) => {
  const writes: { version: string, body: unknown }[] = [];
  await page.route("**/api/v1/**", async (route) => {
    const req = route.request();
    if (req.method() === "PATCH") {
      writes.push({ version: req.headers()["if-match"], body: req.postDataJSON() });
      return route.fulfill({ status: 412, json: { detail: "Changed on Android" } });
    }
    await reads(route, [event]);
  });
  await history(page);
  await page.getByRole("button", { name: "Изменить" }).click();
  const form = page.getByRole("dialog");
  await expect.soft(form.getByLabel("Реакция")).toHaveValue("", { timeout: 1000 });
  await form.locator("textarea").fill("Правка из браузера");
  await form.getByRole("button", { name: "Сохранить изменения" }).click();
  await expect(form).toContainText("обновите дневник");
  await expect(form.locator("textarea")).toHaveValue("Правка из браузера");
  expect(writes).toEqual([{
    version: '"3"',
    body: { occurred_at: event.occurred_at, note: "Правка из браузера", payload: event.payload },
  }]);
});

test("checks server capabilities before writing and resumes a never-sent note after upgrade", async ({ page }) => {
  let safe = false;
  const posted: unknown[] = [];
  await page.route("**/api/v1/**", async (route) => {
    const req = route.request();
    if (req.method() === "POST") {
      const record = { ...req.postDataJSON(), version: 1, attachments: [] };
      posted.push(record);
      return route.fulfill({ json: record });
    }
    await reads(route, posted, safe);
  });
  await history(page);
  await page.getByRole("button", { name: "Добавить", exact: true }).click();
  await page.locator("textarea").fill("Дождаться обновления");
  await Promise.all([
    page.waitForResponse("**/api/v1/entries?*"),
    page.getByRole("button", { name: "Записать" }).click(),
  ]);
  expect(posted).toHaveLength(0);
  await expect(page.getByText(/обновите сервер/i)).toBeVisible();
  safe = true;
  await page.getByRole("button", { name: /в очереди/ }).click();
  await expect(page.getByText("Сохранено")).toBeVisible();
  expect(posted).toHaveLength(1);
});

for (const attachmentConfirmed of [true, false]) {
  test(`explicitly copies a legacy draft and ${attachmentConfirmed ? "confirms the PDF" : "retains an unconfirmed PDF"}`, async ({ page }) => {
    const posted: (Omit<typeof event, "attachments"> & { attachments: Attachment[] })[] = [];
    const files: string[] = [];
    const oldFile = "8b29ee9d-7b77-49b7-a753-d63fb1284e39";
    await page.route("**/api/v1/**", async (route) => {
      const req = route.request();
      const path = new URL(req.url()).pathname;
      if (req.method() === "POST" && path.endsWith("/entries")) {
        const record = { ...req.postDataJSON(), version: 1, attachments: [] };
        posted.push(record);
        return route.fulfill({ json: record });
      }
      if (req.method() === "POST" && path.endsWith("/attachments")) {
        files.push(req.headers()["x-attachment-id"]);
        expect(req.postDataBuffer()?.toString()).toContain("PDF from previous shell");
        if (attachmentConfirmed) posted[0] = {
          ...posted[0], version: 2, attachments: [{
            id: files[0], filename: "visit.pdf", mime_type: "application/pdf", size_bytes: 23,
            sha256: "a".repeat(64), created_at: event.occurred_at,
            url: `/api/v1/attachments/${files[0]}`,
          }],
        };
        return route.fulfill({ json: { id: files[0] }, headers: { ETag: '"2"' } });
      }
      if (posted.length && path.endsWith("/" + posted[0].id))
        return route.fulfill({ json: { ...posted[0], version: 2 } });
      await reads(route, posted);
    });
    // Populate the earlier database before opening the upgraded client.
    await page.route("**/legacy-diary", route => route.fulfill({ contentType: "text/html", body: "v1" }));
    await page.goto("/legacy-diary");
    await page.evaluate(async ({ entry, oldFile }) => {
      await new Promise<void>((resolve, reject) => {
        const request = indexedDB.open("neroops", 1);
        request.onupgradeneeded = () => {
          for (const store of ["queue", "entries"]) request.result.createObjectStore(store, { keyPath:"id" });
          request.result.createObjectStore("meta");
        };
        request.onerror = () => reject(request.error);
        request.onsuccess = () => {
          const db = request.result;
          const tx = db.transaction(["entries", "queue"], "readwrite");
          const pdf = new Blob(["PDF from previous shell"], { type: "application/pdf" });
          tx.objectStore("queue").put({
            id: entry.id, status: "failed", entry, error: "Lost response",
            files: [{ id: oldFile, name: "visit.pdf", type: pdf.type, blob: pdf }],
          });
          tx.objectStore("entries").put({ ...entry, sync_status: "failed" });
          tx.oncomplete = () => { db.close(); resolve(); };
          tx.onabort = () => reject(tx.error);
        };
      });
    }, { entry: event, oldFile });
    await history(page);
    await expect(page.getByText("С телефона")).toBeVisible();
    await expect(page.getByRole("button", { name: "Сверить" })).toBeVisible({ timeout: 3000 });
    expect(posted).toHaveLength(0);
    await page.getByRole("button", { name: "Сверить" }).click();
    const dialog = page.getByRole("dialog");
    await expect(dialog).toContainText("Нет записи");
    await expect(dialog).toContainText("visit.pdf");
    await dialog.getByRole("button", { name: "Сохранить копию" }).click();
    if (attachmentConfirmed) {
      await expect(page.getByText("Сохранено")).toBeVisible();
    } else {
      await expect(page.getByText("Сервер не подтвердил все вложения", { exact: false })).toBeVisible();
      await page.reload();
      await page.getByRole("button", { name: "История" }).click();
      await page.getByRole("button", { name: "Сверить" }).click();
      await expect(dialog).toContainText("visit.pdf");
      const savedBytes = await page.evaluate(async (id) => {
        const { getQueue } = await import("/src/db.ts");
        return (await getQueue()).find((item) => item.id === id)?.files[0]?.blob.text();
      }, posted[0].id);
      expect(savedBytes).toBe("PDF from previous shell");
    }
    expect(posted).toHaveLength(1);
    expect(posted[0].id).not.toEqual(event.id);
    expect(posted[0].note).toEqual(event.note);
    expect(files).toHaveLength(1);
    expect(files[0]).not.toEqual(oldFile);
  });
}

test("accepts the existing version after 409 without creating a second entry", async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 740 });
  let server: typeof event | undefined;
  let attempts = 0;
  await page.route("**/api/v1/**", async (route) => {
    const req = route.request();
    if (req.method() === "POST") {
      attempts++;
      server = { ...event, id: req.postDataJSON().id, note: "Серверный вариант" };
      return route.fulfill({ status: 409, json: { detail: "Already exists" } });
    }
    if (server && req.url().endsWith("/" + server.id)) return route.fulfill({ json: server });
    await reads(route, server ? [server] : []);
  });
  await history(page);
  await page.getByRole("button", { name: "Добавить", exact: true }).click();
  await page.locator("textarea").fill("Вариант из браузера");
  await page.getByRole("button", { name: "Записать" }).click();
  await page.getByRole("button", { name: "Сверить" }).click();
  const dialog = page.getByRole("dialog");
  await expect(dialog).toContainText("Серверный вариант");
  await expect(dialog).toContainText("Вариант из браузера");
  await expect.poll(() => dialog.evaluate((element) => element.scrollWidth <= element.clientWidth)).toBe(true);
  page.once("dialog", (message) => message.dismiss());
  await dialog.getByRole("button", { name: "Принять вариант сервера" }).click();
  await expect(dialog).toBeVisible();
  page.once("dialog", (message) => message.accept());
  await dialog.getByRole("button", { name: "Принять вариант сервера" }).click();
  await expect(page.getByText("Сохранено")).toBeVisible();
  await history(page);
  await expect(page.getByText("Серверный вариант")).toBeVisible();
  await expect(page.getByText("Вариант из браузера")).toHaveCount(0);
  expect(attempts).toBe(1);
});

test("a delayed edit freezes fields and releases the draft without closing a later edit", async ({ page }) => {
  await page.clock.install();
  let reply!: () => void;
  const delayed = new Promise<void>(resolve => { reply = resolve; });
  let delivered = false;
  await page.route("**/api/v1/**", async route => {
    const req = route.request();
    if (req.method() !== "PATCH") return reads(route, [event]);
    await delayed;
    await route.fulfill({ json: { ...event, ...req.postDataJSON(), version: 4 } });
    delivered = true;
  });
  await history(page);
  await page.getByRole("button", { name: "Изменить" }).click();
  const form = page.getByRole("dialog");
  const note = form.getByRole("textbox", { name: "Заметка", exact: true });
  const close = form.getByRole("button", { name: "Закрыть" });
  await note.fill("Черновик до отправки");
  const sent = page.waitForRequest(req => req.method() === "PATCH");
  await form.getByRole("button", { name: "Сохранить изменения" }).click();
  await sent;
  try {
    await expect(note).toBeDisabled({ timeout: 1000 });
    await expect(form.getByLabel("Что ел")).toBeDisabled();
    await page.clock.fastForward(21_000);
    await expect(form.getByRole("alert")).toContainText("Сервер мог сохранить изменения");
    await expect(note).toHaveValue("Черновик до отправки");
    await expect(close).toBeEnabled();
    await note.fill("Продолжаю редактировать");
  } finally {
    reply();
  }
  await expect.poll(() => delivered).toBeTruthy();
  await expect(note).toHaveValue("Продолжаю редактировать");
  await close.click();
  await expect(form).toHaveCount(0);
});
