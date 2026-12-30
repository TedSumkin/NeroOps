"""Probe the HTTPS stand while its isolated backend is still starting."""

import io
import json
import ssl
from importlib.util import module_from_spec, spec_from_file_location
from pathlib import Path
from unittest.mock import Mock

import pytest

spec = spec_from_file_location(
    "android_stand", Path(__file__).parents[1] / "scripts/android_stand.py"
)
stand = module_from_spec(spec)
spec.loader.exec_module(stand)


@pytest.fixture
def probe(tmp_path, monkeypatch):
    paths = []
    process = Mock()
    process.poll.return_value = None
    (tmp_path / "diary").mkdir()
    (tmp_path / "diary/neroops.sqlite3").touch()
    monkeypatch.setattr(stand.ssl, "create_default_context", Mock())
    monkeypatch.setattr(stand.time, "sleep", Mock())

    def attempt(*responses):
        replies = iter(responses)

        class Connection:
            def __init__(self, *args, **kwargs):
                self.closed = False

            def request(self, method, path, headers):
                assert method == "GET"
                assert headers["Authorization"].startswith("Basic ")
                paths.append(path)

            def getresponse(self):
                response = next(replies)
                if isinstance(response, Exception):
                    raise response
                status, data = response if isinstance(response, tuple) else (response, {})
                stream = io.BytesIO(json.dumps(data).encode())
                stream.status = status
                return stream

            def close(self):
                self.closed = True

        monkeypatch.setattr(stand.http.client, "HTTPSConnection", Connection)
        stand.wait_for_stand(tmp_path, "synthetic", [process])

    return attempt, paths, process


OK = (200, {"status": "ok"})
BOOTSTRAP = (200, {"capabilities": {"require_if_match": True}})


def test_waits_for_health_then_checks_version_and_empty_diary(probe):
    attempt, paths, _ = probe
    attempt(ConnectionRefusedError(), 502, 503, 504, TimeoutError(), OK, BOOTSTRAP, (200, []))
    assert paths == ["/api/v1/health"] * 6 + ["/api/v1/bootstrap", "/api/v1/entries/ids"]


@pytest.mark.parametrize(
    "responses",
    [
        (401,),
        (403,),
        (500,),
        ((200, {"status": "failed"}),),
        (OK, 403),
        (OK, (200, {"capabilities": {"require_if_match": False}})),
        (OK, BOOTSTRAP, (200, ["existing"])),
    ],
)
def test_does_not_retry_invalid_access_or_unsafe_stand(probe, responses):
    attempt, paths, _ = probe
    with pytest.raises(RuntimeError):
        attempt(*responses)
    assert len(paths) == len(responses)


def test_does_not_retry_certificate_errors(probe):
    attempt, _, _ = probe
    with pytest.raises(ssl.SSLCertVerificationError):
        attempt(ssl.SSLCertVerificationError())


def test_aborts_retries_if_a_process_exits(probe):
    attempt, paths, process = probe
    process.poll.side_effect = [None, 1]
    with pytest.raises(RuntimeError, match="stopped"):
        attempt(502)
    assert paths == ["/api/v1/health"]
