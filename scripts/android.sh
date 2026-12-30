#!/bin/sh
# Android release and integration commands for NeroOps. No production endpoints.
set -eu
cd "$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)"

# A private, self-contained toolchain is optional. Standard Android Studio
# installations can use JAVA_HOME and ANDROID_HOME instead.
tools=${NEROOPS_TOOLS:-"$HOME/.local/share/neroops-android"}
if [ -d "$tools/sdk" ] && [ -z "${ANDROID_HOME:-}" ]; then
    export ANDROID_HOME="$tools/sdk"
    export JAVA_HOME="${JAVA_HOME:-$tools/jdk/Contents/Home}"
    export ANDROID_USER_HOME="${ANDROID_USER_HOME:-$tools/android-user}"
    export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$ANDROID_USER_HOME/avd}"
    export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$tools/gradle-home}"
fi
if [ -n "${JAVA_HOME:-}" ]; then PATH="$JAVA_HOME/bin:$PATH"; fi
if [ -n "${ANDROID_HOME:-}" ]; then
    PATH="$ANDROID_HOME/build-tools/37.0.0:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
fi
export PATH
unset NEROOPS_STAND_DIR

android_gradle() {
    (cd android && ./gradlew --console=plain "$@")
}

build_owner_apk() {
    signing=${NEROOPS_SIGNING_PROPERTIES:-"$HOME/.config/neroops/android-signing.properties"}
    if [ ! -r "$signing" ]; then
        echo "Missing local signing configuration. See docs/ANDROID.md" >&2
        exit 1
    fi
    android_gradle -PtestedVariant=release testReleaseUnitTest lintRelease assembleRelease "$@"
    release=android/app/build/outputs/apk/release/app-release.apk
    scripts/verify_apk.sh "$release"
    version=$(aapt dump badging "$release" | sed -n "s/^package: .*versionName='\([^']*\)'.*/\1/p")
    case "$version" in
        ''|*[!A-Za-z0-9._-]*) echo "Invalid version name" >&2; exit 1 ;;
    esac
    out=android/artifacts
    name="NeroOps-$version.apk"
    mkdir -p "$out"
    cp "$release" "$out/$name"
    (
        cd "$out"
        shasum -a 256 "$name" > "$name.sha256"
        shasum -a 256 -c "$name.sha256"
        apksigner verify --print-certs "$name" |
            awk '/certificate SHA-256 digest:/ {print $NF}' > "$name.cert.sha256"
        test -s "$name.cert.sha256"
    )
    echo "$out/$name"
}

stop_test_diary() {
    if [ "${reversed:-}" = yes ]; then adb -s "$ANDROID_SERIAL" reverse --remove tcp:18443 || :; fi
    if [ -n "${server_pid:-}" ]; then
        kill -TERM "$server_pid" 2>/dev/null || :
        wait "$server_pid" || :
    fi
    rmdir "$test_dir" 2>/dev/null || :
}

test_emulator() {
    : "${ANDROID_SERIAL:?Set ANDROID_SERIAL to the serial of a dedicated test emulator}"
    case "$ANDROID_SERIAL" in
        emulator-[0-9]*) ;;
        *) echo "Select an Android emulator, not a phone." >&2; exit 1 ;;
    esac
    test "$(adb -s "$ANDROID_SERIAL" shell getprop sys.boot_completed | tr -d '\r')" = 1
    test "$(adb -s "$ANDROID_SERIAL" shell getprop ro.kernel.qemu | tr -d '\r')" = 1
    (cd frontend && npm run build)
    test_dir=$(mktemp -d /tmp/neroops-apk.XXXXXXXX)
    export NEROOPS_STAND_DIR="$test_dir/stand"
    trap stop_test_diary EXIT
    trap 'exit 130' INT TERM
    .venv/bin/python scripts/android_stand.py &
    server_pid=$!
    attempt=0
    until [ -f "$NEROOPS_STAND_DIR/ready" ]; do
        kill -0 "$server_pid" || exit 1
        attempt=$((attempt + 1))
        if [ "$attempt" -gt 60 ]; then echo "HTTPS test diary did not start" >&2; exit 1; fi
        sleep 1
    done
    adb -s "$ANDROID_SERIAL" reverse --no-rebind tcp:18443 tcp:18443
    reversed=yes
    android_gradle assembleDebug assembleDebugAndroidTest
    adb -s "$ANDROID_SERIAL" install -r android/app/build/outputs/apk/debug/app-debug.apk
    adb -s "$ANDROID_SERIAL" install -r android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
    result=$(adb -s "$ANDROID_SERIAL" shell am instrument -w -r \
        ru.neroops.debug.test/androidx.test.runner.AndroidJUnitRunner)
    if ! printf '%s\n' "$result" | grep '^OK (' ||
        printf '%s\n' "$result" | grep -q 'INSTRUMENTATION_STATUS_CODE: -3'; then
        # Never print test credentials, even if a Compose assertion dumped the login form.
        printf '%s\n' "$result" | .venv/bin/python -c '
import os, sys
from pathlib import Path
password = (Path(os.environ["NEROOPS_STAND_DIR"]) / "test-assets/stand.txt").read_text()
print(sys.stdin.read().replace(password, "***")[-4000:], file=sys.stderr)
'
        exit 1
    fi
    node frontend/integration/android.mjs all
}

case "${1:-check}" in
    check) android_gradle testDebugUnitTest lintDebug assembleDebug ;;
    release) shift; build_owner_apk "$@" ;;
    integration) test_emulator ;;
    *) echo "Usage: $0 {check|release|integration}" >&2; exit 2 ;;
esac
