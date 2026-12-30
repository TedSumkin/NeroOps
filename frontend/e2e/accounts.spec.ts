import { expect, test } from "@playwright/test";

test("verifies the address before accepting a password and supports recovery", async ({ page }) => {
  const sent: string[] = [];
  await page.route("**/api/v1/auth/**", async (route) => {
    const request = route.request();
    const action = new URL(request.url()).pathname.split("/").at(-1)!;
    if (action === "status") return route.fulfill({ json: { enabled: true } });
    expect(request.headers()["x-neroops-client"]).toBe("web");
    expect(request.postDataJSON().email).toBe("alice@example.org");
    sent.push(action);
    return route.fulfill({ status: action === "verify" || action === "reset" ? 204 : 202 });
  });
  await page.goto("/");
  await page.getByRole("button", { name: "Создать аккаунт" }).click();
  await page.getByLabel("Электронная почта").fill("alice@example.org");
  await expect(page.getByLabel("Новый пароль")).toHaveCount(0);
  await page.getByRole("button", { name: "Получить код" }).click();
  await page.getByRole("button", { name: "Отправить код ещё раз" }).click();
  await page.getByLabel("Код из письма").fill("example-proof");
  await page.getByLabel("Новый пароль").fill("test only password");
  await page.getByRole("button", { name: "Подтвердить почту" }).click();
  await page.getByRole("button", { name: "Забыли пароль?" }).click();
  await page.getByRole("button", { name: "Получить код" }).click();
  await page.getByLabel("Код из письма").fill("example-reset");
  await page.getByLabel("Новый пароль").fill("test reset password");
  await page.getByRole("button", { name: "Сохранить пароль" }).click();
  await expect(page.getByRole("button", { name: "Войти", exact: true })).toBeVisible();
  expect(sent).toEqual(["register", "resend", "verify", "forgot", "reset"]);
});

test("never displays or sends another account's offline queue after switching", async ({ page }) => {
  let id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
  const second = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
  const identity = () => ({ enabled: true, id, email: id[0] + "@example.org", expires: 2147483647 });
  let creates = 0;
  await page.route("**/api/v1/**", async (route) => {
    const r = route.request();
    const path = new URL(r.url()).pathname;
    if (path.endsWith("/status")) return route.fulfill({ json: id ? identity() : { enabled: true } });
    if (path.endsWith("/login")) {
      id = second;
      return route.fulfill({ json: identity() });
    }
    if (path.endsWith("/health")) return route.fulfill({ json: { status: "ok" } });
    expect(r.headers()["x-neroops-account"]).toBe(id);
    if (path.endsWith("/logout")) {
      id = "";
      return route.fulfill({ status: 204 });
    }
    if (path.endsWith("/bootstrap")) return route.fulfill({ json: {
      pet: { id, name: id === second ? "Мира" : "Рэй", species: "dog" },
      entry_types: [], capabilities: { safe_retries: true },
      recent_entries: [], server_time: new Date().toISOString(),
    } });
    if (r.method() === "POST") {
      creates++;
      return route.abort("connectionrefused");
    }
    return route.fulfill({ json: { items: [], total: 0 } });
  });
  await page.goto("/");
  await expect(page.getByRole("heading", { name: "Рэй", exact: true })).toBeVisible();
  await expect(page.getByRole("heading", { name: "Как Рэй сегодня?" })).toBeVisible();
  await page.getByRole("button", { name: "Начать прогулку" }).click();
  await expect(page.getByRole("button", { name: "Завершить прогулку" })).toBeVisible();
  await page.getByRole("button", { name: "Добавить" }).first().click();
  await page.getByLabel("Заголовок").fill("Только для Рэя");
  await page.getByRole("button", { name: "Записать", exact: true }).click();
  await expect.poll(() => creates).toBeGreaterThan(0);
  await page.getByRole("button", { name: "Ещё" }).click();
  await expect(page.getByRole("heading", { name: "Профиль · Рэй" })).toBeVisible();
  await page.getByRole("button", { name: "Выйти", exact: true }).click();
  await page.getByLabel("Электронная почта").fill("b@example.org");
  await page.getByLabel("Пароль", { exact: true }).fill("some synthetic password");
  await page.getByRole("button", { name: "Войти", exact: true }).click();
  const before = creates;
  await expect(page.getByRole("heading", { name: "Мира", exact: true })).toBeVisible();
  await expect(page.getByRole("button", { name: "Начать прогулку" })).toBeVisible();
  await expect(page.getByRole("button", { name: "Завершить прогулку" })).toHaveCount(0);
  await page.getByRole("button", { name: "История" }).click();
  await expect(page.getByText("Только для Рэя")).toHaveCount(0);
  await page.reload();
  await expect(page.getByRole("heading", { name: "Как Мира сегодня?" })).toBeVisible();
  await page.getByRole("button", { name: "Ещё" }).click();
  await expect(page.getByRole("heading", { name: "Профиль · Мира" })).toBeVisible();
  await expect(page.getByLabel("Имя")).toHaveValue("Мира");
  await expect(page.locator("body")).not.toContainText(/Неро|Рэй|Только для Рэя/);
  expect(creates).toBe(before);
});

for (const signal of ["focus", "online", "timer"]) {
  test(`closes a revoked or replaced online account on ${signal}`, async ({ page }) => {
    const id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
    const next = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
    let current = id;
    let checks = 0;
    await page.route("**/api/v1/**", async (route) => {
      const path = new URL(route.request().url()).pathname;
      if (path.endsWith("/status")) {
        checks++;
        return route.fulfill({ json: {
          enabled: true, id: current || undefined, expires: 2147483647,
        } });
      }
      if (path.endsWith("/bootstrap")) return route.fulfill({ json: {
        pet: { id: current, name: current === id ? "Рэй" : "Мира", species: "dog" },
        recent_entries: [], entry_types: [], capabilities: { safe_retries: true },
      } });
      return route.fulfill({ json: { status: "ok", items: [], total: 0 } });
    });
    await page.goto("/");
    await expect(page.getByRole("heading", { name: "Рэй", exact: true })).toBeVisible();
    const initial = checks;
    current = signal === "focus" ? next : "";
    if (signal !== "timer") await page.evaluate((event) => window.dispatchEvent(new Event(event)), signal);
    const expected = signal === "focus" ? "Мира" : "Вход в дневник";
    await expect(page.getByRole("heading", { name: expected, exact: true }))
      .toBeVisible({ timeout: signal === "timer" ? 9000 : 4000 });
    expect(checks).toBeGreaterThan(initial);
    await expect(page.locator("body")).not.toContainText(/Рэй/);
  });
}
