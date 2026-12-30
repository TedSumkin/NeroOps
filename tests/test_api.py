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
        assert bootstrap.headers.get("cache-control") == "no-store"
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
        assert client.get("/api/v1/entries/ids").json().count(entry_id) == 1

        page = client.get("/api/v1/entries", params={"type": "feeding"})
        assert page.status_code == 200
        assert page.json()["total"] == 1

        updated = client.patch(
            f"/api/v1/entries/{entry_id}",
            json={"payload": {"food": "Сухой корм", "amount": 260, "unit": "g"}},
        )
        assert updated.status_code == 200
        assert updated.json()["payload"]["amount"] == 260


@pytest.mark.parametrize("second_name", ["nero.png", "Nero.PNG"])
def test_attachment_and_export(second_name) -> None:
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
        attachment = client.get(attachment_url)
        assert attachment.content == b"fake-png-content"
        assert attachment.headers.get("cache-control") == "no-store"

        second = client.post(
            f"/api/v1/entries/{entry_id}/attachments",
            files={"file": (second_name, b"second-image", "image/png")},
        )
        assert second.status_code == 200
        exported = client.get("/api/v1/export")
        assert exported.status_code == 200
        assert exported.headers.get("cache-control") == "no-store"
        with ZipFile(io.BytesIO(exported.content)) as archive:
            names = archive.namelist()
            assert "entries.json" in names
            assert "entries.csv" in names
            files = [name for name in names if name.startswith(f"attachments/{entry_id}/")]
            assert len({name.casefold() for name in files}) == 2
            assert {archive.read(name) for name in files} == {b"fake-png-content", b"second-image"}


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
        assert report["recorded_days"] == {"current": 2, "previous": 1}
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
        assert report["recorded_days"] == {"current": 0, "previous": 0}
        assert report["comparison"]["current"]["symptom_free_days"] == 1
        assert report["comparison"]["previous"]["to_date"] == "2026-02-28"
        assert report["comparison"]["symptom_episodes_per_7_days"]["relative"] is None
        assert report["food_associations"] == []

        response = client.get(
            "/api/v1/reports/health", params={"from": "2026-03-02", "to": "2026-03-01"}
        )
        assert response.status_code == 400


def test_unknown_api_route_does_not_serve_spa() -> None:
    with TestClient(app) as client:
        response = client.get("/api/v1/missing")
        assert response.status_code == 404
        assert response.json()["detail"]
        assert client.get("/journal").headers["content-type"].startswith("text/html")


def test_partial_pet_update_preserves_omitted_fields() -> None:
    with TestClient(app) as client:
        original = client.get("/api/v1/bootstrap").json()["pet"]
        updated = client.patch("/api/v1/pet", json={"name": original["name"]})
        assert updated.json() == original


@pytest.mark.parametrize(
    "changes", [{"payload": {"weight_kg": -1}}, {"occurred_at": None}, {"payload": None}]
)
def test_invalid_patch_leaves_entry_intact(changes) -> None:
    with TestClient(app, raise_server_exceptions=False) as client:
        entry_id = str(uuid4())
        body = {
            "id": entry_id,
            "pet_id": client.get("/api/v1/bootstrap").json()["pet"]["id"],
            "type": "weight",
            "occurred_at": datetime.now(UTC).isoformat(),
            "payload": {"weight_kg": 23},
        }
        before = client.post("/api/v1/entries", json=body)
        url = f"/api/v1/entries/{entry_id}"
        assert client.patch(url, json=changes).status_code == 422
        assert client.get(url).json() == before.json()


@pytest.mark.parametrize(
    "url",
    [
        "/entries?to_date=9999-12-31",
        "/entries?from_date=0001-01-01",
        "/reports/summary?from=9999-12-31&to=9999-12-31",
    ],
)
def test_unsupported_calendar_boundaries(url) -> None:
    with TestClient(app, raise_server_exceptions=False) as client:
        assert client.get("/api/v1" + url).status_code == 400


@pytest.mark.parametrize("timestamp", ["0001-01-01T00:00:00+03:00", "9999-12-31T23:59:59-01:00"])
def test_reject_utc_timestamp_overflow_on_create_and_edit(timestamp) -> None:
    with TestClient(app) as client:
        entry_id = str(uuid4())
        body = {
            "id": entry_id,
            "pet_id": client.get("/api/v1/bootstrap").json()["pet"]["id"],
            "type": "note",
            "occurred_at": timestamp,
        }
        url = f"/api/v1/entries/{entry_id}"
        assert client.post("/api/v1/entries", json=body).status_code == 422
        assert client.get(url).status_code == 404
        body["occurred_at"] = datetime.now(UTC).isoformat()
        created = client.post("/api/v1/entries", json=body)
        assert created.status_code == 200
        assert client.patch(url, json={"occurred_at": timestamp}).status_code == 422
        assert client.get(url).json() == created.json()
