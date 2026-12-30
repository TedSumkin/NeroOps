import { expect, test } from "@playwright/test";
import type { HealthReport, Summary } from "../src/types";

test("loads health analytics and keeps basic reports available after a failure or offline", async ({ page, context }) => {
  let recorded: HealthReport["recorded_days"] = { current: 1, previous: 1 };
  await page.route("**/api/v1/**", async (route) => {
    const url = new URL(route.request().url());
    const from = url.searchParams.get("from") ?? "";
    const to = url.searchParams.get("to") ?? "";
    const summary: Summary = {
      from_date: from, to_date: to, total_entries: 3, counts_by_type: { feeding: 3 },
      symptom_counts: {}, average_scores: { energy: 1 }, weight_series: [], daily_counts: [],
    };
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

  await expect(page.getByText("1 из 2", { exact: true })).toBeVisible();
  await expect(page.getByText("Бодрость на прогулке", { exact: true })).toBeVisible();
  await expect(page.getByText("+1 к прошлому периоду", { exact: true })).toBeVisible();
  await expect(page.getByText("сухой корм", { exact: true })).toBeVisible();

  await expect(page.getByText(/Дней с записями за этот период — 1 из 2/)).toBeVisible();
  await expect(page.getByText(/По пропускам нельзя судить о самочувствии/)).toBeVisible();
  recorded = { current: 1, previous: 0 };
  await page.getByLabel("По", { exact: true }).fill("2026-01-06");
  await expect(page.getByText(/За прошлый период записей нет/)).toBeVisible();
  await expect(page.getByText(/к прошлому периоду/)).toHaveCount(0);
  await expect(page.getByText("Дни без записанных симптомов")).toBeVisible();
  recorded = { current: 0, previous: 1 };
  await page.getByLabel("По", { exact: true }).fill("2026-01-07");
  await expect(page.getByText(/За выбранный период записей нет/)).toBeVisible();
  await expect(page.getByText("Дни без записанных симптомов")).toHaveCount(0);
  await expect(page.getByText(/к прошлому периоду/)).toHaveCount(0);

  recorded = undefined;
  await page.getByLabel("По", { exact: true }).fill("2026-01-08");
  await expect(page.getByText(/нет данных о заполнении прошлого периода/)).toBeVisible();
  await expect(page.getByText(/к прошлому периоду/)).toHaveCount(0);
  await expect(page.getByText("Дни без записанных симптомов")).toBeVisible();

  await page.route("**/api/v1/reports/health?*", (route) => route.fulfill({ status: 503 }));
  await page.getByLabel("По", { exact: true }).fill("2026-01-05");
  await expect(page.getByText("Не удалось загрузить аналитику здоровья")).toBeVisible();
  await expect(page.getByText("Общая бодрость", { exact: true })).toBeVisible();
  await expect(page.locator(".score-report").getByText("1", { exact: true })).toBeVisible();

  await context.setOffline(true);
  await expect(page.getByText(/Аналитика здоровья требует связи с сервером/)).toBeVisible();
  await expect(page.getByRole("heading", { name: "Активность" })).toBeVisible();
  await expect(page.getByRole("heading", { name: "Симптомы после кормления" })).toHaveCount(0);
});
