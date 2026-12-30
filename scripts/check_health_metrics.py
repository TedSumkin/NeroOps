"""Cross-check HA-001–005 on a single SQLite diary without printing private data."""

import argparse
import json
import os
import sqlite3
import sys
import tempfile
from collections import Counter, defaultdict
from contextlib import closing
from datetime import UTC, datetime, timedelta
from math import isclose
from pathlib import Path
from statistics import mean, median
from zoneinfo import ZoneInfo


def read_entries(path: Path, immutable: bool):
    """Read a single consistent snapshot. NeroOps stores naive SQL timestamps as UTC."""
    from neroops.models import Entry, EntryType

    path = path.resolve(strict=True)
    uri = path.as_uri() + "?mode=ro"
    if immutable:
        if any(Path(f"{path}-{suffix}").exists() for suffix in ("wal", "journal")):
            raise ValueError
        uri += "&immutable=1"
    entries = []
    with closing(sqlite3.connect(uri, uri=True)) as connection:
        connection.execute("PRAGMA query_only = ON")
        rows = connection.execute("SELECT id, pet_id, type, occurred_at, payload FROM entries")
        for key, pet, kind, raw_time, payload in rows:
            if not pet or (entries and pet != entries[0].pet_id):
                raise ValueError
            instant = datetime.fromisoformat(raw_time)
            if instant.tzinfo is None:
                instant = instant.replace(tzinfo=UTC)
            entries.append(
                Entry(
                    id=key,
                    pet_id=pet,
                    type=EntryType(kind),
                    occurred_at=instant.astimezone(UTC),
                    payload=json.loads(payload),
                )
            )
    if not entries:
        raise ValueError
    return entries


def require(condition):
    if not condition:
        raise ArithmeticError


def check_period(rows, metrics, zone):
    """Recount calendar dates, episodes and separate score sources independently."""
    from neroops.services.health_analytics import symptom_frequency

    dates = set()
    symptom_days = set()
    counts = Counter()
    scores = defaultdict(list)
    for entry in rows:
        day = entry.occurred_at.astimezone(zone).date()
        dates.add(day)
        data = entry.payload
        if entry.type == "symptom":
            symptom_days.add(day)
            counts[data.get("category", "other")] += data.get("count", 1)
        for key, value in data.items():
            if type(value) not in (int, float):
                continue
            if key in ("appetite", "mood", "sleep", "pain", "engagement"):
                scores[key].append(value)
            elif entry.type == "walk" and key in ("energy", "quality"):
                scores["walk_" + key].append(value)
            elif entry.type == "wellbeing" and key == "energy":
                scores[key].append(value)
    days = (metrics.to_date - metrics.from_date).days + 1
    require(metrics.period_days == days and metrics.symptom_days == len(symptom_days))
    require(metrics.symptom_free_days == days - len(symptom_days))
    require(isclose(metrics.symptom_free_day_share, (days - len(symptom_days)) / days))
    require(metrics.symptom_counts == counts and metrics.total_symptom_episodes == counts.total())
    require(isclose(metrics.symptom_episodes_per_7_days, 7 * counts.total() / days))
    rates = symptom_frequency(rows, metrics.from_date, metrics.to_date, zone)
    require(rates.keys() == counts.keys())
    require(all(isclose(rates[key], 7 * count / days) for key, count in counts.items()))
    require(metrics.average_scores.keys() == scores.keys())
    for key, values in scores.items():
        require(isclose(metrics.average_scores[key], mean(values)))
    return len(dates)


def check_food(rows, associations):
    """Match a symptom before taking a new feeding at the very same instant."""
    meals = Counter()
    followed = defaultdict(set)
    counts = defaultdict(Counter)
    delays = defaultdict(list)
    last = None
    for row in sorted(rows, key=lambda e: (e.occurred_at, e.type == "feeding", e.id)):
        if row.type == "feeding":
            food = str(row.payload["food"]).strip().casefold()
            meals[food] += 1
            last = row
        elif row.type == "symptom" and last is not None:
            delay = row.occurred_at - last.occurred_at
            if delay <= timedelta(days=1):
                followed[food].add(last.id)
                counts[food][row.payload.get("category", "other")] += row.payload.get("count", 1)
                delays[food].append(delay.total_seconds() / 3600)
    require({item.food for item in associations} == {k for k, n in meals.items() if n >= 3})
    for item in associations:
        key = item.food
        require(item.feeding_count == meals[key])
        require(item.feedings_followed_by_symptom == len(followed[key]))
        require(isclose(item.association_rate, len(followed[key]) / meals[key]))
        require(item.symptom_counts == counts[key])
        require(item.median_latency_hours == (median(delays[key]) if delays[key] else None))


def verify(entries, zone, days):
    from neroops.services.health_analytics import (
        build_health_period_metrics,
        compare_health_periods,
        find_food_symptom_associations,
    )

    dated = [(row, row.occurred_at.astimezone(zone).date()) for row in entries]
    end = max(day for _, day in dated)
    start = end - timedelta(days=days - 1)
    before = start - timedelta(days=days)
    current_rows = [row for row, day in dated if start <= day <= end]
    previous_rows = [row for row, day in dated if before <= day < start]
    current = build_health_period_metrics(entries, start, end, zone)
    previous = build_health_period_metrics(entries, before, start - timedelta(days=1), zone)
    now = check_period(current_rows, current, zone)
    then = check_period(previous_rows, previous, zone)
    result = compare_health_periods(current, previous)
    require(
        result.average_scores.keys()
        == current.average_scores.keys() & previous.average_scores.keys()
    )
    pairs = [
        (
            result.symptom_free_day_share,
            current.symptom_free_day_share,
            previous.symptom_free_day_share,
        ),
        (
            result.symptom_episodes_per_7_days,
            current.symptom_episodes_per_7_days,
            previous.symptom_episodes_per_7_days,
        ),
    ]
    pairs.extend(
        (delta, current.average_scores[key], previous.average_scores[key])
        for key, delta in result.average_scores.items()
    )
    for delta, value, old in pairs:
        require(delta.current == value and delta.previous == old)
        change = value - old
        require(delta.absolute == change)
        require(delta.relative == (change / abs(delta.previous) if delta.previous else None))
    check_food(current_rows, find_food_symptom_associations(current_rows))
    return f"{days}d: recorded={now}/{days} previous={then}/{days}"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("database", type=Path)
    parser.add_argument("--timezone", default=os.getenv("NEROOPS_TIMEZONE", "Europe/Moscow"))
    parser.add_argument("--immutable", action="store_true", help="Standalone offline snapshot only")
    args = parser.parse_args()
    try:
        # Model imports initialise the application's data directories. Keep them isolated.
        with tempfile.TemporaryDirectory() as scratch:
            os.environ["NEROOPS_DATA_DIR"] = scratch
            entries = read_entries(args.database, args.immutable)
            results = [verify(entries, ZoneInfo(args.timezone), days) for days in (7, 30)]
    except ArithmeticError:
        print("Health metric mismatch.", file=sys.stderr)
        return 1
    except Exception:
        # SQLite, JSON and validation messages can include private values.
        print(
            "Cannot verify. Check the timezone and a nonempty, single-diary database.",
            file=sys.stderr,
        )
        return 2
    print(*results, sep="\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
