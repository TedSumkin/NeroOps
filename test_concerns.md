# Test concerns for health analytics

This checklist tracks test coverage and remaining gaps around
`backend/neroops/services/health_analytics.py` and
`tests/test_health_analytics.py`. A checked item has a passing test that
exercises the stated behavior.

## Current check results

- `.venv/bin/pytest -q` passed all 105 Python tests, including the health report API.
- `.venv/bin/ruff check backend tests` passed.

## `count_symptom_free_days`

- [x] changing the episode count from 1 to 2 leaves the number of symptom-free
  days unchanged.
- [x] the out-of-period test asserts the exact number of symptom-free days.
- [x] the out-of-period test uses only symptoms strictly before or after the
  period.
- [x] `2026-06-14 21:30 UTC` falls on `2026-06-15` in `Europe/Moscow`.
- [x] an invalid range of `date` objects raises `ValueError` with empty input.
- [x] non-symptom entries do not make a day symptomatic.

## `symptom_count`

- [x] empty list returns `{}`.
- [x] only `EntryType.symptom` entries are counted.
- [x] entries outside the inclusive period are ignored.
- [x] `payload["count"]` is summed, not row count.
- [x] multiple rows with the same category are accumulated.
- [x] missing `count` falls back to `1`.
- [x] missing `category` follows the agreed defensive category from the contract.
- [x] zero-count categories are excluded.
- [x] timezone boundary near midnight.
- [x] invalid date range raises `ValueError`.
- [x] naive datetime raises `ValueError`.

## `symptom_frequency`

- [x] the 14-day example checks weekly rates of `2.0` and `0.5` for counts of 4
  and 1.
- [x] `payload["count"]` affects frequency, instead of counting symptom rows.
- [x] missing `count` falls back to `1`.
- [x] missing `category` follows the agreed defensive category.
- [x] entries outside the period are ignored with exact expected output.
- [x] categories with zero count are excluded.
- [x] no rounding is performed.
- [x] invalid date range raises `ValueError`.
- [x] naive datetime raises `ValueError`.
- [x] timezone boundary near midnight.

## `count_state_statistics`

- [x] empty input.
- [x] only `EntryType.walk`, `EntryType.feeding`, `EntryType.wellbeing`, and
  `EntryType.training` are included. The exclusion test checks entries of other types.
- [x] entries outside the inclusive period are ignored.
- [x] multiple entries on one day are handled correctly.
- [x] statistics are not rounded. The mean assertion checks the repeating decimal
  `5 / 3`.
- [x] timezone boundary near midnight.
- [x] naive datetime raises `ValueError`.
- [x] invalid date range raises `ValueError`.
- [x] bool scores raise `TypeError`.
- [x] repeated calls return equal results.
- [x] inputs remain unchanged. The repeat-call test checks the payload snapshot.

## `build_health_period_metrics`

- [x] all `HealthPeriodMetrics` fields are populated.
- [x] `period_days` uses the inclusive formula.
- [x] `symptom_free_days` follows the symptom-free-days function.
- [x] `symptom_free_day_share = symptom_free_days / period_days`.
- [x] `symptom_days = period_days - symptom_free_days`.
- [x] `symptom_counts` contains absolute episode counts.
- [x] `total_symptom_episodes = sum(symptom_counts.values())`.
- [x] `symptom_episodes_per_7_days = total_symptom_episodes / period_days * 7`
  for a 14-day period.
- [x] `average_scores` uses the contract keys, separates walk energy from
  wellbeing energy, and omits scores with no values.
- [x] bool and non-numeric scores are ignored in averages.
- [x] entries outside the period are ignored.
- [x] timezone boundary near midnight.
- [x] invalid date range raises `ValueError`.
- [x] naive datetime raises `ValueError`.
- [x] output validates as `HealthPeriodMetrics`.

## `compare_health_periods`

The tests in `tests/test_compare_health_periods.py` cover the behavior below.

- [x] accepts two already-built `HealthPeriodMetrics` objects and returns a
  `PeriodComparison` with the corresponding `current` and `previous` metrics.
- [x] absolute delta is always `current - previous`.
- [x] relative delta is `absolute / abs(previous)`.
- [x] previous value `0` gives `relative is None`.
- [x] deltas retain fractional precision and the input metrics remain unchanged.
- [x] for periods of different lengths, compares `symptom_free_day_share` and
  `symptom_episodes_per_7_days` using the values in the supplied metrics.
- [x] `average_scores` contains a delta for every key present in both periods
  and omits keys present in only one period. `energy` and `walk_energy` are
  compared separately by key.
- [x] `MetricDelta` has no `improved` field.

## `find_food_symptom_associations`

The tests in `tests/test_find_food_symptom_associations.py` cover the behavior below.

- [x] empty list returns `[]`.
- [x] `window_hours <= 0` or `window_hours > 168` raises `ValueError`.
- [x] `min_feedings < 1` raises `ValueError`.
- [x] naive datetime raises `ValueError`.
- [x] matching is independent of input order and preserves the input entries.
  For feedings with the same timestamp, the largest `id` wins.
- [x] each symptom is assigned to at most one feeding, the nearest previous one.
- [x] a symptom exactly `window_hours` after a feeding is within the window.
  A symptom with a greater delay is outside it.
- [x] a symptom at the same timestamp as a feeding is never assigned to that
  feeding, since the delay must be strictly positive.
- [x] food names that differ only in surrounding whitespace or case are grouped
  under the same `str(payload["food"]).strip().casefold()` key.
- [x] `payload["count"]` is summed in `symptom_counts`. A symptom with missing
  count and category contributes one episode to `other`.
- [x] `median_latency_hours` uses one delay per assigned symptom record,
  regardless of its episode count. With an even number of delays, it takes
  the mean of the two middle values.
- [x] multiple assigned symptoms for one feeding contribute one to
  `feedings_followed_by_symptom`.
- [x] foods with `feeding_count < min_feedings` are excluded. Foods at the
  threshold are included.
- [x] `association_rate = feedings_followed_by_symptom / feeding_count`.
- [x] results are sorted by `association_rate desc`, `feeding_count desc`,
  `food asc`.

## Health report API

- [x] `GET /api/v1/reports/health` returns the selected dates and the immediately
  preceding period of equal length, using the configured local timezone.
- [x] food associations only use feedings and symptoms within the selected dates.
- [x] an empty single-day period returns valid metrics and no food associations.
- [x] an inverted date range returns HTTP 400.

## PWA reports

- [x] changing the report dates requests updated health analytics.
- [x] the report renders symptom metrics, separate walk scores, score changes
  and food associations from the API response.
- [x] the basic report remains available offline.
