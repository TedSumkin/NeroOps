from bisect import bisect_left
from collections import Counter, defaultdict
from collections.abc import Sequence
from datetime import UTC, date, datetime, timezone
from statistics import fmean, median
from zoneinfo import ZoneInfo

from neroops.models import Entry, EntryType
from neroops.schemas import (
    FoodSymptomAssociation,
    HealthPeriodMetrics,
    MetricDelta,
    PeriodComparison,
)


def _period_days(from_date: date, to_date: date) -> int:
    """Count concerned period days

    Args:
        from_date: Period start.
        to_date: Period end (included).

    Returns:
        Period length.

    Raises:
        ValueError if to_date < from_date.
    """
    if to_date < from_date:
        raise ValueError(
            f"The end of period occurs before the start, to_date={to_date}, from_date={from_date}"
        )
    return (to_date - from_date).days + 1


def _symptom_count_to_frequencies(
    symptom_counts: dict[str, int], num_days: int
) -> dict[str, float]:
    """Convert symptom counts to frequencies

    Args:
        symptom_counts: dict with symptoms as keys and their counts as values
        num_days: period length (is used to calculate frequency)

    Returns:
        Dictionary with symptoms as keys and their frequency (counts/week)
    """
    return {key: val / num_days * 7 for key, val in symptom_counts.items()}


def _local_date(entry: Entry, tz: timezone | ZoneInfo) -> date:
    """Converts entry occurrence datetime to date

    Args:
        entry: entry in the database with occurrence_at field.
        tz: Specified timezone (ZoneInfo).

    Returns:
        Date of occurrence (date)

    Raises:
        ValueError if tzinfo is not specified in occurrence_at
    """
    if entry.occurred_at.tzinfo is None:
        raise ValueError(...)
    return entry.occurred_at.astimezone(tz).date()


def _filter_entries_by_date(
    entries: Sequence[Entry],
    from_date: date,
    to_date: date,
    local_tz: timezone | ZoneInfo,
) -> Sequence[Entry]:

    entries = [
        entry
        for entry in entries
        if _local_date(entry, local_tz) >= from_date and _local_date(entry, local_tz) <= to_date
    ]
    return entries


def _filter_entries_by_type(entries: Sequence[Entry], entry_type: EntryType) -> Sequence[Entry]:
    return [entry for entry in entries if entry.type == entry_type]


def _filter_entries_by_multiple_types(
    entries: Sequence[Entry], entry_types: set[EntryType] | Sequence[EntryType]
) -> list[Entry]:
    return [entry for entry in entries if entry.type in entry_types]


def symptom_count(
    entries: Sequence[Entry],
    from_date: date,
    to_date: date,
    local_tz: timezone | ZoneInfo | str = "Europe/Moscow",
) -> dict[str, int]:
    """Calculate symptom episode number by category for an inclusive period.

    Only entries with ``EntryType.symptom`` are included. For each symptom, the
    function sums ``payload["count"]`` by category, using ``1`` when the count is
    missing. Categories whose total count is zero are omitted from the result.

    Args:
        entries: Entries to inspect. Non-symptom entries are ignored.
        from_date: Inclusive start date of the period.
        to_date: Inclusive end date of the period.
        local_tz: Timezone used by the caller for period semantics. Strings are
            converted to ``ZoneInfo``.

    Returns:
        Mapping from symptom category to episode count. Returns an empty dict
        when there are no counted symptom episodes.
    """
    if to_date < from_date:
        raise ValueError(f"Incorrect daterange: to_date={to_date}, from_date={from_date}")
    if isinstance(local_tz, str):
        local_tz = ZoneInfo(local_tz)

    entries = _filter_entries_by_date(entries, from_date, to_date, local_tz)
    entries = _filter_entries_by_type(entries, EntryType.symptom)
    output = {}

    # calculate number of symptom occurrences
    for entry in entries:
        category = entry.payload.get("category", "other")
        if category in output:
            output[category] += entry.payload.get("count", 1)
        else:
            output[category] = entry.payload.get("count", 1)

    return {key: val for key, val in output.items() if val}


def count_symptom_free_days(
    entry_list: Sequence[Entry],
    from_date: date,
    to_date: date,
    local_tz: timezone | ZoneInfo | str = "Europe/Moscow",
) -> int:
    """Count local calendar days without any symptom entries.

    The period is inclusive. Multiple entries on the same local date reduce the
    result by one day only. Only ``EntryType.symptom`` affects the count.

    Args:
        entry_list: Diary entries to inspect.
        from_date: Inclusive start date of the local calendar period.
        to_date: Inclusive end date of the local calendar period.
        local_tz: Timezone used to convert ``occurred_at`` before taking the
            calendar date.

    Returns:
        Number of dates in the inclusive period that have no symptoms.

    Raises:
        ValueError: If any entry has a naive ``occurred_at`` datetime.
    """
    if isinstance(local_tz, str):
        local_tz = ZoneInfo(local_tz)

    # check for naive datetimes
    for entry in entry_list:
        if entry.occurred_at.tzinfo is None:
            raise ValueError("Timezone not specified in symptom datetime")

    # calculate number of days with symptoms and subtract it from period_days
    result = _period_days(from_date, to_date)
    entry_list = _filter_entries_by_date(entry_list, from_date, to_date, local_tz)
    entry_list = _filter_entries_by_type(entry_list, EntryType.symptom)
    localized_datetimes = [_local_date(entry, local_tz) for entry in entry_list]
    dates_in_range = set(localized_datetimes)

    result -= len(dates_in_range)
    return result


def symptom_frequency(
    entries: Sequence[Entry],
    from_date: date,
    to_date: date,
    local_tz: timezone | ZoneInfo | str = "Europe/Moscow",
) -> dict[str, float]:
    """Calculate symptom episode frequency by category for an inclusive period.

    Only entries with ``EntryType.symptom`` are included. For each symptom, the
    function sums ``payload["count"]`` by category, using ``1`` when the count is
    missing, then converts each category total to episodes per seven calendar
    days. Categories whose total count is zero are omitted from the result.

    Args:
        entries: Entries to inspect. Non-symptom entries are ignored.
        from_date: Inclusive start date of the period.
        to_date: Inclusive end date of the period.
        local_tz: Timezone used by the caller for period semantics. Strings are
            converted to ``ZoneInfo``.

    Returns:
        Mapping from symptom category to frequency per seven days. Returns an
        empty dict when there are no counted symptom episodes.
    """

    period_days = _period_days(from_date, to_date)
    symptom_counts = symptom_count(entries, from_date, to_date, local_tz)
    return _symptom_count_to_frequencies(symptom_counts, period_days)


def count_state_statistics(
    entries: Sequence[Entry],
    from_date: date,
    to_date: date,
    local_tz: timezone | ZoneInfo | str = "Europe/Moscow",
) -> dict[str, dict[str, float | None]] | dict[str, dict[str, None]] | dict[str, dict[str, float]]:
    # check if daterange is correct
    if from_date > to_date:
        raise ValueError(
            f"The end of period occurs before the start, to_date={to_date}, from_date={from_date}"
        )
    observed_values = [
        "appetite",
        "energy",
        "mood",
        "sleep",
        "pain",
        "quality",
        "engagement",
    ]

    calculated_stats = ["mean", "std", "min", "max"]
    result = {key: {stat_key: None for stat_key in calculated_stats} for key in observed_values}
    # expected result for empty entry list
    if len(entries) == 0:
        return result

    entrytype_to_key = {
        EntryType.walk: ["energy", "quality"],
        EntryType.feeding: ["appetite"],
        EntryType.training: ["engagement"],
        EntryType.wellbeing: ["mood", "sleep", "pain"],
    }

    calculated_stats = ["mean", "std", "min", "max"]
    result = {key: {stat_key: None for stat_key in calculated_stats} for key in observed_values}

    # aggregate
    aggregated_metrics = {key: [] for key in result}

    if isinstance(local_tz, str):
        local_tz = ZoneInfo(local_tz)

    # check for naive naive datetimes
    for entry in entries:
        if entry.occurred_at.tzinfo is None:
            raise ValueError("Timezone not specified in symptom datetime")

    # filter entries
    entries = _filter_entries_by_date(entries, from_date, to_date, local_tz=local_tz)
    entrytype_set = set(
        [EntryType.walk, EntryType.feeding, EntryType.training, EntryType.wellbeing]
    )
    entries = _filter_entries_by_multiple_types(entries, entrytype_set)

    for entry in entries:
        for key in entrytype_to_key[entry.type]:
            prior_result = entry.payload.get(key, None)
            if isinstance(prior_result, bool):
                raise TypeError(f"Boolean value is given as boolean: {key} == {prior_result}")
            aggregated_metrics[key].append(prior_result)

    for key in aggregated_metrics:
        aggregated_metrics[key] = [elem for elem in aggregated_metrics[key] if elem is not None]

    # Only this calculation requires NumPy. The report API can run without it.
    import numpy as np

    for key in result:
        for stat_key in calculated_stats:
            if not aggregated_metrics[key]:
                result[key][stat_key] = None
            else:
                result[key][stat_key] = getattr(np, "nan" + stat_key)(
                    aggregated_metrics[key]
                ).item()

    return result


def _average_scores(entries: Sequence[Entry]) -> dict[str, float]:
    values: dict[str, list[float]] = {}
    for entry in entries:
        fields = {
            "appetite": "appetite",
            "mood": "mood",
            "sleep": "sleep",
            "pain": "pain",
            "engagement": "engagement",
        }
        if entry.type == EntryType.walk:
            fields.update(energy="walk_energy", quality="walk_quality")
        elif entry.type == EntryType.wellbeing:
            fields["energy"] = "energy"

        for source, metric in fields.items():
            value = entry.payload.get(source)
            if isinstance(value, (int, float)) and not isinstance(value, bool):
                values.setdefault(metric, []).append(value)
    return {metric: fmean(scores) for metric, scores in values.items()}


def build_health_period_metrics(
    entries: Sequence[Entry],
    from_date: date,
    to_date: date,
    local_tz: timezone | ZoneInfo | str = "Europe/Moscow",
) -> HealthPeriodMetrics:
    period_days = _period_days(from_date, to_date)
    symptom_free_days = count_symptom_free_days(entries, from_date, to_date, local_tz)
    symptom_counts = symptom_count(entries, from_date, to_date, local_tz)
    total_symptom_episodes = sum(val for val in symptom_counts.values())

    tz = ZoneInfo(local_tz) if isinstance(local_tz, str) else local_tz
    average_scores = _average_scores(_filter_entries_by_date(entries, from_date, to_date, tz))
    hpm = HealthPeriodMetrics(
        from_date=from_date,
        to_date=to_date,
        period_days=period_days,
        symptom_free_days=symptom_free_days,
        symptom_free_day_share=symptom_free_days / period_days,
        symptom_days=period_days - symptom_free_days,
        total_symptom_episodes=total_symptom_episodes,
        symptom_episodes_per_7_days=total_symptom_episodes / period_days * 7,
        symptom_counts=symptom_counts,
        average_scores=average_scores,
    )
    return hpm


def _metric_delta(current: float, previous: float) -> MetricDelta:
    absolute = current - previous
    return MetricDelta(
        current=current,
        previous=previous,
        absolute=absolute,
        relative=absolute / abs(previous) if previous != 0 else None,
    )


def compare_health_periods(
    current: HealthPeriodMetrics, previous: HealthPeriodMetrics
) -> PeriodComparison:
    """Compare normalized symptom metrics and scores recorded in both periods."""
    return PeriodComparison(
        current=current.model_copy(deep=True),
        previous=previous.model_copy(deep=True),
        symptom_free_day_share=_metric_delta(
            current.symptom_free_day_share, previous.symptom_free_day_share
        ),
        symptom_episodes_per_7_days=_metric_delta(
            current.symptom_episodes_per_7_days, previous.symptom_episodes_per_7_days
        ),
        average_scores={
            key: _metric_delta(score, previous.average_scores[key])
            for key, score in current.average_scores.items()
            if key in previous.average_scores
        },
    )


def find_food_symptom_associations(
    entries: Sequence[Entry], window_hours: float = 24.0, min_feedings: int = 3
) -> list[FoodSymptomAssociation]:
    """Summarize symptoms observed after the closest strictly earlier feeding.

    The associations measure timing and do not establish causation.
    """
    if not 0 < window_hours <= 168:
        raise ValueError("window_hours must be greater than 0 and at most 168")
    if min_feedings < 1:
        raise ValueError("min_feedings must be at least 1")

    timed_entries: list[tuple[datetime, Entry]] = []
    for entry in _filter_entries_by_multiple_types(entries, {EntryType.feeding, EntryType.symptom}):
        if entry.occurred_at.utcoffset() is None:
            raise ValueError("Feeding and symptom timestamps must include a timezone")
        timed_entries.append((entry.occurred_at.astimezone(UTC), entry))
    timed_entries.sort(key=lambda item: (item[0], item[1].id))

    feedings = [
        (occurred_at, str(entry.payload["food"]).strip().casefold())
        for occurred_at, entry in timed_entries
        if entry.type == EntryType.feeding
    ]
    feeding_times = [occurred_at for occurred_at, _ in feedings]
    feeding_counts = Counter(food for _, food in feedings)
    matched_feedings: defaultdict[str, set[int]] = defaultdict(set)
    symptom_counts: defaultdict[str, Counter[str]] = defaultdict(Counter)
    latencies: defaultdict[str, list[float]] = defaultdict(list)

    for occurred_at, entry in timed_entries:
        if entry.type != EntryType.symptom:
            continue
        # Exclude simultaneous feedings and take the last ID among earlier ties.
        feeding_index = bisect_left(feeding_times, occurred_at) - 1
        if feeding_index < 0:
            continue
        feeding_time, food = feedings[feeding_index]
        latency_hours = (occurred_at - feeding_time).total_seconds() / 3600
        if latency_hours > window_hours:
            continue
        matched_feedings[food].add(feeding_index)
        category = entry.payload.get("category", "other")
        symptom_counts[food][category] += entry.payload.get("count", 1)
        latencies[food].append(latency_hours)

    associations = []
    for food, feeding_count in feeding_counts.items():
        if feeding_count < min_feedings:
            continue
        followed_count = len(matched_feedings[food])
        associations.append(
            FoodSymptomAssociation(
                food=food,
                feeding_count=feeding_count,
                feedings_followed_by_symptom=followed_count,
                association_rate=followed_count / feeding_count,
                symptom_counts=dict(symptom_counts[food]),
                median_latency_hours=median(latencies[food]) if latencies[food] else None,
            )
        )
    return sorted(
        associations,
        key=lambda association: (
            -association.association_rate,
            -association.feeding_count,
            association.food,
        ),
    )
