#!/usr/bin/env bash
#
# Run the Linux key store's integration test (`SecretServiceIntegrationTest`, `:control-shared-proxy`)
# against a REAL freedesktop Secret Service, and report what actually ran.
#
# ⚠⚠ Why a script. Run through plain Gradle on a machine with no Secret Service, every test in that
# class is skipped and the build is green. Run a second time anywhere, the task is UP-TO-DATE and
# nothing runs at all. Both read as success. This script forces the task to run and then reads the
# JUnit XML: it fails unless tests were executed, and it names each one that was skipped.
#
# Usage:
#   scripts/secret-service-test.sh            # this desktop session's own keyring (GNOME Keyring, KWallet)
#   scripts/secret-service-test.sh --private  # a throwaway session bus and gnome-keyring-daemon
#
# Without a flag the test adds, reads and removes items of its own (label "Tenshu Control integration
# test (safe to delete)") in the default keyring of the session it is run from. It never locks that
# keyring, and it is skipped by name if the keyring is locked: unlock it first.
#
# `--private` needs `dbus-run-session` and `gnome-keyring-daemon` (Ubuntu: `apt install dbus
# gnome-keyring`). It starts both in a temporary directory, so nothing touches the user's keyring, and
# then also runs the one test that LOCKS the keyring. ⚠ That test proves the refusal only where no
# password prompt can show (no display): on a desktop the daemon asks for the throwaway password
# ("throwaway") and the store waits for the answer.
set -euo pipefail

cd "$(dirname "$0")/.."

TEST_CLASS='app.tenshu.control.data.SecretServiceIntegrationTest'
RESULTS='apps/control/control-shared-proxy/build/test-results/desktopTest'
XML="$RESULTS/TEST-$TEST_CLASS.xml"

# Prints "tests skipped failed" for the class and names each skipped test; non-zero when nothing ran.
report() {
    local label="$1" min_executed="$2"
    if [ ! -f "$XML" ]; then
        echo "✗ $label: no result file at $XML: the test task did not run" >&2
        return 1
    fi
    python3 - "$XML" "$label" "$min_executed" <<'PY'
import re, sys
xml, label, minimum = open(sys.argv[1], errors="replace").read(), sys.argv[2], int(sys.argv[3])
head = re.search(r'<testsuite [^>]*tests="(\d+)" skipped="(\d+)" failures="(\d+)" errors="(\d+)"', xml)
tests, skipped, failures, errors = map(int, head.groups())
executed = tests - skipped
print(f"{label}: {executed} executed, {skipped} skipped, {failures + errors} failed (of {tests})")
for case in re.finditer(r'<testcase name="([^"]+)"[^>]*>\s*<skipped', xml):
    print(f"  skipped: {case.group(1)}")
if failures or errors:
    sys.exit(1)
if executed < minimum:
    print(f"✗ {label}: expected at least {minimum} executed tests. A skipped test checked nothing.", file=sys.stderr)
    sys.exit(1)
PY
}

run_tests() {
    rm -f "$XML"
    # --rerun: the task's inputs do not include the session bus, so without it a second run is UP-TO-DATE.
    ./gradlew :control-shared-proxy:desktopTest --rerun --tests "$@" --console=plain -q
}

if [ "${1:-}" = "--private-inner" ]; then
    # Inside the throwaway session bus. The daemon detaches and holds org.freedesktop.secrets,
    # unlocked with a password nobody needs to keep.
    printf 'throwaway' | gnome-keyring-daemon --unlock --components=secrets >/dev/null
    run_tests "$TEST_CLASS"
    report "private keyring" 4
    # Its own pass, last: once locked, nothing here can unlock the keyring again.
    TENSHU_SECRET_SERVICE_TEST_MAY_LOCK="$DBUS_SESSION_BUS_ADDRESS" run_tests "$TEST_CLASS.aLockedRealKeyringGivesNoKey_andKeepsTheOneItHolds"
    report "private keyring, locked" 1
    exit 0
fi

if [ "${1:-}" = "--private" ]; then
    for tool in dbus-run-session gnome-keyring-daemon; do
        command -v "$tool" >/dev/null || { echo "✗ --private needs $tool (apt install dbus gnome-keyring)" >&2; exit 1; }
    done
    # Short paths: the daemon's control socket must fit in a 108-byte socket address.
    scratch="$(mktemp -d /tmp/tenshu-keyring.XXXXXX)"
    trap 'rm -rf "$scratch"' EXIT
    mkdir -p "$scratch/run" "$scratch/data"
    chmod 700 "$scratch/run"
    # ⚠ HOME is left alone so Gradle keeps its own home; the keyring files go where XDG_DATA_HOME says.
    XDG_RUNTIME_DIR="$scratch/run" XDG_DATA_HOME="$scratch/data" \
        dbus-run-session -- "$0" --private-inner
    exit 0
fi

if [ -z "${DBUS_SESSION_BUS_ADDRESS:-}" ] && [ ! -S "${XDG_RUNTIME_DIR:-/nonexistent}/bus" ]; then
    echo "✗ no session bus here (DBUS_SESSION_BUS_ADDRESS is unset and there is no \$XDG_RUNTIME_DIR/bus)." >&2
    echo "  Run this from a terminal inside the desktop session, or use --private." >&2
    exit 1
fi
run_tests "$TEST_CLASS"
# The locking test stays skipped here by design; the other four must run.
report "this session's keyring" 4
