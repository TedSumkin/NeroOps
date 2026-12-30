"""Check request privacy across all endpoints, including large uploads and exports."""

import json
import re
from pathlib import Path

import pytest

CONFIG = Path("deploy/nginx/neroops.conf")


@pytest.mark.parametrize(
    ("directive", "expected"),
    [
        ("proxy_http_version", "1.1"),
        ("proxy_request_buffering", "off"),
        ("proxy_buffering", "off"),
        ("proxy_max_temp_file_size", "0"),
        ("access_log", "off"),
    ],
)
def test_private_gateway_has_no_disk_buffers_or_access_log(directive, expected):
    config = CONFIG.read_text().split("server {", 1)[1]
    pattern = rf"(?m)^\s*{directive}\s+([^;]+);"
    assert re.findall(pattern, config.split("location ", 1)[0]) == [expected]
    # A location may override its parent. Inspect any such override as well.
    assert set(re.findall(pattern, config)) == {expected}


def test_api_container_omits_user_paths_from_docker_logs():
    command = json.loads(Path("Dockerfile").read_text().split("CMD ")[-1])
    assert "--no-access-log" in command
