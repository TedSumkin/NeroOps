"""Emulate cryptsetup, Docker, systemd and mount operations. Never use a real device."""

import json
import os
import sqlite3
import subprocess
import sys
from importlib.machinery import SourceFileLoader
from importlib.util import module_from_spec, spec_from_loader
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
KEY = b"A" * 64
NEW = b"B" * 64


@pytest.fixture
def vault(tmp_path, monkeypatch):
    loader = SourceFileLoader("vault", str(ROOT / "deploy/neroops-vault"))
    v = module_from_spec(spec_from_loader("vault", loader))
    loader.exec_module(v)
    v.STATE = tmp_path / "state"
    v.IMAGE = v.STATE / "volume.luks"
    v.MOUNT = tmp_path / "mounted"
    v.OLD = tmp_path / "owner"
    v.DEVICE = tmp_path / "device"
    v.STATE.mkdir(mode=0o700)
    v.MOUNT.mkdir(mode=0o700)
    v.OLD.mkdir()
    v.commands = []
    v.mapping_ok = True
    v.mounted = False
    v.running = False
    v.reject = None
    v.allow_backup_access = lambda: None

    def fake_run(*args, key=None, new_key=None):
        command = " ".join(str(a) for a in args)
        v.commands.append((command, key, new_key))
        assert KEY.decode() not in command and NEW.decode() not in command
        if v.reject and v.reject in command:
            raise subprocess.CalledProcessError(1, args)
        if args[0] == "mount":
            v.mounted = True
        if args[0] == "docker":
            return "true" if v.running else "false"
        return ""

    v.run = fake_run
    v.mapping_matches = lambda: v.mapping_ok
    v.mounted_here = lambda: v.mounted
    v.fix_owner = lambda path: None
    monkeypatch.setattr(os, "posix_fallocate", lambda fd, start, size: None, raising=False)
    return v


def test_init_refuses_existing_file_even_if_empty(vault):
    vault.IMAGE.write_bytes(b"untouched")
    with pytest.raises((FileExistsError, RuntimeError)):
        vault.initialize(KEY)
    assert vault.IMAGE.read_bytes() == b"untouched"
    assert not vault.commands


def test_no_key_or_foreign_mapping_can_never_trigger_mkfs(vault):
    with pytest.raises(RuntimeError):
        vault.initialize(b"short")
    assert not vault.IMAGE.exists()
    vault.mapping_ok = False
    with pytest.raises(RuntimeError):
        vault.initialize(KEY)
    assert all(not cmd.startswith("mkfs") for cmd, *_ in vault.commands)


def test_new_file_uses_luks2_and_confined_mount(vault):
    vault.initialize(KEY)
    commands = [cmd for cmd, *_ in vault.commands]
    assert "luksFormat" in commands[0] and "--type luks2" in commands[0]
    assert "--key-file -" in commands[0] and str(vault.IMAGE) in commands[0]
    assert vault.commands[0][1] == KEY
    assert "cryptsetup open" in commands[1]
    assert commands[2] == f"mkfs.ext4 {vault.DEVICE}"
    assert "nosuid,nodev,noexec" in commands[3]
    with pytest.raises(RuntimeError):
        vault.check()  # no checked diary yet


def test_unlock_does_not_mount_over_plain_files_or_format_on_failure(vault):
    vault.IMAGE.touch()
    (vault.MOUNT / "data").mkdir()
    with pytest.raises(RuntimeError):
        vault.unlock(KEY)
    assert not vault.commands
    (vault.MOUNT / "data").rmdir()
    vault.reject = "cryptsetup open"
    with pytest.raises(subprocess.CalledProcessError):
        vault.unlock(KEY)
    assert all("mkfs" not in cmd and "luksFormat" not in cmd for cmd, *_ in vault.commands)


def test_stage_requires_stopped_owner_valid_db_and_exact_mount(vault):
    vault.initialize(KEY)
    vault.running = True
    with pytest.raises(RuntimeError):
        vault.stage()
    vault.running = False
    (vault.OLD / "neroops.sqlite3").write_bytes(b"invalid")
    with pytest.raises((RuntimeError, sqlite3.DatabaseError)):
        vault.stage()
    assert not (vault.MOUNT / "data").exists()
    (vault.OLD / "neroops.sqlite3").unlink()
    with sqlite3.connect(vault.OLD / "neroops.sqlite3") as db:
        db.execute("CREATE TABLE pets (id TEXT)")
        db.execute("INSERT INTO pets VALUES ('unchanged')")
    (vault.OLD / "attachments").mkdir()
    (vault.OLD / "attachments/proof").write_bytes(KEY)
    vault.stage()
    assert (vault.STATE / "active").is_file()
    vault.check()
    assert (vault.MOUNT / "data/attachments/proof").read_bytes() == KEY
    assert (vault.OLD / "attachments/proof").read_bytes() == KEY
    with pytest.raises(RuntimeError):
        vault.stage()
    vault.mounted = False
    with pytest.raises(RuntimeError):
        vault.check()
    vault.mounted = True
    vault.mapping_ok = False
    with pytest.raises(RuntimeError):
        vault.check()


def test_rekey_proves_new_key_before_retiring_previous(vault):
    vault.initialize(KEY)
    vault.commands.clear()
    with pytest.raises(RuntimeError):
        vault.rotate(KEY + KEY)
    vault.rotate(KEY + NEW)
    actions = vault.commands
    assert "luksAddKey" in actions[0][0] and actions[0][1:] == (KEY, NEW)
    assert "--test-passphrase" in actions[1][0] and actions[1][1] == NEW
    assert "luksRemoveKey" in actions[2][0] and actions[2][1] == KEY
    vault.commands.clear()
    vault.reject = "--test-passphrase"
    with pytest.raises(subprocess.CalledProcessError):
        vault.rotate(KEY + NEW)
    assert all("luksRemoveKey" not in cmd for cmd, *_ in vault.commands)


def test_launch_and_compose_guard_against_fallback(tmp_path):
    override = json.loads((ROOT / "compose.vault.yaml").read_text())
    service = override["services"]["neroops"]
    assert service["restart"] == "no"
    for name in ("data", "scratch"):
        assert {
            "type": "bind",
            "source": "/srv/neroops-vault/" + name,
            "target": "/" + name,
            "bind": {"create_host_path": False},
        } in service["volumes"]
    unit = (ROOT / "deploy/neroops-vault.service").read_text()
    assert "ExecStartPre=/usr/local/sbin/neroops-vault check-owner" in unit
    assert "compose.vps.yaml -f compose.vault.yaml up" in unit
    assert "ExecStartPre=" in unit[: unit.index("ExecStart=")]
    assert "WantedBy=multi-user.target" not in unit


@pytest.mark.parametrize(
    ("path", "allow"),
    [
        ("/srv/neroops-vault/data", False),
        ("/srv/neroops/data", True),
        ("/unknown", False),
    ],
)
def test_scoped_key_cannot_start_an_unchecked_mount(tmp_path, path, allow):
    # Source a copy with command paths redirected to fakes, never call a real docker.
    script = (ROOT / "deploy/neroops-control").read_text()
    local = tmp_path / "control"
    local.write_text(
        script.replace("/usr/sbin:/usr/bin:/sbin:/bin", f"{tmp_path}:/usr/bin:/bin")
        .replace("/run/lock/", f"{tmp_path}/")
        .replace("/usr/local/sbin/neroops-vault", f"{tmp_path}/deny")
        .replace("/var/lib/neroops-vault", str(tmp_path / "vault"))
    )
    for name in ("flock", "curl", "deny", "docker"):
        fake = tmp_path / name
        fake.write_text(
            f'#!/bin/sh\necho {name} "$@" >> "{tmp_path}/trace"\n'
            + {
                "deny": "exit 1\n",
                "docker": f"""case "$*" in
*Mounts*) echo '{path} {Path(path).parent}/scratch' ;;
*Config.Env*) echo "$MODE" ;;
inspect*) echo '{"0" * 64} neroops/neroops' ;;
esac
""",
            }.get(name, "exit 0\n")
        )
        fake.chmod(0o700)
    env = {"SSH_ORIGINAL_COMMAND": "start"}
    result = subprocess.run(["sh", local], env=env, capture_output=True)
    assert (result.returncode == 0) == allow
    assert ("docker start" in (tmp_path / "trace").read_text()) == allow
    if path == "/srv/neroops-vault/data":
        assert "deny check-owner" in (tmp_path / "trace").read_text()
        result = subprocess.run(["sh", local], env={**env, "MODE": "accounts"}, capture_output=True)
        assert result.returncode != 0
        assert "deny check-accounts" in (tmp_path / "trace").read_text()
    if allow:
        (tmp_path / "vault").mkdir()
        (tmp_path / "vault/active").touch()
        assert subprocess.run(["sh", local], env=env, capture_output=True).returncode != 0


def test_mac_unlock_uses_only_admin_key_stdin_and_disallows_weak_permissions(tmp_path):
    home = tmp_path / ".config/neroops/vps-admin"
    home.mkdir(parents=True)
    (home / "ssh_config").touch()
    ssh = tmp_path / "ssh"
    ssh.write_text(f'#!/bin/sh\necho "$@" > {tmp_path}/args\ncat > {tmp_path}/secret\n')
    ssh.chmod(0o700)
    env = {"HOME": str(tmp_path), "PATH": f"{tmp_path}:/usr/bin:/bin"}
    cmd = [sys.executable, "scripts/vps-vault.py"]
    subprocess.run([*cmd, "generate"], check=True, env=env)
    key = home / "volume.key"
    assert len(key.read_bytes()) == 64 and key.stat().st_mode & 0o077 == 0
    subprocess.run([*cmd, "unlock"], check=True, env=env)
    args = (tmp_path / "args").read_text()
    assert "neroops-admin" in args and "neroops-vault unlock" in args
    assert "BatchMode=yes" not in args and "volume.key" not in args
    assert key.read_bytes() == (tmp_path / "secret").read_bytes()
    key.chmod(0o644)
    assert subprocess.run([*cmd, "unlock"], env=env).returncode != 0


def test_offsite_backup_unit_has_no_private_key_and_runs_without_root():
    unit = (ROOT / "deploy/neroops-backup.service").read_text()
    assert "User=" not in unit and "Group=" not in unit
    assert "ExecStartPre=/usr/local/sbin/neroops-vault check-backup" in unit
    assert "NoNewPrivileges=yes" in unit
    start = [line for line in unit.splitlines() if line.startswith("ExecStart=")]
    assert len(start) == 1
    assert start[0].startswith(
        "ExecStart=/usr/bin/setpriv --reuid 10001 --regid 10001 --clear-groups --no-new-privs "
        "/opt/neroops-backup/.venv/bin/python -I /opt/neroops-backup/backup.py --service "
    )
    assert "--recipient /etc/neroops/recipient.txt" in unit and "--identity" not in unit


@pytest.fixture
def mounted(vault):
    vault.initialize(KEY)
    (vault.MOUNT / "data").mkdir()
    (vault.MOUNT / "scratch").mkdir()
    return vault


def test_recovery_to_an_accounts_only_volume(mounted):
    registry = mounted.MOUNT / "data/accounts.sqlite3"
    with sqlite3.connect(registry) as db:
        db.execute("CREATE TABLE users (id TEXT PRIMARY KEY)")
    with pytest.raises(RuntimeError):
        mounted.check()  # the owner service must never bootstrap a new empty diary
    mounted.check("accounts")
    mounted.check("backup")


def test_owner_requires_an_existing_pet_and_real_table(mounted):
    path = mounted.MOUNT / "data/neroops.sqlite3"
    with sqlite3.connect(path) as db:
        db.execute("CREATE TABLE pets (id TEXT)")
    with pytest.raises(RuntimeError):
        mounted.check()
    with sqlite3.connect(path) as db:
        db.execute("INSERT INTO pets VALUES ('known')")
    mounted.check()
    with pytest.raises(RuntimeError):
        mounted.check("accounts")


@pytest.mark.parametrize("fault", ["bytes", "wrong_table", "link"])
@pytest.mark.parametrize(("name", "mode"), [("neroops", "owner"), ("accounts", "accounts")])
def test_reject_substitution_before_boot_or_backup(mounted, name, mode, fault):
    path = mounted.MOUNT / f"data/{name}.sqlite3"
    if fault == "bytes":
        path.write_bytes(b"fixture")
    elif fault == "wrong_table":
        with sqlite3.connect(path) as db:
            db.execute("CREATE TABLE other (id TEXT)")
    else:
        path.symlink_to(mounted.IMAGE)
    for role in (mode, "backup"):
        with pytest.raises((RuntimeError, sqlite3.DatabaseError)):
            mounted.check(role)


def test_empty_owner_must_not_be_published_during_stage(vault):
    vault.initialize(KEY)
    with sqlite3.connect(vault.OLD / "neroops.sqlite3") as db:
        db.execute("CREATE TABLE pets (id TEXT)")
    with pytest.raises(RuntimeError):
        vault.stage()
    assert not (vault.MOUNT / "data").exists()
    assert not (vault.STATE / "active").exists()


def test_backup_runtime_does_not_traverse_root_only_compose_directory():
    unit = (ROOT / "deploy/neroops-backup.service").read_text()
    assert "WorkingDirectory=/opt/neroops-backup\n" in unit
    assert " /opt/neroops-backup/.venv/bin/python -I /opt/neroops-backup/backup.py" in unit
    assert "/opt/neroops/" not in unit
