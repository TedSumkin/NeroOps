import io
from datetime import UTC, datetime
from uuid import uuid4
from zipfile import ZipFile

import pytest
from fastapi.testclient import TestClient
from neroops.config import Settings, get_settings
from neroops.main import app


def test_entry_lifecycle_is_idempotent() -> None:
    with TestClient(app) as client:
        bootstrap = client.get("/api/v1/bootstrap")
        assert bootstrap.status_code == 200
        pet_id = bootstrap.json()["pet"]["id"]

        entry_id = str(uuid4())
        body = {
            "id": entry_id,
            "pet_id": pet_id,
            "type": "feeding",
            "occurred_at": datetime.now(UTC).isoformat(),
            "note": "После прогулки",
            "payload": {"food": "Сухой корм", "amount": 250, "unit": "g", "appetite": 5},
        }

        created = client.post("/api/v1/entries", json=body)
        repeated = client.post("/api/v1/entries", json=body)
        assert created.status_code == 200
        assert repeated.status_code == 200
        assert repeated.json()["id"] == entry_id

        page = client.get("/api/v1/entries", params={"type": "feeding"})
        assert page.status_code == 200
        assert page.json()["total"] == 1

        updated = client.patch(
            f"/api/v1/entries/{entry_id}",
            json={"payload": {"food": "Сухой корм", "amount": 260, "unit": "g"}},
        )
        assert updated.status_code == 200
        assert updated.json()["payload"]["amount"] == 260


def test_attachment_and_export() -> None:
    with TestClient(app) as client:
        pet_id = client.get("/api/v1/bootstrap").json()["pet"]["id"]
        entry_id = str(uuid4())
        client.post(
            "/api/v1/entries",
            json={
                "id": entry_id,
                "pet_id": pet_id,
                "type": "note",
                "occurred_at": datetime.now(UTC).isoformat(),
                "note": "Фото",
                "payload": {"title": "Вложение"},
            },
        )

        attachment_id = str(uuid4())
        uploaded = client.post(
            f"/api/v1/entries/{entry_id}/attachments",
            headers={"X-Attachment-ID": attachment_id},
            files={"file": ("nero.png", b"fake-png-content", "image/png")},
        )
        assert uploaded.status_code == 200
        repeated = client.post(
            f"/api/v1/entries/{entry_id}/attachments",
            headers={"X-Attachment-ID": attachment_id},
            files={"file": ("nero.png", b"fake-png-content", "image/png")},
        )
        assert repeated.status_code == 200
        assert repeated.json()["id"] == uploaded.json()["id"]
        attachment_url = uploaded.json()["url"]
        assert client.get(attachment_url).content == b"fake-png-content"

        exported = client.get("/api/v1/export")
        assert exported.status_code == 200
        with ZipFile(io.BytesIO(exported.content)) as archive:
            names = archive.namelist()
            assert "entries.json" in names
            assert "entries.csv" in names
            assert any(name.endswith("nero.png") for name in names)


def test_health_report_compares_adjacent_periods_and_limits_food_associations(monkeypatch) -> None:
    settings = get_settings()
    monkeypatch.setitem(
        app.dependency_overrides,
        get_settings,
        lambda: Settings(data_dir=settings.data_dir, timezone="Europe/Moscow"),
    )
    with TestClient(app) as client:
        pet_id = client.get("/api/v1/bootstrap").json()["pet"]["id"]
        records = [
            ("2026-01-16T18:00:00Z", "feeding", {"food": "корм"}),
            ("2026-01-16T20:59:00Z", "symptom", {"category": "gas", "severity": 2, "count": 1}),
            ("2026-01-16T21:00:00Z", "feeding", {"food": " Корм "}),
            ("2026-01-16T22:30:00Z", "symptom", {"category": "reflux", "severity": 2, "count": 2}),
            ("2026-01-17T08:00:00Z", "feeding", {"food": "корм"}),
            ("2026-01-18T08:00:00Z", "feeding", {"food": "КОРМ"}),
            ("2026-01-18T09:00:00Z", "walk", {"duration_minutes": 10, "energy": 2, "quality": 5}),
            ("2026-01-18T21:00:00Z", "symptom", {"category": "gas", "severity": 2, "count": 3}),
        ]
        for occurred_at, entry_type, payload in records:
            response = client.post(
                "/api/v1/entries",
                json={
                    "id": str(uuid4()),
                    "pet_id": pet_id,
                    "type": entry_type,
                    "occurred_at": occurred_at,
                    "payload": payload,
                },
            )
            assert response.status_code == 200, response.text

        response = client.get(
            "/api/v1/reports/health", params={"from": "2026-01-17", "to": "2026-01-18"}
        )
        assert response.status_code == 200, response.text
        report = response.json()
        comparison = report["comparison"]
        assert comparison["previous"]["from_date"] == "2026-01-15"
        assert comparison["previous"]["to_date"] == "2026-01-16"
        assert comparison["previous"]["symptom_counts"] == {"gas": 1}
        assert comparison["current"]["symptom_counts"] == {"reflux": 2}
        assert comparison["current"]["average_scores"] == {"walk_energy": 2, "walk_quality": 5}
        assert comparison["symptom_episodes_per_7_days"]["absolute"] == 3.5
        assert report["food_associations"] == [
            {
                "food": "корм",
                "feeding_count": 3,
                "feedings_followed_by_symptom": 1,
                "association_rate": pytest.approx(1 / 3),
                "symptom_counts": {"reflux": 2},
                "median_latency_hours": 1.5,
            },
        ]


def test_health_report_handles_empty_single_day_and_rejects_inverted_range() -> None:
    with TestClient(app) as client:
        response = client.get(
            "/api/v1/reports/health", params={"from": "2026-03-01", "to": "2026-03-01"}
        )
        assert response.status_code == 200
        report = response.json()
        assert report["comparison"]["current"]["symptom_free_days"] == 1
        assert report["comparison"]["previous"]["to_date"] == "2026-02-28"
        assert report["comparison"]["symptom_episodes_per_7_days"]["relative"] is None
        assert report["food_associations"] == []

        response = client.get(
            "/api/v1/reports/health", params={"from": "2026-03-02", "to": "2026-03-01"}
        )
        assert response.status_code == 400
