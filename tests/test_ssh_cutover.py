"""Exercise SSH cutover locally. Use isolated sshd -T, without networking or systemd."""

import json
import os
import shutil
import subprocess
from importlib.machinery import SourceFileLoader
from importlib.util import module_from_spec, spec_from_loader
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
PUBLIC = "ssh-ed25519 AAAA-test-key"
LOGIN = "192.0.2.17 45678 192.0.2.28 22"
POLICY = """\
authenticationmethods publickey
pubkeyauthentication yes
passwordauthentication no
kbdinteractiveauthentication no
permitrootlogin without-password
permitemptypasswords no
exposeauthinfo yes
"""


class Sandbox:
    def __init__(self, root):
        self.config = root / "sshd_config"
        self.config.write_text(
            "Include /etc/ssh/sshd_config.d/*.conf\nPasswordAuthentication yes\n"
        )
        self.parts = root / "sshd_config.d"
        self.parts.mkdir()
        self.cloud = self.parts / "50-cloud-init.conf"
        self.cloud.write_text("PasswordAuthentication yes\n")
        self.active = self.parts / "00-neroops.conf"
        self.state = root / "run"
        self.auth = root / "auth"
        self.now = 1_800_000_000_000_000_000
        self.keys = root / "authorized_keys"
        self.keys.write_text(
            f'restrict,command="/sbin/neroops-control" ssh-ed25519 OLD\n{PUBLIC}\n'
        )
        self.commands = []
        self.policy = POLICY
        self.broken = ""
        loader = SourceFileLoader("cutover", str(ROOT / "deploy/neroops-ssh"))
        self.script = module_from_spec(spec_from_loader("cutover", loader))
        loader.exec_module(self.script)
        self.script.CONFIG = self.config
        self.script.STATE = self.state
        self.script.KEYS = self.keys
        self.script.run = self.run
        self.script.time_ns = lambda: self.now

    def run(self, *args):
        command = " ".join(args)
        self.commands.append(command)
        if self.broken and command.startswith(self.broken):
            self.broken = ""
            raise subprocess.CalledProcessError(1, args)
        if command == "systemctl reload ssh.service":
            self.now += 1_000_000_000
        if command.startswith("sshd -T"):
            if "-C" in args:
                return self.policy
            return POLICY
        return ""

    def execute(self, action):
        self.script.execute(action, PUBLIC)


@pytest.fixture
def vps(tmp_path, monkeypatch):
    monkeypatch.setenv("SSH_CONNECTION", LOGIN)
    monkeypatch.delenv("SSH_USER_AUTH", raising=False)
    return Sandbox(tmp_path)


def new_login(vps, monkeypatch):
    vps.now += 1_000_000_000
    vps.auth.write_text(f"publickey {PUBLIC}\n")
    os.utime(vps.auth, ns=(vps.now, vps.now))
    transaction = json.loads((vps.state / "pending").read_text())["id"]
    monkeypatch.setenv("NEROOPS_SSH_TX", transaction)
    monkeypatch.setenv("SSH_CONNECTION", LOGIN.replace("45678", "45679"))
    monkeypatch.setenv("SSH_USER_AUTH", str(vps.auth))


def test_temporary_policy_with_independent_timer_before_reload(vps):
    vps.execute("apply")
    timer = next(command for command in vps.commands if command.startswith("systemd-run "))
    assert "--on-active=5min" in timer and "neroops-ssh rollback" in timer
    assert vps.commands.index(timer) < vps.commands.index("systemctl reload ssh.service")
    assert "sshd -t" in vps.commands
    assert "sshd -T" in vps.commands
    assert any("sshd -T -C user=root,addr=192.0.2.17," in cmd for cmd in vps.commands)
    assert "Include " in vps.active.read_text() and str(vps.state) in vps.active.read_text()
    policy = (vps.state / "policy.conf").read_text()
    for line in (
        "PasswordAuthentication no",
        "KbdInteractiveAuthentication no",
        "AuthenticationMethods publickey",
        "PubkeyAuthentication yes",
        "PermitRootLogin prohibit-password",
        "ExposeAuthInfo yes",
    ):
        assert line in policy.splitlines()
    assert not any(cmd.startswith("systemctl stop ") for cmd in vps.commands)
    assert vps.cloud.read_text() == "PasswordAuthentication yes\n"


def test_fresh_login_with_same_key_commits_and_ignores_late_rollback(vps, monkeypatch):
    vps.execute("apply")
    new_login(vps, monkeypatch)
    vps.execute("confirm")
    assert "AuthenticationMethods publickey" in vps.active.read_text()
    assert "Include" not in vps.active.read_text()
    assert "ExposeAuthInfo" not in vps.active.read_text()
    assert "NEROOPS_SSH_TX" not in vps.active.read_text()
    assert vps.commands.count("systemctl reload ssh.service") == 2
    assert vps.commands[-1].startswith("systemctl stop neroops-ssh-rollback")
    vps.execute("rollback")
    assert "AuthenticationMethods publickey" in vps.active.read_text()


@pytest.mark.parametrize("error", ["old_connection", "password", "other_key", "missing_auth"])
def test_no_commit_without_separate_public_key_login(vps, monkeypatch, error):
    vps.execute("apply")
    new_login(vps, monkeypatch)
    if error == "old_connection":
        monkeypatch.setenv("SSH_CONNECTION", LOGIN)
    if error == "password":
        vps.auth.write_text("password\n")
    if error == "other_key":
        vps.auth.write_text("publickey ssh-ed25519 AAAA-other\n")
    if error in ("password", "other_key"):
        os.utime(vps.auth, ns=(vps.now, vps.now))
    if error == "missing_auth":
        monkeypatch.delenv("SSH_USER_AUTH")
    with pytest.raises(RuntimeError):
        vps.execute("confirm")
    assert not any(cmd.startswith("systemctl stop ") for cmd in vps.commands)
    monkeypatch.delenv("SSH_CONNECTION")
    vps.execute("rollback")
    assert not vps.active.exists()
    assert vps.commands.count("systemctl reload ssh.service") == 2


@pytest.mark.parametrize(
    "failure",
    [
        "systemd-run",
        "systemctl is-active --quiet neroops-ssh",
        "sshd -T",
        "systemctl reload ssh.service",
    ],
)
def test_failed_apply_restores_files(vps, failure):
    vps.broken = failure
    with pytest.raises(subprocess.CalledProcessError):
        vps.execute("apply")
    assert not vps.active.exists()
    assert vps.cloud.read_text() == "PasswordAuthentication yes\n"
    if failure.startswith("system"):
        assert vps.commands.count("systemctl reload ssh.service") == (
            2 if "reload" in failure else 0
        )


@pytest.mark.parametrize(
    "line",
    [
        "mATch User guest",
        "Include /some/other/config",
        "include=/elsewhere/*",
        " Match Address 198.51.100.0/24",
    ],
)
def test_unchecked_match_or_nested_include_prevents_change(vps, line):
    vps.cloud.write_text(f"{line}\nPasswordAuthentication yes\n")
    with pytest.raises(RuntimeError):
        vps.execute("apply")
    assert not vps.active.exists()
    assert not any(cmd.startswith("systemd-run") for cmd in vps.commands)


def test_existing_dropin_not_replaced(vps):
    vps.active.write_text("# existing settings\n")
    with pytest.raises(RuntimeError):
        vps.execute("apply")
    assert vps.active.read_text() == "# existing settings\n"


def test_effective_password_override_rejected(vps):
    vps.policy = POLICY.replace("passwordauthentication no", "passwordauthentication yes")
    with pytest.raises(RuntimeError):
        vps.execute("apply")
    assert not vps.active.exists()


def test_failed_commit_reload_restores_previous_access(vps, monkeypatch):
    vps.execute("apply")
    new_login(vps, monkeypatch)
    vps.broken = "systemctl reload ssh.service"
    with pytest.raises(subprocess.CalledProcessError):
        vps.execute("confirm")
    assert not vps.active.exists()
    assert vps.commands.count("systemctl reload ssh.service") == 3


@pytest.mark.parametrize("action", ["apply", "confirm"])
def test_client_uses_new_connections_and_a_single_pinned_key(tmp_path, action):
    ssh = tmp_path / "ssh"
    ssh.write_text('#!/bin/sh\nprintf "%s\\n" "$@"\ncat\n')
    ssh.chmod(0o700)
    identity = tmp_path / "test"
    identity.write_text("fake")
    identity.with_suffix(".pub").write_text(f"{PUBLIC} test\n")
    known = tmp_path / "known_hosts"
    known.write_text("fake")
    result = subprocess.run(
        [ROOT / "scripts/vps-ssh.sh", "192.0.2.28", identity, known, action],
        env={"PATH": f"{tmp_path}:{os.environ['PATH']}"},
        text=True,
        capture_output=True,
        check=True,
    )
    args = result.stdout.splitlines()
    assert args[:2] == ["-F", "/dev/null"]
    assert args[args.index("-i") + 1] == str(identity)
    assert f"UserKnownHostsFile={known}" in args
    for setting in (
        "ControlPath=none",
        "IdentitiesOnly=yes",
        "PasswordAuthentication=no",
        "PreferredAuthentications=publickey",
        "StrictHostKeyChecking=yes",
        "BatchMode=yes",
        "GlobalKnownHostsFile=/dev/null",
    ):
        assert setting in args
    assert args[-3:] == [
        "root@192.0.2.28",
        f"/usr/local/sbin/neroops-ssh {action}",
        f"{PUBLIC} test",
    ]


@pytest.mark.parametrize("keys", ["", f'restrict,command="status" {PUBLIC}\n'])
def test_requires_distinct_unrestricted_admin_key(vps, keys):
    vps.keys.write_text(keys)
    with pytest.raises(RuntimeError):
        vps.execute("apply")
    assert not vps.active.exists()
    assert vps.keys.read_text() == keys


def test_stale_timer_cannot_roll_back_another_attempt(vps):
    vps.execute("apply")
    timer = next(command for command in vps.commands if command.startswith("systemd-run "))
    vps.execute("rollback")
    vps.execute("apply")
    vps.script.execute("rollback", "", timer.split()[-1])
    assert vps.active.exists()
    assert vps.keys.read_text().startswith("restrict,command=")


def test_missing_main_include(vps):
    vps.config.write_text("# Include /etc/ssh/sshd_config.d/*.conf\n")
    with pytest.raises(RuntimeError):
        vps.execute("apply")
    assert not vps.active.exists()
    assert not any(cmd.startswith("systemd-run") for cmd in vps.commands)


def test_stock_ubuntu_config_with_x11_and_cloud_init(vps):
    vps.config.write_text(vps.config.read_text() + "X11Forwarding yes\n")
    vps.execute("apply")
    assert vps.active.exists()


def test_recheck_global_policy_on_confirmation(vps, monkeypatch):
    vps.execute("apply")
    new_login(vps, monkeypatch)
    vps.cloud.write_text("Match User guest\nPasswordAuthentication yes\n")
    with pytest.raises(RuntimeError):
        vps.execute("confirm")
    assert "Include " in vps.active.read_text()
    assert not any(cmd.startswith("systemctl stop ") for cmd in vps.commands)


@pytest.mark.skipif(not (shutil.which("sshd") and shutil.which("ssh-keygen")), reason="No sshd")
def test_openssh_parses_temporary_policy_and_boot_fallback(vps, tmp_path):
    """Use a throwaway host key and -T only. Never listen on a socket."""
    host = tmp_path / "test-host"
    subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", host], check=True)
    vps.execute("apply")
    test_config = tmp_path / "test_config"
    test_config.write_text(
        f'HostKey "{host}"\nInclude "{vps.parts}/*.conf"\n'
        "PermitRootLogin yes\nKbdInteractiveAuthentication no\n"
    )

    def effective():
        return subprocess.run(
            [shutil.which("sshd"), "-f", test_config, "-T"],
            text=True,
            capture_output=True,
            check=True,
        ).stdout.splitlines()

    try:
        try:
            before = effective()
        except subprocess.CalledProcessError as exc:
            if "Missing privilege separation directory" in exc.stderr:
                pytest.skip(exc.stderr)
            raise
        assert "authenticationmethods publickey" in before
        assert "passwordauthentication no" in before
        assert "exposeauthinfo yes" in before
        tx = json.loads((vps.state / "pending").read_text())["id"]
        assert f"setenv NEROOPS_SSH_TX={tx}" in before
        vps.state.rename(tmp_path / "previous-boot")
        assert "passwordauthentication yes" in effective()
    finally:
        host.unlink()


def test_login_from_rolled_back_attempt_cannot_confirm_next_cutover(vps, monkeypatch):
    vps.execute("apply")
    new_login(vps, monkeypatch)
    vps.execute("rollback")
    with monkeypatch.context() as other:
        other.setenv("SSH_CONNECTION", LOGIN.replace("45678", "45680"))
        other.delenv("SSH_USER_AUTH")
        other.delenv("NEROOPS_SSH_TX")
        vps.execute("apply")
    with pytest.raises(RuntimeError):
        vps.execute("confirm")
    assert "Include " in vps.active.read_text()
    assert not any(cmd.startswith("systemctl stop ") for cmd in vps.commands)
    vps.execute("rollback")
    assert not vps.active.exists()


@pytest.mark.parametrize("error", ["before", "equal", "future", "no_reload", "wrong_tx"])
def test_require_proof_of_login_after_current_reload(vps, monkeypatch, error):
    vps.execute("apply")
    reloaded = vps.now
    new_login(vps, monkeypatch)
    if error == "no_reload":
        pending = vps.state / "pending"
        state = json.loads(pending.read_text())
        state.pop("reloaded_ns", None)
        pending.write_text(json.dumps(state))
    elif error == "wrong_tx":
        monkeypatch.setenv("NEROOPS_SSH_TX", "old")
    else:
        stamp = {"before": reloaded - 1, "equal": reloaded, "future": vps.now + 1}[error]
        os.utime(vps.auth, ns=(stamp, stamp))
    with pytest.raises(RuntimeError):
        vps.execute("confirm")
    assert not any(cmd.startswith("systemctl stop ") for cmd in vps.commands)
    vps.execute("rollback")
    assert not vps.active.exists()
