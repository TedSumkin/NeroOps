from copy import deepcopy
from datetime import UTC, datetime, timedelta

import pytest
from neroops import schemas
from neroops.models import Entry, EntryType
from neroops.services import health_analytics

START = datetime(2026, 1, 1, tzinfo=UTC)


def feeding(hour: float, food: str) -> Entry:
    return Entry(
        id=f"feeding-{hour}-{food}",
        type=EntryType.feeding,
        occurred_at=START + timedelta(hours=hour),
        payload={"food": food},
    )


def symptom(hour: float, category: str = "reflux", count: int = 1) -> Entry:
    return Entry(
        id=f"symptom-{hour}-{category}",
        type=EntryType.symptom,
        occurred_at=START + timedelta(hours=hour),
        payload={"category": category, "count": count},
    )


def test_empty_entries_return_no_associations():
    assert health_analytics.find_food_symptom_associations([]) == []


@pytest.mark.parametrize("window_hours", [-1, 0, 168.01])
def test_rejects_window_outside_allowed_range(window_hours):
    with pytest.raises(ValueError):
        health_analytics.find_food_symptom_associations([], window_hours=window_hours)


@pytest.mark.parametrize("min_feedings", [-1, 0])
def test_rejects_nonpositive_minimum_feedings(min_feedings):
    with pytest.raises(ValueError):
        health_analytics.find_food_symptom_associations([], min_feedings=min_feedings)


@pytest.mark.parametrize("naive_entry_index", [0, 1], ids=["feeding", "symptom"])
def test_rejects_naive_timestamps(naive_entry_index):
    entries = [feeding(0, "kibble"), symptom(1)]
    naive_entry = entries[naive_entry_index]
    naive_entry.occurred_at = naive_entry.occurred_at.replace(tzinfo=None)

    with pytest.raises(ValueError):
        health_analytics.find_food_symptom_associations(entries, min_feedings=1)


def test_assigns_symptom_to_only_the_nearest_previous_feeding():
    entries = [feeding(8, "later meal"), symptom(5), feeding(0, "scraps"), feeding(4, "kibble")]

    associations = health_analytics.find_food_symptom_associations(entries, min_feedings=1)

    by_food = {association.food: association for association in associations}
    assert by_food["kibble"] == schemas.FoodSymptomAssociation(
        food="kibble",
        feeding_count=1,
        feedings_followed_by_symptom=1,
        association_rate=1.0,
        symptom_counts={"reflux": 1},
        median_latency_hours=1.0,
    )
    assert by_food["scraps"].symptom_counts == {}
    assert by_food["later meal"].symptom_counts == {}


def test_tied_feeding_timestamps_use_id_as_tiebreaker():
    kibble = feeding(0, "kibble")
    kibble.id = "feeding-2"
    scraps = feeding(0, "scraps")
    scraps.id = "feeding-1"
    entries = [kibble, scraps, symptom(1)]

    associations = health_analytics.find_food_symptom_associations(entries, min_feedings=1)
    reversed_associations = health_analytics.find_food_symptom_associations(
        list(reversed(entries)), min_feedings=1
    )

    assert reversed_associations == associations
    assert {association.food: association.symptom_counts for association in associations} == {
        "kibble": {"reflux": 1},
        "scraps": {},
    }


def test_preserves_input_entries():
    entries = [symptom(1), feeding(0, " Kibble ")]

    def snapshot():
        return [
            (entry.id, entry.type, entry.occurred_at, deepcopy(entry.payload)) for entry in entries
        ]

    before = snapshot()
    health_analytics.find_food_symptom_associations(entries, min_feedings=1)

    assert snapshot() == before


@pytest.mark.parametrize("window_hours", [0.5, 168])
def test_includes_upper_window_boundary_and_excludes_later_symptoms(window_hours):
    entries = [
        feeding(0, "kibble"),
        symptom(window_hours, category="reflux"),
        symptom(window_hours + 0.25, category="gas"),
    ]

    (association,) = health_analytics.find_food_symptom_associations(
        entries, window_hours=window_hours, min_feedings=1
    )

    assert association.symptom_counts == {"reflux": 1}
    assert association.median_latency_hours == window_hours


def test_ignores_symptom_at_same_timestamp_as_feeding():
    entries = [feeding(0, "kibble"), symptom(0)]

    (association,) = health_analytics.find_food_symptom_associations(entries, min_feedings=1)

    assert association.symptom_counts == {}
    assert association.feedings_followed_by_symptom == 0
    assert association.association_rate == 0.0


def test_normalizes_food_names_and_applies_default_minimum_to_the_group():
    entries = [
        feeding(0, "  Straße "),
        feeding(48, "STRASSE"),
        feeding(96, "strasse"),
        symptom(120),
        symptom(120.25, category="gas"),
        feeding(144, "scraps"),
        symptom(145),
        feeding(192, "scraps"),
    ]

    (association,) = health_analytics.find_food_symptom_associations(entries)

    assert association.food == "strasse"
    assert association.feeding_count == 3
    assert association.symptom_counts == {"reflux": 1}
    assert association.median_latency_hours == 24.0


def test_counts_episodes_but_uses_one_latency_per_symptom_and_one_hit_per_feeding():
    entries = [
        feeding(0, "kibble"),
        symptom(1, count=3),
        symptom(5),
        symptom(6, category="gas", count=2),
        feeding(48, "kibble"),
    ]

    (association,) = health_analytics.find_food_symptom_associations(entries, min_feedings=1)

    assert association.feeding_count == 2
    assert association.feedings_followed_by_symptom == 1
    assert association.association_rate == 0.5
    assert association.symptom_counts == {"reflux": 4, "gas": 2}
    assert association.median_latency_hours == 5.0


def test_median_latency_with_even_number_of_symptoms():
    entries = [feeding(0, "kibble"), symptom(1), symptom(5)]

    (association,) = health_analytics.find_food_symptom_associations(entries, min_feedings=1)

    assert association.median_latency_hours == 3.0


def test_missing_symptom_category_and_count_use_defaults():
    entry = symptom(1)
    entry.payload = {}

    (association,) = health_analytics.find_food_symptom_associations(
        [feeding(0, "kibble"), entry], min_feedings=1
    )

    assert association.symptom_counts == {"other": 1}


def test_sorts_by_rate_then_feeding_count_then_food():
    entries = []
    hour = 0
    for food, feeding_count, symptom_feeding_count in [
        ("beta", 2, 1),
        ("alpha", 2, 1),
        ("z-more", 4, 2),
        ("z-high", 1, 1),
    ]:
        for feeding_index in range(feeding_count):
            entries.append(feeding(hour, food))
            if feeding_index < symptom_feeding_count:
                entries.append(symptom(hour + 1))
            hour += 48

    associations = health_analytics.find_food_symptom_associations(entries, min_feedings=1)

    assert [association.food for association in associations] == [
        "z-high",
        "z-more",
        "alpha",
        "beta",
    ]
