"""Restore a real pre-Android diary to another volume before upgrading it."""

import hashlib
import os
import sqlite3
import subprocess
import sys
from pathlib import Path
from uuid import uuid4


def upgrade(directory: Path, target: str):
    subprocess.run(
        [sys.executable, "-m", "alembic", "upgrade", target],
        env={**os.environ, "NEROOPS_DATA_DIR": str(directory)},
        check=True,
        capture_output=True,
    )


def test_old_backup_can_be_restored_and_migrated(tmp_path):
    original, restored = tmp_path / "before", tmp_path / "restored"
    upgrade(original, "0001")
    pet_id, entry_id, file_id = (str(uuid4()) for _ in range(3))
    document = b"old diary attachment"
    (original / "attachments" / "old.png").write_bytes(document)
    with sqlite3.connect(original / "neroops.sqlite3") as db:
        db.execute(
            "INSERT INTO pets VALUES (?, 'Nero', 'dog', NULL, NULL, CURRENT_TIMESTAMP)", (pet_id,)
        )
        db.execute(
            "INSERT INTO entries VALUES (?, ?, 'note', CURRENT_TIMESTAMP, 'hello',"
            " '{}', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
            (entry_id, pet_id),
        )
        db.execute(
            "INSERT INTO attachments VALUES (?, ?, 'image.png', 'old.png', 'image/png',"
            " ?, ?, CURRENT_TIMESTAMP)",
            (file_id, entry_id, len(document), hashlib.sha256(document).hexdigest()),
        )
    cli = [sys.executable, "scripts/backup.py"]
    env = {**os.environ, "HOME": str(tmp_path)}
    subprocess.run([*cli, "--init-key"], env=env, check=True, capture_output=True)
    run = subprocess.run(
        [*cli, "--data-dir", original, "--output-dir", tmp_path],
        env=env,
        check=True,
        capture_output=True,
        text=True,
    )
    subprocess.run(
        [*cli, "--restore", run.stdout.strip(), "--data-dir", restored],
        env=env,
        check=True,
        capture_output=True,
    )
    upgrade(restored, "head")
    upgrade(restored, "head")
    with sqlite3.connect(restored / "neroops.sqlite3") as db:
        assert db.execute("PRAGMA integrity_check").fetchone()[0] == "ok"
        assert db.execute("PRAGMA foreign_key_check").fetchall() == []
        assert db.execute("SELECT id,version,revision FROM pets").fetchone() == (pet_id, 1, 0)
        assert db.execute("SELECT id,note,version FROM entries").fetchone() == (
            entry_id,
            "hello",
            1,
        )
        stored, expected = db.execute("SELECT stored_name,sha256 FROM attachments").fetchone()
        data = (restored / "attachments" / stored).read_bytes()
        assert data == document
        assert hashlib.sha256(data).hexdigest() == expected
        assert db.execute("SELECT count(*) FROM creations").fetchone() == (0,)
    with sqlite3.connect(original / "neroops.sqlite3") as db:
        assert db.execute("SELECT version_num FROM alembic_version").fetchone() == ("0001",)
