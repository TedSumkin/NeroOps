"""Contracts shared by Android, the installed PWA and the SQLite API."""

from concurrent.futures import ThreadPoolExecutor
from threading import Event
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from neroops.config import Settings, get_settings
from neroops.database import engine
from neroops.main import app
from sqlalchemy import event

API = "/api/v1"
ENTRIES = f"{API}/entries"


@pytest.fixture
def client(monkeypatch):
    config = Settings(data_dir=get_settings().data_dir, require_if_match=True)
    monkeypatch.setitem(app.dependency_overrides, get_settings, lambda: config)
    with TestClient(app) as session:
        yield session


@pytest.fixture
def body(client):
    return {
        "id": str(uuid4()),
        "pet_id": client.get(f"{API}/bootstrap").json()["pet"]["id"],
        "occurred_at": "2026-12-30T00:01:00+03:00",
        "type": "note",
        "payload": {},
        "note": "first",
    }


def upload(client, url, file_id, content, etag=None):
    headers = {"X-Attachment-ID": file_id}
    if etag:
        headers["If-Match"] = etag
    return client.post(
        url + "/attachments",
        headers=headers,
        files={"file": ("photo.png", content, "image/png")},
    )


def test_delayed_create_cannot_restore_deleted_entry(client, body):
    created = client.post(ENTRIES, json=body)
    url = ENTRIES + "/" + body["id"]
    assert client.delete(url, headers={"If-Match": '"1"'}).status_code == 204
    assert client.post(ENTRIES, json=body).status_code == 410
    assert client.get(url).status_code == 404
    assert created.status_code == 200


def test_retry_checks_original_request_not_edited_text(client, body):
    url = ENTRIES + "/" + body["id"]
    client.post(ENTRIES, json=body)
    different = client.post(ENTRIES, json={**body, "note": "accidental reuse"})
    assert different.status_code == 409
    client.patch(url, json={"note": "edited"}, headers={"If-Match": '"1"'})
    equivalent = {**body, "occurred_at": "2026-12-29T21:01:00Z", "payload": {"title": None}}
    replay = client.post(ENTRIES, json=equivalent)
    assert replay.status_code == 200
    assert replay.json()["note"] == "edited"
    assert replay.headers["etag"] == '"2"'


def test_one_of_two_concurrent_edits_wins_and_only_it_advances_revision(client, body):
    bootstrap = client.get(f"{API}/bootstrap").json()
    assert bootstrap["capabilities"] == {"safe_retries": True, "require_if_match": True}
    assert bootstrap["timezone"] == "Europe/Moscow"
    with ThreadPoolExecutor(4) as pool:
        statuses = list(pool.map(lambda _: client.post(ENTRIES, json=body).status_code, range(6)))
    assert statuses == [200] * 6
    url = ENTRIES + "/" + body["id"]
    assert client.patch(url, json={"note": "no version"}).status_code == 428
    assert client.delete(url).status_code == 428

    def edit(text):
        return client.patch(url, json={"note": text}, headers={"If-Match": '"1"'}).status_code

    with ThreadPoolExecutor(2) as pool:
        assert sorted(pool.map(edit, ["phone", "browser"])) == [200, 412]
    assert client.get(url).json()["version"] == 2
    assert client.get(url).headers["etag"] == '"2"'
    assert client.delete(url, headers={"If-Match": '"1"'}).status_code == 412
    revision = bootstrap["revision"] + 2
    assert client.get(ENTRIES).json()["revision"] == revision
    assert client.get(f"{ENTRIES}/ids").headers["X-Diary-Revision"] == str(revision)


def test_file_replay_precedes_version_check_and_cannot_resurrect(client, body):
    url = ENTRIES + "/" + body["id"]
    client.post(ENTRIES, json=body)
    fid = str(uuid4())
    before = set(get_settings().attachment_dir.iterdir())
    original = upload(client, url, fid, b"first", '"1"')
    assert original.status_code == 200
    assert upload(client, url, fid, b"other", '"1"').status_code == 409
    assert upload(client, url, fid, b"first", '"1"').status_code == 200
    assert upload(client, url, str(uuid4()), b"new", '"1"').status_code == 412
    assert upload(client, url, str(uuid4()), b"new").status_code == 428
    assert original.headers["etag"] == '"2"'
    assert client.get(url).json()["version"] == 2
    assert len(set(get_settings().attachment_dir.iterdir()) - before) == 1
    path = original.json()["url"]
    assert client.delete(path, headers={"If-Match": '"1"'}).status_code == 412
    assert client.delete(path, headers={"If-Match": '"2"'}).status_code == 204
    assert client.get(url).json()["version"] == 3
    assert upload(client, url, fid, b"first", '"3"').status_code == 410
    assert set(get_settings().attachment_dir.iterdir()) == before


def test_waiting_upload_does_not_block_another_client(client, body):
    client.post(ENTRIES, json=body)
    url = ENTRIES + "/" + body["id"]
    waiting = Event()

    def observe_write(connection, cursor, statement, *unused):
        if statement == "BEGIN IMMEDIATE":
            waiting.set()

    # A delayed writer may hold SQLite's lock, but it must not prevent
    # the browser or the phone from reaching an unrelated endpoint.
    with ThreadPoolExecutor(2) as pool, engine.connect() as writer:
        writer.exec_driver_sql("BEGIN IMMEDIATE")
        event.listen(engine, "before_cursor_execute", observe_write)
        try:
            sending = pool.submit(upload, client, url, str(uuid4()), b"photo", '"1"')
            assert waiting.wait(timeout=3)
            health = pool.submit(client.get, f"{API}/health")
            assert health.result(timeout=2).status_code == 200
        finally:
            writer.rollback()
            event.remove(engine, "before_cursor_execute", observe_write)
        assert sending.result(timeout=3).status_code == 200


def test_parallel_file_replays_commit_one_file_and_one_version(client, body):
    client.post(ENTRIES, json=body)
    url = ENTRIES + "/" + body["id"]
    fid = str(uuid4())
    before = set(get_settings().attachment_dir.iterdir())

    def attempt(content):
        return upload(client, url, fid, content, '"1"').status_code

    with ThreadPoolExecutor(4) as pool:
        responses = list(pool.map(attempt, [b"phone", b"browser"] * 3))
    assert sorted(responses) == [200, 200, 200, 409, 409, 409]
    assert responses[0::2] == [responses[0]] * 3
    assert responses[1::2] == [responses[1]] * 3
    entry = client.get(url).json()
    assert entry["version"] == 2
    assert [file["id"] for file in entry["attachments"]] == [fid]
    assert len(set(get_settings().attachment_dir.iterdir()) - before) == 1


def test_deleted_parent_blocks_attachment_retry(client, body):
    client.post(ENTRIES, json=body)
    url = ENTRIES + "/" + body["id"]
    fid = str(uuid4())
    assert upload(client, url, fid, b"data", '"1"').status_code == 200
    assert client.delete(url, headers={"If-Match": '"2"'}).status_code == 204
    assert upload(client, url, fid, b"data", '"1"').status_code == 410


def test_non_uuid_file_id_is_rejected_before_persisting_a_blob(client, body):
    url = ENTRIES + "/" + body["id"]
    client.post(ENTRIES, json=body)
    before = set(get_settings().attachment_dir.iterdir())
    assert upload(client, url, "invalid-id", b"data", '"1"').status_code == 422
    assert client.get(url).json()["version"] == 1
    assert set(get_settings().attachment_dir.iterdir()) == before


def test_deletion_journal_survives_application_restart(monkeypatch):
    config = Settings(data_dir=get_settings().data_dir, require_if_match=True)
    monkeypatch.setitem(app.dependency_overrides, get_settings, lambda: config)
    record_id, fid = str(uuid4()), str(uuid4())
    url = f"{ENTRIES}/{record_id}"
    with TestClient(app) as first:
        body = {
            "id": record_id,
            "pet_id": first.get(f"{API}/bootstrap").json()["pet"]["id"],
            "occurred_at": "2026-01-01T12:00:00Z",
            "type": "note",
            "note": "restart",
            "payload": {},
        }
        assert first.post(ENTRIES, json=body).status_code == 200
        assert upload(first, url, fid, b"file", '"1"').status_code == 200
        assert first.delete(url, headers={"If-Match": '"2"'}).status_code == 204
        revision = first.get(ENTRIES).json()["revision"]
    with TestClient(app) as restarted:
        assert restarted.post(ENTRIES, json=body).status_code == 410
        assert upload(restarted, url, fid, b"file", '"1"').status_code == 410
        assert record_id not in restarted.get(f"{ENTRIES}/ids").json()
        assert restarted.get(ENTRIES).json()["revision"] == revision


def test_profile_has_an_independent_version(client, body):
    profile = client.get(f"{API}/bootstrap").json()["pet"]
    version = profile["version"]
    headers = {"If-Match": f'"{version}"'}
    client.post(ENTRIES, json=body)
    patch = {"name": profile["name"] + " •"}
    assert client.patch(f"{API}/pet", json=patch).status_code == 428
    updated = client.patch(f"{API}/pet", json=patch, headers=headers)
    assert updated.json()["version"] == version + 1
    assert client.patch(f"{API}/pet", json=patch, headers=headers).status_code == 412
    restored = client.patch(
        f"{API}/pet", json={"name": profile["name"]}, headers={"If-Match": updated.headers["etag"]}
    )
    assert restored.status_code == 200


def test_shared_android_contract(client, body):
    import json
    from pathlib import Path

    from neroops.models import EntryType

    diary = json.loads((Path(__file__).parent / "fixtures/android/diary.json").read_text())
    assert {entry["type"] for entry in diary["recent_entries"]} == {t.value for t in EntryType}
    for entry in diary["recent_entries"]:
        record = {**entry, "pet_id": body["pet_id"], "id": str(uuid4())}
        response = client.post(ENTRIES, json=record)
        assert response.status_code == 200, response.text
        assert response.json()["payload"] == record["payload"]
        invalid = {**record, "id": str(uuid4()), "payload": {**record["payload"], "extra": 1}}
        assert client.post(ENTRIES, json=invalid).status_code == 422
    period = {"from": "2040-01-10", "to": "2040-01-10"}
    report = client.get(f"{API}/reports/summary", params=period).json()
    assert report["total_entries"] == 9
    assert report["symptom_counts"] == {"ears": 3}
    assert report["daily_counts"] == [{"date": "2040-01-10", "count": 9}]


def test_concurrent_upload_increments_parent_only_once(client, body):
    client.post(ENTRIES, json=body)
    url = ENTRIES + "/" + body["id"]
    fid = str(uuid4())
    with ThreadPoolExecutor(4) as pool:
        statuses = list(
            pool.map(lambda _: upload(client, url, fid, b"same", '"1"').status_code, range(6))
        )
    assert statuses == [200] * 6
    entry = client.get(url).json()
    assert entry["version"] == 2
    assert [item["id"] for item in entry["attachments"]] == [fid]
