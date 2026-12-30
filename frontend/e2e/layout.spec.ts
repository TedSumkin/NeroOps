import { expect, test, type Page } from "@playwright/test";

const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });

async function openDiary(page: Page, name = "Неро") {
  await page.route("**/api/v1/**", async route => {
    const path = new URL(route.request().url()).pathname;
    if (path.endsWith("/auth/status")) return route.fulfill({ json: { enabled: false } });
    if (path.endsWith("/bootstrap")) return route.fulfill({ json: {
      pet: { id: "pet", name, species: "dog" }, recent_entries: [], entry_types: [],
    } });
    if (path.includes("/reports/")) return route.fulfill({ status: 503 });
    return route.fulfill({ json: { items: [], total: 0 } });
  });
  await page.goto("/");
  await expect(button(page, "Начать прогулку")).toBeVisible();
}

async function fits(page: Page) {
  const issues = await page.evaluate(() => {
    const elements = document.querySelectorAll("html, body, main, dialog, form, .date-range, .bottom-nav, .bottom-nav button, .quick-action");
    return Array.from(elements).filter(el => el.scrollWidth > el.clientWidth + 1)
      .map(el => [el.tagName, el.className, el.clientWidth, el.scrollWidth]);
  });
  expect(issues).toEqual([]);
}

for (const width of [320, 375]) {
  test("readable navigation and controls at " + width, async ({ page }) => {
    await page.setViewportSize({ width, height: 640 });
    await openDiary(page);
    const controls = page.locator("nav button, .connection-pill, .all-actions, .quick-action");
    const tooSmall = await controls.evaluateAll(nodes => nodes.filter(node => {
      const { width, height } = node.getBoundingClientRect();
      return width < 44 || height < 44 || parseFloat(getComputedStyle(node).fontSize) < 12;
    }).map(node => node.textContent));
    expect(tooSmall).toEqual([]);
    const contrast = await page.locator("nav button:not(.active)").first().evaluate(node => {
      function luminance(color: string) {
        const [r, g, b] = color.match(/\d+/g)!.map(Number).map(v => v / 255)
          .map(v => v < 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4);
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
      }
      const bar = node.closest("nav")!;
      return (luminance(getComputedStyle(bar).backgroundColor) + 0.05) /
        (luminance(getComputedStyle(node).color) + 0.05);
    });
    expect(contrast).toBeGreaterThanOrEqual(4.5);
    for (const label of ["Сегодня", "История", "Отчёты", "Ещё"]) {
      await button(page, label).click();
      await expect(button(page, label)).toHaveAttribute("aria-current", "page");
      await fits(page);
    }
  });
}

test("large type, long names and short viewport leave every field and save reachable", async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 420 });
  await openDiary(page, "Ш".repeat(90));
  await page.addStyleTag({ content: "html {font-size: 150%}" });
  await fits(page);
  await page.locator(".quick-action").filter({ hasText: "Симптом" }).click();
  await fits(page);
  const save = button(page, "Записать");
  await save.scrollIntoViewIfNeeded();
  await expect(save).toBeInViewport({ ratio: 1 });
  await page.keyboard.press("Escape");
  await button(page, "Отчёты").click();
  await fits(page);
});

test("entry dialog traps keyboard focus and restores the opener on Escape", async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 568 });
  await openDiary(page);
  const open = page.locator(".quick-action").filter({ hasText: "Еда" });
  await open.click();
  const dialog = page.getByRole("dialog", { name: "Кормление" });
  await expect(dialog).toBeVisible();
  await expect(button(page, "Закрыть")).toBeFocused();
  await page.keyboard.press("Shift+Tab");
  await expect(button(page, "Записать")).toBeFocused();
  const score = dialog.getByRole("button", { name: "4", exact: true });
  await score.click();
  await expect(score).toHaveAttribute("aria-pressed", "true");
  await dialog.getByRole("button", { name: "Еда", exact: true }).click();
  await expect(score).toHaveAttribute("aria-pressed", "true");
  await page.keyboard.press("Escape");
  await expect(dialog).toHaveCount(0);
  await expect(open).toBeFocused();
});

test("small screens keep the daily reminder target reachable and return focus to the dose", async ({ page }) => {
  await page.clock.install();
  await page.setViewportSize({ width: 320, height: 568 });
  await openDiary(page);
  await expect(button(page, "Напоминания о лекарствах")).toBeVisible();
  const first = await page.locator(".quick-action").first().boundingBox();
  const nav = await page.getByRole("navigation").boundingBox();
  expect(first!.y + first!.height).toBeLessThanOrEqual(nav!.y);
  await button(page, "Напоминания о лекарствах").click();
  await button(page, "Новое напоминание").click();
  const daily = page.getByRole("checkbox", { name: "Ежедневно" });
  const size = await daily.evaluate(element => element.closest("label")!.getBoundingClientRect().height);
  expect(size).toBeGreaterThanOrEqual(44);
  await daily.check();
  await page.getByLabel("Название препарата").fill("Дневник");
  await fits(page);
  await button(page, "Сохранить напоминание").click();
  await expect(page.getByText("Дневник", { exact: true })).toBeVisible();
  await page.clock.fastForward("01:05:00");
  const record = button(page, "Записать приём");
  await record.click();
  const form = page.getByRole("dialog", { name: "Лекарство" });
  await expect(form.getByLabel("Название", { exact: true })).toHaveValue("Дневник");
  await fits(page);
  await page.keyboard.press("Escape");
  await expect(record).toBeFocused();
  await expect(record).toBeInViewport();
});
