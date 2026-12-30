"""Exercise the installed CLI with independent age identities and disposable diaries."""

import hashlib
import os
import sqlite3
import subprocess
import sys
import zipfile
from contextlib import closing
from pathlib import Path
from uuid import uuid4

import pytest

SCRIPT = Path("scripts/backup.py").resolve()


def run(home, *args, fails=False):
    result = subprocess.run(
        [sys.executable, SCRIPT, *args],
        env={**os.environ, "HOME": str(home)},
        capture_output=True,
        text=True,
    )
    if fails:
        assert result.returncode != 0
        assert "AGE-SECRET-KEY" not in result.stderr
        return
    assert result.returncode == 0, result.stderr
    return Path(result.stdout.strip())


def diary(root, marker=b"private-attachment-needle"):
    (root / "attachments").mkdir(parents=True)
    (root / "attachments" / "proof.pdf").write_bytes(marker)
    db = sqlite3.connect(root / "neroops.sqlite3")
    db.execute("PRAGMA journal_mode=WAL")
    db.execute("CREATE TABLE attachments (stored_name TEXT, sha256 TEXT, size_bytes INT)")
    db.execute("CREATE TABLE pets (name TEXT)")
    db.execute("INSERT INTO pets VALUES ('private-diary-needle')")
    db.execute(
        "INSERT INTO attachments VALUES ('proof.pdf', ?, ?)",
        (hashlib.sha256(marker).hexdigest(), len(marker)),
    )
    db.commit()
    return db


@pytest.fixture
def keys(tmp_path):
    run(tmp_path, "--init-key")
    root = tmp_path / ".config/neroops/backup"
    return root / "owner.key", root / "recipient.txt"


def test_missing_recipient_cannot_fall_back_to_plaintext(tmp_path):
    with closing(diary(tmp_path / "db")):
        run(tmp_path, "--data-dir", tmp_path / "db", "--output-dir", tmp_path / "out", fails=True)
    assert not list((tmp_path / "out").glob("*"))


def test_offsite_key_wal_accounts_and_multiple_diaries(tmp_path, keys):
    private, public = keys
    assert private.stat().st_mode & 0o077 == 0
    assert public.read_text().startswith("age1")
    assert private.read_text().strip() not in public.read_text()
    before = private.read_bytes()
    run(tmp_path, "--init-key", fails=True)
    assert private.read_bytes() == before
    server, root, out = tmp_path / "vps", tmp_path / "db", tmp_path / "out"
    a, b = str(uuid4()), str(uuid4())
    with (
        closing(diary(root)),
        closing(diary(root / "users" / a, b"private-A")),
        closing(diary(root / "users" / b, b"private-B")),
        closing(sqlite3.connect(root / "accounts.sqlite3")) as db,
    ):
        db.execute("CREATE TABLE users (id TEXT PRIMARY KEY)")
        db.executemany("INSERT INTO users VALUES (?)", [(a,), (b,)])
        db.commit()
        assert (root / "neroops.sqlite3-wal").is_file()
        result = run(server, "--data-dir", root, "--output-dir", out, "--recipient", public)
    assert result.suffix == ".age"
    assert result.stat().st_mode & 0o077 == 0
    assert list(out.iterdir()) == [result]
    data = result.read_bytes()
    assert data.startswith(b"age-encryption.org/v1")
    for needle in (b"SQLite format", b"private-", a.encode(), b"proof.pdf"):
        assert needle not in data
    restored = tmp_path / "restored"
    run(tmp_path, "--restore", result, "--data-dir", restored)
    assert (restored / "attachments/proof.pdf").read_bytes() == b"private-attachment-needle"
    for uid, marker in ((a, b"private-A"), (b, b"private-B")):
        user = restored / "users" / uid
        assert (user / "attachments/proof.pdf").read_bytes() == marker
        with closing(sqlite3.connect(user / "neroops.sqlite3")) as db:
            assert db.execute("SELECT name FROM pets").fetchone() == ("private-diary-needle",)
    with closing(sqlite3.connect(restored / "accounts.sqlite3")) as db:
        assert sorted(db.execute("SELECT id FROM users")) == sorted([(a,), (b,)])
    run(tmp_path, "--restore", result, "--data-dir", restored, fails=True)


def test_bad_key_tampering_and_key_rotation(tmp_path, keys):
    other = tmp_path / "other"
    run(other, "--init-key")
    root = tmp_path / "db"
    with closing(diary(root, os.urandom(150_000))):
        source = run(tmp_path, "--data-dir", root, "--output-dir", tmp_path / "out")
    restored = tmp_path / "restored"
    run(other, "--restore", source, "--data-dir", restored, fails=True)
    assert not restored.exists()
    data = source.read_bytes()
    bad = tmp_path / "bad.age"
    for malformed in (data[:-1], data[:100000] + b"xx" + data[100002:]):
        bad.write_bytes(malformed)
        run(tmp_path, "--restore", bad, "--data-dir", restored, fails=True)
        assert not restored.exists()
    rotated = run(
        tmp_path,
        "--rotate",
        source,
        "--recipient",
        other / ".config/neroops/backup/recipient.txt",
        "--output-dir",
        tmp_path / "out",
        "--data-dir",
        root,
    )
    assert rotated != source and source.read_bytes() == data
    run(tmp_path, "--restore", rotated, "--data-dir", restored, fails=True)
    run(other, "--restore", rotated, "--data-dir", restored)
    assert (root / "attachments/proof.pdf").read_bytes() == (
        restored / "attachments/proof.pdf"
    ).read_bytes()


@pytest.mark.parametrize("fault", ["missing", "mismatch", "link", "bad_id", "missing_registry"])
def test_inconsistent_or_untrusted_input_does_not_publish(tmp_path, keys, fault):
    root, out = tmp_path / "db", tmp_path / "out"
    with closing(diary(root)):
        source = root / "attachments/proof.pdf"
        if fault == "missing":
            source.unlink()
        elif fault == "mismatch":
            source.write_bytes(b"corrupt")
        elif fault == "link":
            outside = tmp_path / "private"
            source.rename(outside)
            source.symlink_to(outside)
        else:
            name = "bad" if fault == "bad_id" else str(uuid4())
            diary(root / "users" / name).close()
        run(tmp_path, "--data-dir", root, "--output-dir", out, fails=True)
    assert not list(out.glob("*"))


def test_legacy_migration_keeps_source_and_rejects_traversal(tmp_path, keys):
    root = tmp_path / "db"
    diary(root).close()
    legacy = tmp_path / "old.zip"
    with zipfile.ZipFile(legacy, "w") as archive:
        archive.write(root / "neroops.sqlite3", "neroops.sqlite3")
        archive.write(root / "attachments/proof.pdf", "attachments/proof.pdf")
        archive.writestr("manifest.json", '{"format_version": 1}')
    before = legacy.read_bytes()
    out = tmp_path / "out"
    converted = run(tmp_path, "--migrate", legacy, "--output-dir", out)
    assert legacy.read_bytes() == before
    run(tmp_path, "--restore", converted, "--data-dir", tmp_path / "restored")
    with zipfile.ZipFile(legacy, "a") as archive:
        archive.writestr("../overwritten", "no")
    run(tmp_path, "--migrate", legacy, "--output-dir", out, fails=True)
    assert not (tmp_path / "overwritten").exists()
    assert list(out.iterdir()) == [converted]


def test_account_storage_without_owner_diary(tmp_path, keys):
    root, out = tmp_path / "db", tmp_path / "out"
    root.mkdir()
    with closing(sqlite3.connect(root / "accounts.sqlite3")) as db:
        db.execute("CREATE TABLE users(id TEXT PRIMARY KEY)")
        db.commit()
    result = run(tmp_path, "--data-dir", root, "--output-dir", out)
    restored = tmp_path / "restored"
    run(tmp_path, "--restore", result, "--data-dir", restored)
    assert (restored / "accounts.sqlite3").exists()
    assert not (restored / "neroops.sqlite3").exists()


def test_launchd_requires_recipient_before_installing_jobs(tmp_path, monkeypatch):
    import importlib.util

    path = SCRIPT.with_name("install_launch_agents.py")
    spec = importlib.util.spec_from_file_location("launchd", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    monkeypatch.setenv("HOME", str(tmp_path))
    monkeypatch.setattr(module, "launchctl", lambda *args, **kwargs: None)
    project, agents = tmp_path / "project", tmp_path / "agents"
    for name in (".venv/bin/uvicorn", ".venv/bin/python", "frontend/dist/index.html"):
        file = project / name
        file.parent.mkdir(parents=True, exist_ok=True)
        file.touch()
    with pytest.raises(SystemExit, match="recipient"):
        module.install(project, agents)
    assert not agents.exists()
    run(tmp_path, "--init-key")
    module.install(project, agents)
    payload = (agents / "com.neroops.backup.plist").read_bytes()
    assert b"--recipient" in payload and b"recipient.txt" in payload
    assert b"owner.key" not in payload


def test_explicit_keys_work_without_home_or_passwd_entry(tmp_path, keys):
    # Match the VPS systemd service's numeric UID, without changing our real user.
    script = """
import os, pwd, runpy, sys
os.environ.pop("HOME", None)
def missing(uid):
    raise KeyError(uid)
pwd.getpwuid = missing
sys.argv = sys.argv[1:]
runpy.run_path(sys.argv[0], run_name="__main__")
"""
    cmd = [sys.executable, "-I", "-c", script, SCRIPT]
    private, public = keys
    root = tmp_path / "data"
    diary(root).close()
    backup = subprocess.run(
        [*cmd, "--data-dir", root, "--recipient", public, "--output-dir", tmp_path],
        text=True,
        capture_output=True,
    )
    assert backup.returncode == 0, backup.stderr
    restored = tmp_path / "restored"
    subprocess.run(
        [*cmd, "--restore", backup.stdout.strip(), "--identity", private, "--data-dir", restored],
        check=True,
    )
    assert (restored / "attachments/proof.pdf").read_bytes() == b"private-attachment-needle"


@pytest.mark.parametrize(
    ("uid", "gid", "groups", "success"),
    [
        (10001, 10001, [], True),
        (0, 0, [0], False),
        (10001, 0, [], False),
        (10001, 10001, [0], False),
        (10002, 10001, [], False),
    ],
)
def test_service_requires_dropped_credentials(tmp_path, keys, uid, gid, groups, success):
    # Simulate the service process without touching actual user or group credentials.
    script = f"""
import os, runpy, sys
os.getuid = os.geteuid = lambda: {uid}
os.getgid = os.getegid = lambda: {gid}
os.getgroups = lambda: {groups}
sys.argv = sys.argv[1:]
runpy.run_path(sys.argv[0], run_name="__main__")
"""
    db, out = tmp_path / "db", tmp_path / "out"
    diary(db).close()
    result = subprocess.run(
        [
            sys.executable,
            "-I",
            "-c",
            script,
            SCRIPT,
            "--service",
            "--recipient",
            keys[1],
            "--data-dir",
            db,
            "--output-dir",
            out,
        ],
        capture_output=True,
        text=True,
    )
    if success:
        assert result.returncode == 0, result.stderr
        assert Path(result.stdout.strip()).exists()
    else:
        assert result.returncode != 0 and "10001" in result.stderr
        assert not out.exists()
