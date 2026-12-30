from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from neroops.main import app
from neroops.models import EntryType
from neroops.schemas import validate_payload


def test_manual_walk_keeps_legacy_retry_fingerprint_input():
    assert validate_payload(EntryType.walk, {"duration_minutes": 4}) == {
        "duration_minutes": 4,
        "energy": None,
        "quality": None,
        "distance_km": None,
    }


def test_walk_end_survives_retries_and_duration_corrections():
    with TestClient(app) as client:
        pet = client.get("/api/v1/bootstrap").json()["pet"]
        body = {
            "id": str(uuid4()),
            "pet_id": pet["id"],
            "type": "walk",
            "occurred_at": "2026-04-15T23:58:42+03:00",
            "payload": {"duration_minutes": 4, "ended_at": "2026-04-16T00:02:57+03:00"},
        }
        url = "/api/v1/entries"
        created = client.post(url, json=body)
        assert created.status_code == 200
        payload = created.json()["payload"]
        assert payload["ended_at"] == "2026-04-15T21:02:57Z"
        path = f"{url}/{body['id']}"
        changed = client.patch(
            path,
            json={"payload": {**payload, "duration_minutes": 2}},
            headers={"If-Match": created.headers["etag"]},
        )
        assert changed.status_code == 200
        replay = client.post(url, json=body)
        assert replay.status_code == 200
        assert replay.json()["payload"] == {**payload, "duration_minutes": 2}
        for changes in [
            {"occurred_at": "2026-04-15T21:03:00Z"},
            {"payload": {**payload, "ended_at": "2026-04-15T20:58:41Z"}},
        ]:
            assert (
                client.patch(
                    path, json=changes, headers={"If-Match": changed.headers["etag"]}
                ).status_code
                == 422
            )
        assert client.get(path).json()["payload"] == replay.json()["payload"]
        # Older Android forms only serialize fields the editor knows about.
        legacy_edit = client.patch(
            path,
            json={"payload": {"duration_minutes": 8}},
            headers={"If-Match": changed.headers["etag"]},
        )
        assert legacy_edit.status_code == 200
        assert legacy_edit.json()["payload"]["ended_at"] == payload["ended_at"]


@pytest.mark.parametrize(
    "end", ["2026-04-15T20:58:41Z", "2026-04-15T21:03:00", "0001-01-01T00:00:00+05:00"]
)
def test_walk_end_requires_valid_offset_and_chronology(end):
    with TestClient(app) as client:
        body = {
            "id": str(uuid4()),
            "pet_id": client.get("/api/v1/bootstrap").json()["pet"]["id"],
            "type": "walk",
            "occurred_at": "2026-04-15T23:58:42+03:00",
            "payload": {"duration_minutes": 1, "ended_at": end},
        }
        assert client.post("/api/v1/entries", json=body).status_code == 422
