"""Exercise catalogue contracts shared by the PWA and the Android client."""

import io
import json
import zipfile
from pathlib import Path
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from neroops.database import SessionLocal
from neroops.main import app
from neroops.models import Pet

URL = "/api/v1/exercises"
VIDEOS = ["https://video.example/watch?v=1", "https://example.org/рядом#шаг-2"]


@pytest.fixture
def diary():
    with TestClient(app) as client:
        pet = client.get("/api/v1/bootstrap").json()["pet"]["id"]
        yield client, {"pet_id": pet, "name": " Рядом, шаг ", "videos": VIDEOS}
        result = client.get(URL)
        for item in result.json() if result.is_success else []:
            client.delete(f"{URL}/{item['id']}", headers={"If-Match": f'"{item["version"]}"'})


def test_exercise_lifecycle_does_not_rewrite_training_history(diary):
    client, body = diary
    assert client.get(URL).json() == []
    response = client.post(URL, json=body)
    assert response.status_code == 201
    item = response.json()
    path = f"{URL}/{item['id']}"
    assert item == {**body, "name": "Рядом, шаг", "id": item["id"], "version": 1}
    assert response.headers["etag"] == '"1"'
    assert client.get(URL).json() == [item]
    assert client.post(URL, json={**body, "name": "рядом, ШАГ"}).status_code == 409
    entry_id = str(uuid4())
    url = "/api/v1/entries"
    assert client.post(
        url,
        json={
            "id": entry_id,
            "type": "training",
            "pet_id": body["pet_id"],
            "occurred_at": "2026-04-01T10:00:00Z",
            "payload": {"duration_minutes": 10, "commands": [item["name"]]},
        },
    ).is_success
    updated = {**body, "name": "У ноги", "videos": VIDEOS[1:]}
    assert client.put(path, json=updated).status_code == 428
    assert client.delete(path).status_code == 428
    old = {"If-Match": '"1"'}
    changed = client.put(path, json=updated, headers=old)
    assert changed.status_code == 200
    assert changed.headers["etag"] == '"2"'
    assert changed.json() == {**updated, "version": 2, "id": item["id"]}
    assert client.put(path, json=body, headers=old).status_code == 412
    assert client.delete(path, headers=old).status_code == 412
    with zipfile.ZipFile(
        io.BytesIO(client.get("/api/v1/export?include_exercises=true").content)
    ) as archive:
        assert json.loads(archive.read("exercises.json")) == [changed.json()]
    with zipfile.ZipFile(io.BytesIO(client.get("/api/v1/export").content)) as legacy:
        assert "exercises.json" not in legacy.namelist()
    assert client.delete(path, headers={"If-Match": '"2"'}).status_code == 204
    assert client.delete(path, headers=old).status_code == 404
    assert client.get(URL).json() == []
    assert client.get(f"{url}/{entry_id}").json()["payload"]["commands"] == ["Рядом, шаг"]


def test_titles_are_unique_within_the_current_diary_and_videos_optional(diary):
    client, body = diary
    with SessionLocal() as db:
        pet = Pet(name="Другой питомец")
        db.add(pet)
        db.commit()
        other = pet.id
    assert client.post(URL, json={**body, "pet_id": other}).status_code == 404
    result = client.post(URL, json={"pet_id": body["pet_id"], "name": "Сидеть"})
    assert result.status_code == 201
    assert result.json()["videos"] == []
    own = client.post(URL, json=body).json()
    path = f"{URL}/{own['id']}"
    headers = {"If-Match": '"1"'}
    assert client.put(path, json={**body, "pet_id": other}, headers=headers).status_code == 404
    assert client.put(path, json={**body, "name": "сидеть"}, headers=headers).status_code == 409
    assert client.get(URL).json()[0] == own


@pytest.mark.parametrize(
    "change",
    [
        {"name": "  "},
        {"name": "Сидеть\nРядом"},
        {"name": "а" * 121},
        {"videos": [f"https://example.org/{i}" for i in range(11)]},
        {"videos": VIDEOS * 2},
        {"videos": [""]},
        {"videos": ["javascript:alert(1)"]},
        {"videos": ["intent://host/"]},
        {"videos": ["http://example.org/"]},
        {"videos": ["https://example.org:bad/"]},
        {"videos": ["https://999.999.999.999/"]},
        {"videos": ["https://127.1/"]},
        {"videos": ["https://example.org/[bad]"]},
        {"videos": ["https://example.org/fragment#one#two"]},
        {"videos": ["https://example.org:0/"]},
        {"videos": ["https:///path"]},
        {"videos": ["https://user:password@example.org"]},
        {"videos": ["https://example.org/hi there"]},
        {"videos": ["https://example.org\\@other.test"]},
        {"videos": ["https://example.org/" + "a" * 2048]},
        {"version": 99},
    ],
)
def test_invalid_input_is_rejected_before_storage(diary, change):
    client, body = diary
    assert client.post(URL, json={**body, **change}).status_code == 422
    assert client.get(URL).json() == []


@pytest.mark.parametrize(
    "url,valid",
    json.loads((Path(__file__).parent / "fixtures/android/exercise_urls.json").read_text()).items(),
)
def test_video_addresses_shared_with_clients(diary, url, valid):
    client, body = diary
    result = client.post(URL, json={**body, "videos": [url]})
    assert result.status_code == (201 if valid else 422)
