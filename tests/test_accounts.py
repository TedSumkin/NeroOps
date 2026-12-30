"""Email proof, bearer and browser sessions, and isolation through real API routes."""

import io
import json
import socket
import sqlite3
from concurrent.futures import ThreadPoolExecutor
from email import policy
from email.parser import BytesParser
from queue import Queue
from uuid import uuid4
from zipfile import ZipFile

import pytest
from aiosmtpd.controller import Controller
from fastapi.testclient import TestClient
from neroops.config import Settings
from neroops.main import app

ORIGIN = "https://diary.example.org"
API = "/api/v1"
AUTH = API + "/auth"
A = "alice@example.org"
B = "bob@example.org"
PASSWORD = "correct puppy stable 391"
OTHER = "updated puppy kennel 924"
ANDROID = {"X-NeroOps-Client": "android"}
WEB = {"X-NeroOps-Client": "web", "Origin": ORIGIN}


class Mailbox:
    def __init__(self):
        self.messages = Queue()

    async def handle_DATA(self, server, session, envelope):  # noqa: N802
        self.messages.put(BytesParser(policy=policy.default).parsebytes(envelope.content))
        return "250 Accepted"

    def code(self, email):
        msg = self.messages.get(timeout=2)
        assert msg["to"] == email
        assert PASSWORD not in msg.get_content()
        return msg.get_content().splitlines()[2]


@pytest.fixture
def site(tmp_path, monkeypatch):
    mailbox = Mailbox()
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    smtp = Controller(mailbox, hostname="127.0.0.1", port=port)
    smtp.start()
    try:
        settings = Settings(
            data_dir=tmp_path,
            account_origin=ORIGIN,
            smtp_host="127.0.0.1",
            smtp_port=port,
            smtp_sender="sender@example.org",
        )
        monkeypatch.setattr(app.state, "settings", settings, raising=False)
        with TestClient(app, base_url=ORIGIN, headers=ANDROID) as client:
            yield client, mailbox
    finally:
        smtp.stop()


def post(client, action, **fields):
    return client.post(f"{AUTH}/{action}", json=fields)


def register(site, email=A):
    client, box = site
    assert post(client, "register", email=email).status_code == 202
    code = box.code(email)
    assert post(client, "verify", email=email, code=code, password=PASSWORD).status_code == 204
    return code


def login(client, email=A, password=PASSWORD):
    reply = post(client, "login", email=email, password=password)
    assert reply.status_code == 200
    return {"Authorization": f"Bearer {reply.json()['token']}"}


def test_owner_mode_does_not_accept_account_credentials():
    with TestClient(app) as c:
        assert c.get(AUTH + "/status").json() == {"enabled": False}
        assert c.post(AUTH + "/register", json={"email": A}).status_code == 404
        assert c.get(API + "/bootstrap", headers={"Authorization": "Bearer x"}).status_code == 401
        assert c.get(API + "/bootstrap").status_code == 200


def test_requires_https_same_origin_and_known_client(site):
    c, _ = site
    assert c.get(API + "/health").status_code == 200
    assert c.get(AUTH + "/status").json() == {"enabled": True}
    assert c.get(API + "/bootstrap").status_code == 401
    assert c.get(API + "/export", headers={"Authorization": "Basic aaa"}).status_code == 401
    for url in ("http://diary.example.org", "https://attacker.example.org"):
        assert c.get(url + AUTH + "/status").status_code == 403
    for headers in (
        {"Origin": "null"},
        {"Origin": "https://evil.example.org"},
        {"X-NeroOps-Client": ""},
    ):
        assert c.post(AUTH + "/register", json={"email": A}, headers=headers).status_code == 403
    bad = post(c, "login", email="invalid", password=PASSWORD)
    assert bad.status_code == 422 and PASSWORD not in bad.text
    assert PASSWORD not in c.post(AUTH + "/login", content=PASSWORD).text


def test_verification_and_resend_are_single_use_without_enumeration(site, tmp_path):
    c, box = site
    response = post(c, "register", email=A.upper())
    assert response.status_code == 202
    code = box.code(A)
    before = post(c, "login", email=A, password=PASSWORD)
    assert before.status_code == 401
    assert post(c, "resend", email=A).status_code == 202
    new_code = box.code(A)
    assert code != new_code
    assert post(c, "verify", email=A, code=code, password=PASSWORD).status_code == 400
    assert post(c, "reset", email=A, code=new_code, password=PASSWORD).status_code == 400
    assert post(c, "verify", email=B, code=new_code, password=PASSWORD).status_code == 400
    assert post(c, "verify", email=A, code=new_code, password="short").status_code == 422
    assert post(c, "verify", email=A, code=new_code, password=PASSWORD).status_code == 204
    assert post(c, "verify", email=A, code=new_code, password=OTHER).status_code == 400
    repeat = post(c, "register", email=A)
    assert (repeat.status_code, repeat.content) == (response.status_code, response.content)
    assert box.messages.empty()
    assert post(c, "login", email=A, password=OTHER).content == before.content
    token = login(c, A.upper())["Authorization"].split()[1]
    raw = (tmp_path / "accounts.sqlite3").read_bytes()
    assert b"$argon2id$" in raw
    for secret in (code, new_code, token, PASSWORD):
        assert secret.encode() not in raw


def test_browser_cookie_is_scoped_and_stale_tab_cannot_edit_or_download(site):
    c, _ = site
    register(site)
    c.headers.update(WEB)
    reply = post(c, "login", email=A, password=PASSWORD)
    assert reply.status_code == 200 and "token" not in reply.json()
    cookie = reply.headers["set-cookie"].lower()
    for flag in ("__host-neroops=", "secure", "httponly", "samesite=strict", "path=/"):
        assert flag in cookie
    assert "domain=" not in cookie
    assert reply.headers["cache-control"] == "no-store"
    uid = reply.json()["id"]
    assert c.get(AUTH + "/status").json()["id"] == uid
    for stale in ("", str(uuid4())):
        hdr = {"X-NeroOps-Account": stale}
        assert c.get(API + "/entries", headers=hdr).status_code == 403
        assert c.patch(API + "/pet", json={"name": "B"}, headers=hdr).status_code == 403
        assert c.get(API + "/export?account=" + stale).status_code == 403
    assert c.get(API + "/export?account=" + uid).status_code == 200
    c.headers.update({"X-NeroOps-Account": uid})
    assert c.get(API + "/entries").status_code == 200
    del c.headers["Origin"]
    assert c.patch(API + "/pet", json={"name": "B"}).status_code == 403
    c.headers.update(WEB)
    assert post(c, "logout").status_code == 204
    assert c.get(API + "/entries").status_code == 401


def test_personal_diaries_are_physically_separate(site, tmp_path):
    c, _ = site
    register(site)
    register(site, B)
    a, b = login(c), login(c, B)
    path = API + "/entries"
    first = c.get(API + "/bootstrap", headers=a).json()
    second = c.get(API + "/bootstrap", headers=b).json()
    assert first["pet"]["id"] != second["pet"]["id"]
    item = {
        "id": str(uuid4()),
        "pet_id": first["pet"]["id"],
        "type": "note",
        "occurred_at": "2026-01-06T10:00:00Z",
        "note": "alice secret",
        "payload": {},
    }
    assert c.post(path, json=item, headers=a).status_code == 200
    assert c.post(path, json=item, headers=b).status_code >= 400
    entry = path + "/" + item["id"]
    file = c.post(
        entry + "/attachments",
        headers=a,
        files={"file": ("image.png", b"private photo", "image/png")},
    ).json()
    assert c.get(file["url"], headers=a).content == b"private photo"
    assert c.get(file["url"], headers=b).status_code == 404
    assert c.delete(file["url"], headers=b).status_code == 404
    assert c.patch(entry, json={"note": "changed"}, headers=b).status_code == 404
    assert c.delete(entry, headers=b).status_code == 404
    assert c.get(path + "/ids", headers=b).json() == []
    assert c.get(path, headers=b).json()["total"] == 0
    period = "?from=2026-01-06&to=2026-01-06"
    summary = API + "/reports/summary" + period
    assert c.get(summary, headers=a).json()["total_entries"] == 1
    assert c.get(summary, headers=b).json()["total_entries"] == 0
    with ZipFile(io.BytesIO(c.get(API + "/export", headers=b).content)) as z:
        assert json.loads(z.read("entries.json")) == []
        assert not any(name.startswith("attachments/") for name in z.namelist())
    assert len(list(tmp_path.glob("users/*/neroops.sqlite3"))) == 2
    assert c.get(entry, headers=a).json()["note"] == item["note"]


def test_reset_change_and_revoke_all_end_every_session(site):
    c, box = site
    register(site)
    a, b = login(c), login(c)
    unknown = post(c, "forgot", email=B)
    assert box.messages.empty()
    reset = post(c, "forgot", email=A)
    assert (unknown.status_code, unknown.content) == (reset.status_code, reset.content)
    code = box.code(A)
    assert post(c, "reset", email=A, code=code, password=OTHER).status_code == 204
    assert post(c, "reset", email=A, code=code, password=PASSWORD).status_code == 400
    assert post(c, "login", email=A, password=PASSWORD).status_code == 401
    for auth in (a, b):
        assert c.get(API + "/bootstrap", headers=auth).status_code == 401
    current = login(c, password=OTHER)
    post(c, "forgot", email=A)
    stale = box.code(A)
    change = AUTH + "/change-password"
    assert (
        c.post(change, json={"current": "wrong", "password": PASSWORD}, headers=current).status_code
        == 400
    )
    assert (
        c.post(change, json={"current": OTHER, "password": PASSWORD}, headers=current).status_code
        == 204
    )
    assert post(c, "reset", email=A, code=stale, password=OTHER).status_code == 400
    assert c.get(API + "/bootstrap", headers=current).status_code == 401
    one, two = login(c), login(c)
    assert c.post(AUTH + "/revoke-all", json={}, headers=one).status_code == 204
    for auth in (one, two):
        assert c.get(API + "/bootstrap", headers=auth).status_code == 401


def test_expiry_limits_and_atomic_consumption(site, tmp_path):
    c, box = site
    post(c, "register", email=A)
    code = box.code(A)
    with sqlite3.connect(tmp_path / "accounts.sqlite3") as db:
        db.execute("UPDATE codes SET expires=0")
    assert post(c, "verify", email=A, code=code, password=PASSWORD).status_code == 400
    post(c, "resend", email=A)
    code = box.code(A)
    with ThreadPoolExecutor(2) as pool:
        outcomes = list(
            pool.map(
                lambda _: post(c, "verify", email=A, code=code, password=PASSWORD).status_code,
                range(2),
            )
        )
    assert sorted(outcomes) == [204, 400]
    token = login(c)
    with sqlite3.connect(tmp_path / "accounts.sqlite3") as db:
        db.execute("UPDATE sessions SET expires=0")
    assert c.get(API + "/bootstrap", headers=token).status_code == 401
    for _ in range(12):
        reply = post(c, "login", email=B, password="bad")
        assert reply.status_code in (401, 429)
    assert reply.status_code == 429


def test_public_gateway_only_opens_for_account_aware_server(site):
    client, _ = site
    assert client.get(AUTH + "/ready").status_code == 204
    assert client.get(API + "/entries").status_code == 401


def test_owner_api_refuses_requests_from_account_gateway():
    with TestClient(app) as client:
        assert client.get(AUTH + "/ready").status_code == 403
        headers = {"X-NeroOps-Require-Accounts": "yes"}
        assert client.get(API + "/bootstrap", headers=headers).status_code == 403


def test_account_mode_requires_https_and_verified_transport_for_external_mail():
    with pytest.raises(ValueError):
        Settings(account_origin="http://diary.example.org")
    with pytest.raises(ValueError):
        Settings(account_origin=ORIGIN, smtp_host="smtp.example.org")
    config = Settings(account_origin=ORIGIN, smtp_host="smtp.example.org", smtp_starttls=True)
    assert config.smtp_starttls


def test_exercise_reads_mutations_and_exports_stay_in_one_diary(site):
    c, _ = site
    register(site)
    register(site, B)
    alice, bob = login(c), login(c, B)
    url = API + "/exercises"
    pet = c.get(API + "/bootstrap", headers=alice).json()["pet"]["id"]
    fields = {"pet_id": pet, "name": "Private lesson", "videos": ["https://example.org/a"]}
    saved = c.post(url, json=fields, headers=alice)
    assert saved.status_code == 201
    item = saved.json()
    assert c.get(url, headers=bob).json() == []
    assert c.post(url, headers=bob, json=fields).status_code == 404
    path = url + "/" + item["id"]
    headers = {**bob, "If-Match": saved.headers["etag"]}
    assert c.put(path, headers=headers, json=fields).status_code == 404
    assert c.delete(path, headers=headers).status_code == 404
    assert c.get(url, headers=alice).json() == [item]
    for identity, expected in [(alice, [item]), (bob, [])]:
        result = c.get(API + "/export?include_exercises=true", headers=identity)
        assert result.status_code == 200
        with ZipFile(io.BytesIO(result.content)) as archive:
            assert json.loads(archive.read("exercises.json")) == expected
