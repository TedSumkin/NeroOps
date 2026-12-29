from datetime import date

import pytest
from neroops import schemas
from neroops.schemas import HealthPeriodMetrics
from neroops.services import health_analytics


@pytest.fixture
def periods() -> tuple[HealthPeriodMetrics, HealthPeriodMetrics]:
    current = HealthPeriodMetrics(
        from_date=date(2026, 1, 17),
        to_date=date(2026, 1, 24),
        period_days=8,
        symptom_free_days=6,
        symptom_free_day_share=0.75,
        symptom_days=2,
        total_symptom_episodes=4,
        symptom_episodes_per_7_days=3.5,
        symptom_counts={"reflux": 4},
        average_scores={"energy": 4.0, "walk_energy": 2.0, "mood": 5.0},
    )
    previous = HealthPeriodMetrics(
        from_date=date(2026, 1, 1),
        to_date=date(2026, 1, 16),
        period_days=16,
        symptom_free_days=8,
        symptom_free_day_share=0.5,
        symptom_days=8,
        total_symptom_episodes=16,
        symptom_episodes_per_7_days=7.0,
        symptom_counts={"reflux": 16},
        average_scores={"energy": 2.0, "walk_energy": 4.0, "appetite": 3.0},
    )
    return current, previous


def test_compares_supplied_metrics_for_periods_of_different_lengths(periods):
    current, previous = periods
    current_before = current.model_dump()
    previous_before = previous.model_dump()

    comparison = health_analytics.compare_health_periods(current, previous)

    assert isinstance(comparison, schemas.PeriodComparison)
    assert current.model_dump() == current_before
    assert previous.model_dump() == previous_before
    assert comparison.current.model_dump() == current_before
    assert comparison.previous.model_dump() == previous_before
    assert comparison.symptom_free_day_share == schemas.MetricDelta(
        current=0.75, previous=0.5, absolute=0.25, relative=0.5
    )
    assert comparison.symptom_episodes_per_7_days == schemas.MetricDelta(
        current=3.5, previous=7.0, absolute=-3.5, relative=-0.5
    )


def test_compares_only_shared_score_keys(periods):
    current, previous = periods

    comparison = health_analytics.compare_health_periods(current, previous)

    assert comparison.average_scores == {
        "energy": schemas.MetricDelta(current=4.0, previous=2.0, absolute=2.0, relative=1.0),
        "walk_energy": schemas.MetricDelta(current=2.0, previous=4.0, absolute=-2.0, relative=-0.5),
    }


def test_zero_previous_rate_has_no_relative_delta(periods):
    current, previous = periods
    previous = previous.model_copy(
        update={
            "symptom_free_days": previous.period_days,
            "symptom_free_day_share": 1.0,
            "symptom_days": 0,
            "total_symptom_episodes": 0,
            "symptom_episodes_per_7_days": 0.0,
            "symptom_counts": {},
        }
    )

    comparison = health_analytics.compare_health_periods(current, previous)

    assert comparison.symptom_episodes_per_7_days == schemas.MetricDelta(
        current=3.5, previous=0.0, absolute=3.5, relative=None
    )


def test_relative_delta_divides_by_absolute_previous_value(periods):
    current, previous = periods
    previous = previous.model_copy(update={"average_scores": {"energy": -2.0}})

    comparison = health_analytics.compare_health_periods(current, previous)

    assert comparison.average_scores["energy"] == schemas.MetricDelta(
        current=4.0, previous=-2.0, absolute=6.0, relative=3.0
    )


def test_deltas_preserve_fractional_precision(periods):
    current, previous = periods
    current = current.model_copy(update={"average_scores": {"energy": 1.5}})
    previous = previous.model_copy(update={"average_scores": {"energy": 1.125}})

    delta = health_analytics.compare_health_periods(current, previous).average_scores["energy"]

    assert delta.absolute == 0.375
    assert delta.relative == pytest.approx(1 / 3)


def test_deltas_do_not_label_improvement(periods):
    comparison = health_analytics.compare_health_periods(*periods)
    deltas = [
        comparison.symptom_free_day_share,
        comparison.symptom_episodes_per_7_days,
        *comparison.average_scores.values(),
    ]

    for delta in deltas:
        assert not hasattr(delta, "improved")
