# Test concerns for health analytics

This checklist tracks test coverage and remaining gaps around
`backend/neroops/services/health_analytics.py` and
`tests/test_health_analytics.py`. A checked item has a passing test that
exercises the stated behavior.

## Current check results

On 2026-12-12, these commands ran in the project virtual environment.

- `python -m pytest tests/test_health_analytics.py -q` passed all 59 tests.
- `python -m ruff check tests/test_health_analytics.py backend/neroops/services/health_analytics.py`
  passed.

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
  and 1. The test spells the second category `vomitting` in both input and output.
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
- [ ] only `EntryType.walk`, `EntryType.feeding`, `EntryType.wellbeing`, and
  `EntryType.training` are included. The exclusion test omits symptom entries
  and uses no score fields on the excluded entries.
- [x] entries outside the inclusive period are ignored.
- [x] multiple entries on one day are handled correctly.
- [ ] statistics are not rounded. The current assertions use values ending in
  `.5`, which also pass with rounding to one decimal place.
- [x] timezone boundary near midnight.
- [x] naive datetime raises `ValueError`.
- [x] invalid date range raises `ValueError`.
- [x] bool scores raise `TypeError`.
- [x] repeated calls return equal results.
- [ ] inputs remain unchanged. The repeat-call test compares only the outputs.

## `build_health_period_metrics`

- [x] all `HealthPeriodMetrics` fields are populated.
- [x] `period_days` uses the inclusive formula.
- [x] `symptom_free_days` follows the symptom-free-days function.
- [x] `symptom_free_day_share = symptom_free_days / period_days`.
- [x] `symptom_days = period_days - symptom_free_days`.
- [x] `symptom_counts` contains absolute episode counts.
- [x] `total_symptom_episodes = sum(symptom_counts.values())`.
- [ ] `symptom_episodes_per_7_days = total_symptom_episodes / period_days * 7`
  for periods of different lengths. The formula is implemented and the test uses
  a seven-day period, where the normalized rate equals the raw count.
- [ ] `average_scores` uses the contract keys and omits scores with no values.
  The contract specifies `walk_quality`. The tests expect `quality` and retain
  keys with `None` when there are no values.
- [ ] bool and non-numeric scores are ignored in averages. The existing test
  varies symptom `count`. A bool or string in a score field currently raises
  `TypeError`.
- [x] entries outside the period are ignored.
- [x] timezone boundary near midnight.
- [x] invalid date range raises `ValueError`.
- [x] naive datetime raises `ValueError`.
- [x] output validates as `HealthPeriodMetrics`.

## `compare_health_periods`

The contract describes this function, but implementation and tests are absent.

Needed tests:

- [ ] compares two already-built `HealthPeriodMetrics` objects.
- [ ] absolute delta is always `current - previous`.
- [ ] relative delta is `absolute / abs(previous)`.
- [ ] previous value `0` gives `relative is None`.
- [ ] period length differences do not matter because share/rate fields are used.
- [ ] `average_scores` only compares keys present in both periods.
- [ ] no automatic "improved" interpretation is added.

## `find_food_symptom_associations`

The contract describes this function, but implementation and tests are absent.

Needed tests:

- [ ] empty list returns `[]`.
- [ ] invalid `window_hours` raises `ValueError`.
- [ ] invalid `min_feedings` raises `ValueError`.
- [ ] naive datetime raises `ValueError`.
- [ ] each symptom is assigned to at most one feeding, the nearest previous one.
- [ ] symptom outside the window is ignored.
- [ ] symptom with the same timestamp as feeding is ignored.
- [ ] food names are normalized with `strip().casefold()`.
- [ ] `payload["count"]` is summed in `symptom_counts`.
- [ ] latency is counted once per symptom row, regardless of `count`.
- [ ] foods below `min_feedings` are excluded.
- [ ] results are sorted by `association_rate desc`, `feeding_count desc`,
  `food asc`.
