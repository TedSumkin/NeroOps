#!/bin/sh
# Use SDK build-tools on PATH. Reject unsigned and debug builds.
set -eu
apk=${1:?Usage: verify_apk.sh path/to/release.apk}
signing=${NEROOPS_SIGNING_PROPERTIES:-"$HOME/.config/neroops/android-signing.properties"}
test -r "$apk"
test -r "$signing"
zipalign -c -P 16 4 "$apk"
certs=$(apksigner verify --verbose --print-certs "$apk")
printf '%s\n' "$certs" | grep -E '^Verifies|Verified using v[23].*: true|certificate SHA-256 digest:'
actual=$(printf '%s\n' "$certs" | awk '/certificate SHA-256 digest:/ {print $NF}' | sort -u)
expected=$(python3 - "$signing" <<'PY'
from hashlib import sha256
from pathlib import Path
from subprocess import check_output
from os import environ
import sys
settings = dict(line.split("=", 1) for line in Path(sys.argv[1]).read_text().splitlines()
                if line.strip() and not line.startswith("#"))
der = check_output(["keytool", "-exportcert", "-keystore", settings["storeFile"],
                    "-alias", settings["keyAlias"], "-storepass:env", "NEROOPS_STORE"],
                   env={**environ, "NEROOPS_STORE": settings["storePassword"]})
print(sha256(der).hexdigest())
PY
)
test "$actual" = "$expected"
manifest=$(aapt dump badging "$apk")
printf '%s\n' "$manifest" | grep -E "^package: name='ru.neroops' |^sdkVersion:|^targetSdkVersion:"
printf '%s\n' "$manifest" | grep -q "^package: name='ru\.neroops' "
if printf '%s\n' "$manifest" | grep -q '^application-debuggable'; then exit 1; fi
for permission in INTERNET ACCESS_NETWORK_STATE; do
    printf '%s\n' "$manifest" | grep -q "name='android.permission.$permission'"
done
if unzip -Z1 "$apk" | grep -Eqi '(stand_ca|stand\.txt|keystore|\.p12$|\.jks$)'; then
    echo "Unexpected development or signing asset in release APK" >&2
    exit 1
fi
python3 - "$apk" <<'PY'
import re
import sys
from subprocess import check_output

apk = sys.argv[1]

def tree(path):
    return check_output(["aapt", "dump", "xmltree", apk, path], text=True)

def require(condition, message):
    if not condition:
        raise SystemExit(message)

manifest = tree("AndroidManifest.xml")
for key in ("allowBackup", "usesCleartextTraffic"):
    require(re.search(rf"android:{key}\([^)]*\)=\(type 0x12\)0x0$", manifest, re.M),
            f"Expected {key}=false in the release manifest")

# Release builds shorten res/ names. Follow the actual references instead
# of guessing paths or inspecting the pre-merge source tree.
resources = check_output(["aapt", "dump", "--values", "resources", apk], text=True)
def policy(name):
    ref = re.search(rf"android:{name}\([^)]*\)=@(0x[\da-f]+)", manifest)
    require(ref, f"Missing {name} reference")
    paths = re.findall(rf'^\s*resource {ref[1]} .*\n\s*\(string\d+\) "([^"]+)"', resources, re.M)
    require(len(paths) == 1, f"Unexpected {name} resource variants")
    return tree(paths[0])

network = policy("networkSecurityConfig")
require(re.findall(r"A: src=(\S+)", network) == ['"system"'], "Unexpected TLS trust source")
require("debug-overrides" not in network and "domain-config" not in network
        and "cleartextTrafficPermitted=(type 0x12)0x0" in network, "Unexpected TLS overrides")
rules = policy("dataExtractionRules")
require("E: cloud-backup " in rules and "E: device-transfer " in rules, "Missing extraction rules")
for section in [policy("fullBackupContent"), *rules.split("E: device-transfer ")]:
    excluded = re.findall(r'E: exclude .*\n\s*A: domain="([^"]+)".*\n\s*A: path="\."', section)
    require(set(excluded) >= {"database", "file", "sharedpref", "root", "external",
        "device_database", "device_file", "device_sharedpref", "device_root"},
        "Missing exclusions in backup or device transfer rules")
print("Release manifest, TLS, backup and device transfer rules verified")
PY
shasum -a 256 "$apk"
