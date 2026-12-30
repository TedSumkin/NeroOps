import hashlib
import json
import os
import sqlite3
import subprocess
import sys
from contextlib import closing
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def run_check(path, *args):
    return subprocess.run(
        [sys.executable, str(ROOT / "scripts/check_health_metrics.py"), str(path), *args],
        cwd=path.parent,
        env={**os.environ, "PYTHONPATH": str(ROOT / "backend")},
        text=True,
        capture_output=True,
        check=False,
    )


def sample(path):
    db = sqlite3.connect(path)
    db.execute("CREATE TABLE entries (id, pet_id, type, occurred_at, payload, note)")
    db.commit()
    return db


def test_checks_sparse_days_across_midnight_without_writing_or_disclosing_entries(tmp_path):
    path = tmp_path / "sample ?.sqlite3"
    with closing(sample(path)) as db:
        for index, (kind, hour, info) in enumerate(
            [
                ("feeding", "16:00", {"food": "Secret"}),
                ("feeding", "18:00", {"food": " Secret "}),
                ("feeding", "19:00", {"food": "SECRET"}),
                ("symptom", "20:59", {"category": "gas", "count": 3}),
                ("wellbeing", "21:00", {"energy": 2}),
                ("walk", "22:00", {"energy": 4, "quality": 3}),
            ]
        ):
            db.execute(
                "INSERT INTO entries VALUES (?, 'private', ?, ?, ?, 'sensitive')",
                (str(index), kind, f"2032-06-01 {hour}:00", json.dumps(info)),
            )
        db.commit()
    before = hashlib.sha256(path.read_bytes()).digest()
    result = run_check(path, "--immutable", "--timezone", "Europe/Moscow")
    assert result.returncode == 0, result.stderr
    assert "7d: recorded=2/7 previous=0/7" in result.stdout
    assert "30d: recorded=2/30 previous=0/30" in result.stdout
    for secret in ("2032", "secret", "sensitive", "gas", "private"):
        assert secret not in (result.stdout + result.stderr).lower()
    assert hashlib.sha256(path.read_bytes()).digest() == before
    assert list(tmp_path.iterdir()) == [path]


def test_no_evidence_on_empty_missing_or_invalid_database(tmp_path):
    path = tmp_path / "sample.sqlite3"
    assert run_check(path).returncode != 0
    assert not path.exists()
    with closing(sample(path)) as db:
        assert run_check(path).returncode != 0
        db.execute("INSERT INTO entries VALUES ('a','p','note','sensitive','{}','')")
        db.commit()
        result = run_check(path)
        assert result.returncode != 0
        assert "sensitive" not in result.stdout + result.stderr


def test_live_read_includes_wal_and_refuses_mixed_diaries(tmp_path):
    path = tmp_path / "live.sqlite3"
    with closing(sample(path)) as db:
        db.execute("PRAGMA journal_mode=WAL")
        db.execute("INSERT INTO entries VALUES ('a','p','note','2030-05-01 00:00:00','{}','')")
        db.commit()
        assert run_check(path, "--immutable").returncode != 0
        assert run_check(path).returncode == 0
        db.execute("INSERT INTO entries VALUES ('b','q','note','2030-05-01 00:00:00','{}','')")
        db.commit()
        assert run_check(path).returncode != 0


def test_checker_detects_wrong_category_frequencies(monkeypatch):
    from datetime import UTC, datetime
    from runpy import run_path
    from zoneinfo import ZoneInfo

    import pytest
    from neroops.models import Entry, EntryType
    from neroops.services import health_analytics

    check = run_path(str(ROOT / "scripts/check_health_metrics.py"))["verify"]
    entry = Entry(
        id="s",
        type=EntryType.symptom,
        payload={"category": "gas", "count": 3},
        occurred_at=datetime(2030, 1, 1, tzinfo=UTC),
    )
    monkeypatch.setattr(health_analytics, "symptom_frequency", lambda *args: {"gas": 1})
    with pytest.raises(ArithmeticError):
        check([entry], ZoneInfo("UTC"), 7)
