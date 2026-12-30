import { expect, test } from "@playwright/test";
import type { HealthReport, Summary } from "../src/types";

test("loads health analytics and keeps basic reports available after a failure or offline", async ({ page, context }) => {
  let recorded: HealthReport["recorded_days"] = { current: 1, previous: 1 };
  await page.route("**/api/v1/**", async (route) => {
    const url = new URL(route.request().url());
    const from = url.searchParams.get("from") ?? "";
    const to = url.searchParams.get("to") ?? "";
    const empty = recorded?.current === 0;
    const days = (Date.parse(to) - Date.parse(from)) / 86_400_000 + 1;
    const summary: Summary = {
      from_date: from, to_date: to, total_entries: empty ? 0 : 3,
      counts_by_type: empty ? {} : { feeding: 3 },
      symptom_counts: {}, average_scores: empty ? {} : { energy: 1 }, weight_series: [],
      daily_counts: empty ? [] : recorded?.current === 2
        ? [{ date: from, count: 2 }, { date: to, count: 1 }] : [{ date: from, count: 3 }],
    };
    if (url.pathname.endsWith("/auth/status")) return route.fulfill({ json: { enabled: false } });
    if (url.pathname.endsWith("/bootstrap")) {
      return route.fulfill({ json: {
        pet: { id: "pet", name: "Неро", species: "dog", breed: null, birth_date: null },
        entry_types: [], recent_entries: [], server_time: new Date().toISOString(),
      } });
    }
    if (url.pathname.endsWith("/entries")) {
      return route.fulfill({ json: { items: [], total: 0 } });
    }
    if (url.pathname.endsWith("/reports/summary")) return route.fulfill({ json: summary });
    if (url.pathname.endsWith("/reports/health")) {
      const report: HealthReport = {
        comparison: {
          current: {
            from_date: from, to_date: to, period_days: 2, symptom_free_days: 1,
            symptom_free_day_share: 0.5, symptom_days: 1, total_symptom_episodes: 2,
            symptom_episodes_per_7_days: 7, symptom_counts: { reflux: 2 },
            average_scores: { walk_energy: 4 },
          },
          previous: {
            from_date: "2026-01-01", to_date: "2026-01-02", period_days: 2,
            symptom_free_days: 2, symptom_free_day_share: 1, symptom_days: 0,
            total_symptom_episodes: 0, symptom_episodes_per_7_days: 0, symptom_counts: {},
            average_scores: { walk_energy: 3 },
          },
          symptom_free_day_share: { current: 0.5, previous: 1, absolute: -0.5, relative: -0.5 },
          symptom_episodes_per_7_days: { current: 7, previous: 0, absolute: 7, relative: null },
          average_scores: { walk_energy: { current: 4, previous: 3, absolute: 1, relative: 1 / 3 } },
        },
        food_associations: [{
          food: "сухой корм", feeding_count: 3, feedings_followed_by_symptom: 1,
          association_rate: 1 / 3, symptom_counts: { reflux: 2 }, median_latency_hours: 2,
        }],
      };
      if (empty) {
        report.comparison.current = { ...report.comparison.previous, from_date: from, to_date: to, average_scores: {} };
        report.comparison.average_scores = {};
        report.food_associations = [];
      }
      for (const period of [report.comparison.current, report.comparison.previous]) {
        period.period_days = days;
        period.symptom_free_days = days - period.symptom_days;
      }
      return route.fulfill({ json: { ...report, recorded_days: recorded } });
    }
    return route.fulfill({ json: { status: "ok" } });
  });

  await page.goto("/");
  await page.getByRole("button", { name: "Отчёты" }).click();
  await page.getByLabel("С", { exact: true }).fill("2026-01-03");
  const selectedReport = page.waitForResponse((response) => {
    const url = new URL(response.url());
    return url.pathname.endsWith("/reports/health")
      && url.searchParams.get("from") === "2026-01-03" && url.searchParams.get("to") === "2026-01-04";
  });
  await page.getByLabel("По", { exact: true }).fill("2026-01-04");
  await selectedReport;

  const gaps = page.getByRole("region", { name: "Дни без записей" });
  const checkGaps = async (current: string, previous: string) => {
    await expect(gaps.getByText("Выбранный период").locator("..")).toContainText(current);
    await expect(gaps.getByText("Прошлый период").locator("..")).toContainText(previous);
  };
  await expect(page.locator(".health-report-list").getByText("1 из 2", { exact: true })).toBeVisible();
  await checkGaps("1 из 2", "1 из 2");
  await expect(page.getByText("Бодрость на прогулке", { exact: true })).toBeVisible();
  await expect(page.getByText("+1 к прошлому периоду", { exact: true })).toBeVisible();
  await expect(page.getByText("сухой корм", { exact: true })).toBeVisible();

  await expect(page.getByText(/Дней с записями за этот период — 1 из 2/)).toBeVisible();
  await expect(page.getByText(/По пропускам нельзя судить о самочувствии/)).toBeVisible();
  recorded = { current: 2, previous: 2 };
  await page.getByLabel("По", { exact: true }).fill("2026-01-06");
  await page.getByLabel("По", { exact: true }).fill("2026-01-04");
  await checkGaps("0 из 2", "0 из 2");
  recorded = { current: 1, previous: 0 };
  await page.getByLabel("По", { exact: true }).fill("2026-01-06");
  await expect(page.getByText(/За прошлый период записей нет/)).toBeVisible();
  await checkGaps("3 из 4", "4 из 4");
  await expect(page.getByText(/к прошлому периоду/)).toHaveCount(0);
  await expect(page.getByText("Дни без записанных симптомов")).toBeVisible();
  recorded = { current: 0, previous: 1 };
  await page.getByLabel("По", { exact: true }).fill("2026-01-07");
  await expect(page.getByText(/За выбранный период записей нет/)).toBeVisible();
  await checkGaps("5 из 5", "4 из 5");
  await expect(page.getByText("Дни без записанных симптомов")).toHaveCount(0);
  await expect(page.getByText(/к прошлому периоду/)).toHaveCount(0);

  recorded = undefined;
  await page.getByLabel("По", { exact: true }).fill("2026-01-08");
  await expect(page.getByText(/нет данных о заполнении прошлого периода/)).toBeVisible();
  await checkGaps("5 из 6", "Нет данных");
  await expect(page.getByText(/к прошлому периоду/)).toHaveCount(0);
  await expect(page.getByText("Дни без записанных симптомов")).toBeVisible();

  await page.route("**/api/v1/reports/health?*", (route) => route.fulfill({ status: 503 }));
  await page.getByLabel("По", { exact: true }).fill("2026-01-05");
  await expect(page.getByText("Не удалось загрузить аналитику здоровья")).toBeVisible();
  await expect(page.getByText("Общая бодрость", { exact: true })).toBeVisible();
  await checkGaps("2 из 3", "Нет данных");
  await expect(page.locator(".score-report").getByText("1", { exact: true })).toBeVisible();

  await context.setOffline(true);
  await expect(page.getByText(/Аналитика здоровья требует связи с сервером/)).toBeVisible();
  await expect(page.getByRole("heading", { name: "Активность" })).toBeVisible();
  await expect(page.getByRole("heading", { name: "Симптомы после кормления" })).toHaveCount(0);
});

for (const scenario of ["delayed", "failed", "deleted", "created", "queued"] as const) {
  test(`does not mix incompatible health and summary data (${scenario})`, async ({ page }) => {
    const legacy = scenario === "delayed" || scenario === "failed";
    const withSummaryEntries = scenario === "deleted";
    const withHealthEntries = scenario === "created";
    const { promise: waitForSummary, resolve: release } = Promise.withResolvers<void>();
    await page.route("**/api/v1/**", async (route) => {
      const url = new URL(route.request().url());
      const from = url.searchParams.get("from");
      const to = url.searchParams.get("to");
      if (url.pathname.endsWith("/auth/status")) return route.fulfill({ json: { enabled: false } });
      if (url.pathname.endsWith("/bootstrap")) return route.fulfill({ json: {
        pet: { id: "pet", name: "Неро", species: "dog", breed: null, birth_date: null },
        entry_types: [], recent_entries: [], server_time: new Date().toISOString(),
        capabilities: { safe_retries: true, require_if_match: true },
      } });
      if (url.pathname.endsWith("/entries")) {
        if (route.request().method() === "POST") return route.abort("connectionrefused");
        return route.fulfill({ json: { items: [], total: 0 } });
      }
      if (url.pathname.endsWith("/reports/summary")) {
        if (scenario === "delayed") await waitForSummary;
        if (scenario === "failed") return route.fulfill({ status: 503 });
        return route.fulfill({ json: {
          from_date: from, to_date: to, total_entries: withSummaryEntries ? 1 : 0,
          counts_by_type: withSummaryEntries ? { note: 1 } : {}, average_scores: {},
          symptom_counts: {}, weight_series: [], daily_counts: withSummaryEntries ? [{ date: to, count: 1 }] : [],
        } });
      }
      if (url.pathname.endsWith("/reports/health")) {
        const period = { from_date: from, to_date: to, period_days: 31, symptom_free_days: 31,
          symptom_days: 0, symptom_counts: {}, average_scores: {}, total_symptom_episodes: 0,
          symptom_free_day_share: 1, symptom_episodes_per_7_days: 0 };
        return route.fulfill({ json: {
          recorded_days: legacy ? undefined : { current: withHealthEntries ? 1 : 0, previous: 0 },
          comparison: { current: period, previous: period, average_scores: {},
            symptom_free_day_share: { absolute: 0 }, symptom_episodes_per_7_days: { absolute: 0 } },
          food_associations: [],
        } });
      }
      return route.fulfill({ json: { status: "ok" } });
    });

    await page.goto("/");
    if (scenario === "queued") {
      await page.getByRole("button", { name: "Добавить" }).click();
      await page.getByLabel("Заголовок").fill("Локальная запись");
      await page.getByRole("textbox", { name: "Заметка", exact: true }).fill("Ожидает отправки");
      await page.getByRole("button", { name: "Записать" }).click();
      await expect(page.getByText("Не отправлено")).toBeVisible();
    }
    const received = scenario === "queued" ? undefined : page.waitForResponse("**/reports/health?*");
    await page.getByRole("button", { name: "Отчёты" }).click();
    await received;
    if (scenario === "delayed") {
      await expect(page.getByText(/Жду сводку/)).toBeVisible();
      await expect(page.getByText("Дни без записанных симптомов")).toHaveCount(0);
      await expect(page.getByText("Симптомы после кормления")).toHaveCount(0);
      release();
      await expect(page.getByText(/За выбранный период записей нет/)).toBeVisible();
    } else if (scenario === "queued") {
      await expect(page.getByText(/Есть неотправленные записи/)).toBeVisible();
    } else if (scenario === "failed") {
      await expect(page.getByText(/Не удалось загрузить сводку/)).toBeVisible();
    } else {
      await expect(page.getByText(/Данные изменились/)).toBeVisible();
      await expect(page.getByRole("button", { name: "Обновить отчёт" })).toBeVisible();
    }
    await expect(page.locator(".report-lead strong")).toHaveText(withSummaryEntries || scenario === "queued" ? "1" : "0");
    if (scenario !== "delayed") await expect(page.getByText(/За выбранный период записей нет/)).toHaveCount(0);
    await expect(page.getByText("Дни без записанных симптомов")).toHaveCount(0);
    await expect(page.getByText("Симптомы после кормления")).toHaveCount(0);
  });
}

test.describe("diary time zone", () => {
  test.use({ timezoneId: "UTC" });

  test("keeps Moscow dates and missing days offline, after restart and on summary failure", async ({ page, context }) => {
    await page.clock.setFixedTime(new Date("2026-01-02T22:00:00Z"));
    const entries = [
      "2026-01-02T20:59:59Z", // Outside January 3 in Moscow.
      "2026-01-02T21:30:00Z",
      "2026-01-04T00:00:00Z", // January 4 in Moscow.
    ].map((occurred_at, index) => ({
      id: String(index), pet_id: "pet", type: "weight", note: null,
      occurred_at, payload: { weight_kg: 24 + index }, attachments: [],
    }));
    let unavailable = false;
    let summaryFailure = false;
    await page.route("**/api/v1/**", async (route) => {
      const url = new URL(route.request().url());
      if (url.pathname.endsWith("/auth/status")) return route.fulfill({ json: { enabled: false } });
      if (unavailable) return route.abort("connectionrefused");
      if (url.pathname.endsWith("/bootstrap")) return route.fulfill({ json: {
        pet: { id: "pet", name: "Неро", species: "dog", breed: null, birth_date: null },
        entry_types: [], recent_entries: entries, timezone: "Europe/Moscow",
        server_time: new Date().toISOString(),
      } });
      if (url.pathname.endsWith("/entries")) return route.fulfill({ json: { items: entries, total: 3 } });
      if (url.pathname.endsWith("/reports/health")) return route.fulfill({ status: 503 });
      if (url.pathname.endsWith("/reports/summary")) {
        if (summaryFailure) return route.fulfill({ status: 503 });
        return route.fulfill({ json: {
          from_date: url.searchParams.get("from"), to_date: url.searchParams.get("to"),
          total_entries: 1, counts_by_type: { weight: 1 }, symptom_counts: {}, average_scores: {},
          daily_counts: [{ date: "2026-01-03", count: 1 }],
          weight_series: [{ occurred_at: entries[1].occurred_at, weight_kg: 25 }],
        } });
      }
      return route.fulfill({ json: { status: "ok" } });
    });

    const report = page.getByRole("button", { name: "Отчёты" });
    const start = page.getByLabel("С", { exact: true });
    const end = page.getByLabel("По", { exact: true });
    const assertJanuaryThird = async () => {
      await expect(page.locator(".report-lead strong")).toHaveText("1");
      await expect(page.locator(".weight-list")).toContainText("25 кг");
      await expect(page.locator(".weight-list")).toContainText("00:30");
      await expect(page.locator(".bar-column span")).toHaveText("3");
      await expect(page.getByRole("region", { name: "Дни без записей" })).toContainText("0 из 1");
    };
    await page.goto("/");
    await report.click();
    await expect(start).toHaveValue("2025-12-04");
    await expect(end).toHaveValue("2026-01-03");
    await start.fill("2026-01-03");
    await assertJanuaryThird();
    await context.setOffline(true);
    await expect(page.getByText(/Аналитика здоровья требует связи/)).toBeVisible();
    await assertJanuaryThird();

    // The dev server still serves the app shell, but the diary is unreachable.
    unavailable = true;
    await context.setOffline(false);
    await page.reload();
    await report.click();
    await expect(page.getByText(/Аналитика здоровья требует связи/)).toBeVisible();
    await expect(end).toHaveValue("2026-01-03");
    await start.fill("2026-01-03");
    await assertJanuaryThird();
    unavailable = false;
    summaryFailure = true;
    await page.getByRole("button", { name: "Офлайн" }).click();
    await expect(page.getByText(/Не удалось загрузить сводку/)).toBeVisible();
    await assertJanuaryThird();
  });
});
