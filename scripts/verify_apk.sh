#!/bin/sh
# Use SDK build-tools on PATH. Reject unsigned and debug builds.
set -eu
apk=${1:?Usage: verify_apk.sh path/to/release.apk}
signing=${NEROOPS_SIGNING_PROPERTIES:-"$HOME/.config/neroops/android-signing.properties"}
test -r "$apk" && test -r "$signing"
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
shasum -a 256 "$apk"
