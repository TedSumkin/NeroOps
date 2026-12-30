#!/usr/bin/env python3
"""Encrypt consistent SQLite snapshots to an off-host age identity.

The server only needs the public recipient. All temporary plaintext lives
alongside the protected source or restore destination, never in /tmp.
"""

import argparse
import hashlib
import json
import os
import shutil
import sqlite3
import tempfile
import zipfile
from contextlib import closing
from datetime import UTC, datetime
from pathlib import Path
from uuid import UUID, uuid4

import pyrage
from pyrage import x25519

DIARY = "neroops.sqlite3"
ACCOUNTS = "accounts.sqlite3"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def regular(path: Path):
    require(path.is_file() and not path.is_symlink(), "Expected a regular file")
    return path


def init_key(identity: Path, recipient: Path) -> None:
    for path in (recipient, identity):
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        require(not path.exists() and not path.is_symlink(), "Key already exists")
    secret = x25519.Identity.generate()
    with identity.open("x") as stream:
        stream.write(str(secret) + "\n")
    with recipient.open("x") as stream:
        stream.write(str(secret.to_public()) + "\n")


def read_identity(path: Path):
    info = regular(path).stat()
    require(info.st_uid == os.getuid() and not info.st_mode & 0o077, "Private key must be 0600")
    return x25519.Identity.from_str(path.read_text().strip())


def snapshot(source: Path, target: Path):
    # The backup API reads committed WAL frames, never a live copy of just the main file.
    uri = regular(source).resolve().as_uri() + "?mode=ro"
    with closing(sqlite3.connect(uri, uri=True)) as db, closing(sqlite3.connect(target)) as copy:
        db.backup(copy)


def checked_rows(path: Path, query: str):
    uri = regular(path).resolve().as_uri() + "?mode=ro&immutable=1"
    with closing(sqlite3.connect(uri, uri=True)) as db:
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("PRAGMA temp_store=MEMORY")
        require(db.execute("PRAGMA integrity_check").fetchall() == [("ok",)], "SQLite damage")
        require(not db.execute("PRAGMA foreign_key_check").fetchone(), "Invalid references")
        return db.execute(query).fetchall()


def account_ids(root: Path):
    registry = root / ACCOUNTS
    if not registry.exists():
        return set()
    return {uid for (uid,) in checked_rows(registry, "SELECT id FROM users")}


def account_name(uid: str):
    return str(UUID(uid)) == uid


def diary_paths(root: Path, known: set[str]):
    if (root / DIARY).exists():
        yield Path(".")
    users = root / "users"
    if users.exists():
        require(users.is_dir() and not users.is_symlink(), "Invalid users directory")
        for child in sorted(users.iterdir()):
            require(child.is_dir() and not child.is_symlink(), "Invalid diary directory")
            require(account_name(child.name) and child.name in known, "Unregistered diary")
            yield Path("users", child.name)


def referenced_files(directory: Path):
    rows = checked_rows(
        directory / DIARY, "SELECT stored_name, sha256, size_bytes FROM attachments"
    )
    for name, digest, size in rows:
        require(Path(name).name == name and name not in ("", "..", "."), "Unsafe filename")
        yield Path("attachments", name), digest, size


def check_attachment(path: Path, digest: str, size: int):
    require(regular(path).stat().st_size == size, "Wrong attachment size")
    with path.open("rb") as stream:
        require(hashlib.file_digest(stream, "sha256").hexdigest() == digest, "Attachment damage")


def collect(data: Path, stage: Path):
    require((data / DIARY).exists() or (data / ACCOUNTS).exists(), "No diary or account database")
    if (data / ACCOUNTS).exists():
        snapshot(data / ACCOUNTS, stage / ACCOUNTS)
    for rel in diary_paths(data, account_ids(stage)):
        src, dst = data / rel, stage / rel
        require(not (src / "attachments").is_symlink(), "Unexpected link to attachments")
        (dst / "attachments").mkdir(parents=True)
        snapshot(src / DIARY, dst / DIARY)
        # New uploads after the snapshot must not enter it. A concurrent removal
        # before copy fails the whole run and leaves the previous archive intact.
        for file, digest, size in referenced_files(dst):
            shutil.copyfile(regular(src / file), dst / file)
            check_attachment(dst / file, digest, size)


def create_zip(stage: Path, stream):
    with zipfile.ZipFile(stream, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for file in sorted(stage.rglob("*")):
            if file.is_file():
                archive.write(file, file.relative_to(stage))
        archive.writestr(
            "manifest.json",
            json.dumps(
                {
                    "created_at": datetime.now(UTC).isoformat(),
                    "format_version": 2,
                }
            ),
        )


def unpack(stream, stage: Path):
    # Whitelist archive paths before writing any file. A valid age recipient
    # authenticates the ciphertext, but anyone knowing it may create a new file.
    with zipfile.ZipFile(stream) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), "Duplicate archive entry")
        require("manifest.json" in names, "Missing manifest")
        manifest = json.loads(archive.read("manifest.json"))
        require(manifest.get("format_version") in (1, 2), "Unknown backup format")
        for name in names:
            if name == "manifest.json":
                continue
            parts = name.split("/")
            require(
                all(p and p not in (".", "..") and "\\" not in p for p in parts),
                "Unsafe archive path",
            )
            sub = parts
            if parts[0] == "users":
                require(len(parts) >= 3 and account_name(parts[1]), "Invalid account path")
                sub = parts[2:]
            require(
                name == ACCOUNTS or sub == [DIARY] or (len(sub) == 2 and sub[0] == "attachments"),
                "Unknown archive member",
            )
            path = stage / name
            path.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(name) as source, path.open("xb") as target:
                shutil.copyfileobj(source, target)
    require((stage / DIARY).is_file() or (stage / ACCOUNTS).is_file(), "Empty backup")
    for rel in diary_paths(stage, account_ids(stage)):
        directory = stage / rel
        (directory / "attachments").mkdir(exist_ok=True)
        for file, digest, size in referenced_files(directory):
            check_attachment(directory / file, digest, size)


def publish(stream, output: Path, recipient: Path) -> Path:
    public = x25519.Recipient.from_str(regular(recipient).read_text().strip())
    output.mkdir(mode=0o700, parents=True, exist_ok=True)
    stamp = datetime.now(UTC).strftime("%Y%m%dT%H%M%SZ")
    destination = output / f"neroops-backup-{stamp}-{uuid4().hex}.zip.age"
    stream.seek(0)
    with tempfile.NamedTemporaryFile(dir=output) as target:
        pyrage.encrypt_io(stream, target, [public])
        target.flush()
        os.fsync(target.fileno())
        # Link a completely written ciphertext without replacing an earlier copy.
        os.link(target.name, destination)
    return destination


def process(args):
    # Numeric service users can have neither HOME nor a passwd record.
    # Resolve only defaults needed for the selected operation.
    if args.identity is None and (args.init_key or args.restore or args.rotate):
        args.identity = Path.home() / ".config/neroops/backup/owner.key"
    if args.recipient is None and not args.restore:
        args.recipient = Path.home() / ".config/neroops/backup/recipient.txt"
    data = args.data_dir.absolute()
    if args.init_key:
        init_key(args.identity, args.recipient)
        return args.recipient
    if args.restore:
        require(not data.exists() and not data.is_symlink(), "Restore to a new directory")
    if args.migrate or args.rotate:
        scratch = args.scratch or (args.migrate.parent if args.migrate else data)
    else:
        scratch = data.parent if args.restore else data
    with (
        tempfile.TemporaryDirectory(dir=scratch) as temporary,
        tempfile.TemporaryFile(dir=scratch) as stream,
    ):
        stage = Path(temporary) / "diary"
        stage.mkdir()
        if args.restore or args.rotate:
            with regular(args.restore or args.rotate).open("rb") as source:
                pyrage.decrypt_io(source, stream, [read_identity(args.identity)])
            unpack(stream, stage)
            if args.restore:
                stage.rename(data)
                return data
        elif args.migrate:
            with regular(args.migrate).open("rb") as source:
                unpack(source, stage)
            create_zip(stage, stream)
        else:
            collect(data, stage)
            create_zip(stage, stream)
        return publish(stream, args.output_dir, args.recipient)


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--init-key", action="store_true", help="Create a new age identity")
    mode.add_argument("--restore", type=Path, help="Restore .age to an absent --data-dir")
    mode.add_argument("--migrate", type=Path, help="Validate and encrypt a legacy ZIP")
    mode.add_argument("--rotate", type=Path, help="Re-encrypt .age for a different recipient")
    parser.add_argument("--service", action="store_true", help="Require the VPS worker credentials")
    parser.add_argument("--data-dir", type=Path, default=Path("./data"))
    parser.add_argument("--output-dir", type=Path, default=Path("./backups"))
    parser.add_argument("--identity", type=Path)
    parser.add_argument("--recipient", type=Path)
    parser.add_argument("--scratch", type=Path, help="Protected staging area for migrate/rotate")
    args = parser.parse_args()
    if args.service and (
        os.getuid() != 10001
        or os.geteuid() != 10001
        or os.getgid() != 10001
        or os.getegid() != 10001
        or os.getgroups()
    ):
        parser.exit(1, "VPS backup requires UID/GID 10001 and no supplementary groups.\n")
    try:
        print(process(args))
    except (
        ValueError,
        OSError,
        RuntimeError,
        sqlite3.Error,
        zipfile.BadZipFile,
        pyrage.DecryptError,
        pyrage.EncryptError,
        pyrage.RecipientError,
        pyrage.IdentityError,
    ) as exc:
        parser.exit(
            1, f"Backup operation failed ({type(exc).__name__}). Check keys, paths and data.\n"
        )


if __name__ == "__main__":
    main()
