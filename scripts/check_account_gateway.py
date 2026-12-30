"""Smoke-test the opt-in Nginx site over loopback with temporary SMTP and TLS."""

import os
import socket
import ssl
import subprocess
import sys
import tempfile
import time
from contextlib import contextmanager
from email import policy
from email.parser import BytesParser
from pathlib import Path
from queue import Queue
from uuid import uuid4

import httpx
from aiosmtpd.controller import Controller
from android_stand import HOST, ROOT, create_certificates


def port():
    with socket.socket() as listener:
        listener.bind((HOST, 0))
        return listener.getsockname()[1]


class Inbox:
    def __init__(self):
        self.codes = Queue()

    async def handle_DATA(self, server, session, envelope):  # noqa: N802
        message = BytesParser(policy=policy.default).parsebytes(envelope.content)
        self.codes.put(message.get_content().splitlines()[2])
        return "250 Accepted"


@contextmanager
def running(command, **options):
    with subprocess.Popen(command, **options) as process:
        try:
            yield process
        finally:
            process.terminate()
            process.wait(timeout=15)


def check(work):
    create_certificates(work)
    front, upstream, smtp = port(), port(), port()
    origin = f"https://{HOST}:{front}"
    site = (ROOT / "deploy/nginx/neroops-accounts.conf").read_text()
    site = site.replace("listen 8443", f"listen {HOST}:{front}")
    site = site.replace("127.0.0.1:18000", f"{HOST}:{upstream}")
    site = site.replace("/etc/letsencrypt/live/neroops/fullchain.pem", str(work / "tls.pem"))
    site = site.replace("/etc/letsencrypt/live/neroops/privkey.pem", str(work / "tls.key"))
    config = work / "nginx.conf"
    config.write_text(
        "daemon off; pid nginx.pid; error_log logs/error.log warn; events {} http {\n"
        "access_log off; client_body_temp_path scratch/body; proxy_temp_path scratch/proxy;\n"
        "fastcgi_temp_path scratch/fastcgi; scgi_temp_path scratch/scgi;\n"
        "uwsgi_temp_path scratch/uwsgi;\n" + site + "\n}\n"
    )
    inbox = Inbox()
    server = Controller(inbox, hostname=HOST, port=smtp)
    server.start()
    try:
        with running(["nginx", "-p", str(work), "-c", str(config)]):
            for mode in ("owner", "account"):
                env = {
                    "PATH": os.environ["PATH"],
                    "NEROOPS_DATA_DIR": str(work / mode),
                    "NEROOPS_SMTP_HOST": HOST,
                    "NEROOPS_SMTP_PORT": str(smtp),
                }
                if mode == "account":
                    env["NEROOPS_ACCOUNT_ORIGIN"] = origin
                command = [
                    sys.executable,
                    "-m",
                    "uvicorn",
                    "neroops.main:app",
                    "--app-dir",
                    str(ROOT / "backend"),
                    "--host",
                    HOST,
                    "--port",
                    str(upstream),
                    "--no-access-log",
                ]
                tls = ssl.create_default_context(cafile=str(work / "res/raw/stand_ca.pem"))
                with (
                    running(command, env=env, cwd=work) as api,
                    httpx.Client(
                        verify=tls,
                        base_url=origin,
                        trust_env=False,
                        headers={"X-NeroOps-Client": "android"},
                    ) as client,
                ):
                    for _ in range(150):
                        with socket.socket() as conn:
                            if conn.connect_ex((HOST, upstream)) == 0:
                                break
                        if api.poll() is not None:
                            raise RuntimeError("API failed to start")
                        time.sleep(0.1)
                    if mode == "owner":
                        assert client.get("/api/v1/bootstrap").status_code == 403
                        continue
                    assert client.get("/api/v1/bootstrap").status_code == 401
                    auth = "/api/v1/auth/"
                    email = {"email": "integration@example.org"}
                    assert client.post(auth + "register", json=email).status_code == 202
                    credentials = {**email, "password": "local SMTP test only"}
                    proof = {**credentials, "code": inbox.codes.get(timeout=5)}
                    assert client.post(auth + "verify", json=proof).status_code == 204
                    token = client.post(auth + "login", json=credentials).json()["token"]
                    bearer = {"Authorization": "Bearer " + token}
                    path = "/api/v1/bootstrap"
                    first = client.get(path, headers=bearer)
                    assert first.status_code == 200
                    # Exceed Nginx's body buffers to exercise real multipart streaming.
                    entry = str(uuid4())
                    body = {
                        "id": entry,
                        "pet_id": first.json()["pet"]["id"],
                        "type": "note",
                        "occurred_at": "2026-01-01T00:00:00Z",
                        "payload": {},
                    }
                    assert client.post("/api/v1/entries", json=body, headers=bearer).is_success
                    content = b"private test data" * 64000
                    upload = client.post(
                        f"/api/v1/entries/{entry}/attachments",
                        headers=bearer,
                        files={"file": ("sample.png", content, "image/png")},
                    )
                    assert upload.is_success
                    assert client.get(upload.json()["url"], headers=bearer).content == content
                    log = (work / "logs/error.log").read_text()
                    assert "buffered to a temporary file" not in log

                    client.headers.update({"X-NeroOps-Client": "web", "Origin": origin})
                    account = client.post(auth + "login", json=credentials).json()
                    client.headers["X-NeroOps-Account"] = account["id"]
                    assert client.get(path).json()["pet"] == first.json()["pet"]
                    assert client.post(auth + "revoke-all", json={}).status_code == 204
                    assert client.get(path).status_code == 401
                    print("Account gateway checks passed")
    finally:
        server.stop()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as directory:
        check(Path(directory))
