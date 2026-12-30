#!/usr/bin/env python3
"""Perform a limited set of vault operations using the Mac administrator profile."""

import argparse
import os
import secrets
import stat
import subprocess
from pathlib import Path

ADMIN = Path.home() / ".config/neroops/vps-admin"
KEY = ADMIN / "volume.key"
NEXT = ADMIN / "volume.next.key"


def read(path):
    info = path.lstat()
    if (
        not stat.S_ISREG(info.st_mode)
        or info.st_uid != os.getuid()
        or info.st_mode & 0o077
        or info.st_size != 64
    ):
        raise SystemExit("Expected a private 64-byte key owned by this user")
    return path.read_bytes()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["generate", "init", "unlock", "rotate", "generate-next"])
    action = parser.parse_args().action
    os.umask(0o077)
    if action in ("generate", "generate-next"):
        path = KEY if action == "generate" else NEXT
        with path.open("xb") as out:
            out.write(secrets.token_bytes(64))
            out.flush()
            os.fsync(out.fileno())
        print("Save a protected recovery copy of", path)
        return
    secret = read(KEY)
    command = f"/usr/local/sbin/neroops-vault {action}"
    if action == "unlock":
        command += " && systemctl start neroops-vault.service"
    if action == "rotate":
        secret += read(NEXT)
    subprocess.run(
        [
            "ssh",
            "-T",
            "-F",
            ADMIN / "ssh_config",
            "-o",
            "StrictHostKeyChecking=yes",
            "-o",
            "ControlPath=none",
            "-o",
            "PreferredAuthentications=publickey",
            "neroops-admin",
            command,
        ],
        input=secret,
        check=True,
    )
    if action == "rotate":
        NEXT.replace(KEY)
        print("New volume key active. Refresh the protected recovery copy.")


if __name__ == "__main__":
    main()
