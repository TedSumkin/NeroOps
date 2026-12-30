"""Run an isolated, loopback-only Android integration environment."""

import contextlib
import http.client
import json
import os
import secrets
import shutil
import signal
import ssl
import subprocess
import sys
import time
from base64 import b64encode
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
API_PORT = 18094
HTTPS_PORT = 18443
HOST = "127.0.0.1"


def create_certificates(work: Path) -> None:
    for desc in ("res/raw", "res/xml", "test-assets", "diary", "scratch", "logs"):
        (work / desc).mkdir(parents=True)
    subprocess.run(
        [
            "openssl",
            "req",
            "-x509",
            "-newkey",
            "rsa:2048",
            "-nodes",
            "-days",
            "7",
            "-subj",
            "/CN=NeroOps emulator only",
            "-keyout",
            "ca.key",
            "-addext",
            "basicConstraints=critical,CA:TRUE",
            "-out",
            "res/raw/stand_ca.pem",
        ],
        cwd=work,
        stderr=subprocess.PIPE,
        check=True,
    )
    subprocess.run(
        [
            "openssl",
            "req",
            "-new",
            "-newkey",
            "rsa:2048",
            "-nodes",
            "-subj",
            f"/CN={HOST}",
            "-keyout",
            "tls.key",
            "-out",
            "tls.csr",
        ],
        cwd=work,
        stderr=subprocess.PIPE,
        check=True,
    )
    (work / "ext").write_text(
        f"subjectAltName=IP:{HOST}\nextendedKeyUsage=serverAuth\nbasicConstraints=CA:FALSE\n"
    )
    subprocess.run(
        [
            "openssl",
            "x509",
            "-req",
            "-days",
            "4",
            "-in",
            "tls.csr",
            "-CA",
            "res/raw/stand_ca.pem",
            "-CAkey",
            "ca.key",
            "-CAserial",
            "stand_ca.srl",
            "-CAcreateserial",
            "-extfile",
            "ext",
            "-out",
            "tls.pem",
        ],
        cwd=work,
        check=True,
    )
    shutil.copyfile(work / "res/raw/stand_ca.pem", work / "test-assets/stand_ca.pem")
    (work / "res/xml/network_security.xml").write_text(f"""<network-security-config>
    <base-config cleartextTrafficPermitted="false">
        <trust-anchors><certificates src="system" /></trust-anchors>
    </base-config>
    <domain-config cleartextTrafficPermitted="false">
        <domain includeSubdomains="false">{HOST}</domain>
        <trust-anchors><certificates src="@raw/stand_ca" /></trust-anchors>
    </domain-config>
</network-security-config>""")


def configure_proxy(work: Path, password: str) -> None:
    # Only the instrumentation test receives the short-lived test credential.
    (work / "test-assets/stand.txt").write_text(password)
    hashed = subprocess.run(
        ["openssl", "passwd", "-apr1", "-stdin"],
        input=password,
        text=True,
        capture_output=True,
        check=True,
    ).stdout.strip()
    (work / "htpasswd").write_text(f"tester:{hashed}\n")
    config = (ROOT / "deploy/nginx/neroops.conf").read_text()
    config = config.replace("listen 8443", f"listen {HOST}:{HTTPS_PORT}")
    config = config.replace("/etc/letsencrypt/live/neroops/fullchain.pem", str(work / "tls.pem"))
    config = config.replace("/etc/letsencrypt/live/neroops/privkey.pem", str(work / "tls.key"))
    config = config.replace("/etc/nginx/neroops.htpasswd", str(work / "htpasswd"))
    config = config.replace("127.0.0.1:18000", f"{HOST}:{API_PORT}")
    if "listen 8443" in config or f"listen {HOST}:{HTTPS_PORT} " not in config:
        raise RuntimeError("Unexpected proxy configuration")
    (work / "nginx.conf").write_text(
        "daemon off;\npid nginx.pid;\nerror_log logs/error.log;\nevents {}\nhttp {\n"
        "access_log off;\nclient_body_temp_path scratch/body;\nproxy_temp_path scratch/proxy;\n"
        "fastcgi_temp_path scratch/fastcgi;\nscgi_temp_path scratch/scgi;\n"
        "uwsgi_temp_path scratch/uwsgi;\n" + config + "\n}\n"
    )


class StandStarting(Exception):
    """The proxy is listening, but the isolated API is not accepting requests yet."""


def check_stand(work: Path, password: str) -> None:
    context = ssl.create_default_context(cafile=str(work / "res/raw/stand_ca.pem"))
    basic = b64encode(f"tester:{password}".encode()).decode()
    for path in ("health", "bootstrap", "entries/ids"):
        connection = http.client.HTTPSConnection(HOST, HTTPS_PORT, context=context, timeout=3)
        with contextlib.closing(connection):
            connection.request(
                "GET", f"/api/v1/{path}", headers={"Authorization": f"Basic {basic}"}
            )
            response = connection.getresponse()
            if response.status in {502, 503, 504}:
                raise StandStarting(f"Stand {path} returned {response.status}")
            if response.status != 200:
                raise RuntimeError(f"Stand {path} returned {response.status}")
            data = json.load(response)
        if path == "health" and data.get("status") != "ok":
            raise RuntimeError("Unexpected health response")
        if path == "bootstrap" and not data["capabilities"]["require_if_match"]:
            raise RuntimeError("This server does not enforce version checks")
        if path == "entries/ids" and data != []:
            raise RuntimeError("The test diary must start empty")


def wait_for_stand(work: Path, password: str, processes: list[subprocess.Popen]) -> None:
    deadline = time.monotonic() + 35
    while True:
        if any(p.poll() is not None for p in processes):
            raise RuntimeError("The test stand stopped during initialization")
        try:
            check_stand(work, password)
        except (StandStarting, ConnectionError, TimeoutError) as error:
            if time.monotonic() >= deadline:
                raise RuntimeError("The test endpoint did not start") from error
            time.sleep(0.25)
            continue
        if any(p.poll() is not None for p in processes):
            raise RuntimeError("The test stand stopped during initialization")
        if not (work / "diary/neroops.sqlite3").is_file():
            raise RuntimeError("Missing isolated test diary")
        return


def main() -> None:
    os.umask(0o077)
    work = Path(os.environ["NEROOPS_STAND_DIR"]).resolve()
    # Refuse an existing volume, including the working diary, even if it looks empty.
    work.mkdir(mode=0o700, parents=True, exist_ok=False)
    password = secrets.token_urlsafe(24)
    processes: list[subprocess.Popen] = []
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    try:
        create_certificates(work)
        configure_proxy(work, password)
        server_env = {
            **os.environ,
            "NEROOPS_DATA_DIR": str(work / "diary"),
            "NEROOPS_REQUIRE_IF_MATCH": "true",
            "NEROOPS_TIMEZONE": "Europe/Moscow",
            "NEROOPS_CORS_ORIGINS": "",
            "TMPDIR": str(work / "scratch"),
        }
        processes.append(
            subprocess.Popen(
                [
                    sys.executable,
                    "-m",
                    "uvicorn",
                    "neroops.main:app",
                    "--app-dir",
                    str(ROOT / "backend"),
                    "--host",
                    HOST,
                    "--port",
                    str(API_PORT),
                    "--no-access-log",
                ],
                env=server_env,
                cwd=ROOT,
            )
        )
        processes.append(
            subprocess.Popen(["nginx", "-p", str(work), "-c", str(work / "nginx.conf")])
        )
        wait_for_stand(work, password, processes)
        (work / "ready").touch(mode=0o600)
        print(
            f"Ready: https://{HOST}:{HTTPS_PORT} • isolated empty diary • PID {os.getpid()}",
            flush=True,
        )
        while all(p.poll() is None for p in processes):
            time.sleep(1)
    finally:
        for process in reversed(processes):
            if process.poll() is None:
                process.terminate()
                with contextlib.suppress(subprocess.TimeoutExpired):
                    process.wait(timeout=5)
                if process.poll() is None:
                    process.kill()
                    process.wait()
        shutil.rmtree(work)


if __name__ == "__main__":
    main()
