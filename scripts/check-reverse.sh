#!/usr/bin/env bash
# Checks that every USB-connected phone can reach the local racemaster server on its own
# 127.0.0.1:PORT, and re-instates the `adb reverse` mapping on any that can't.
#
# `adb reverse` mappings live in the adb server's transport for that connection, so they vanish
# whenever a phone is unplugged and re-plugged (or reboots, or `adb kill-server` runs). The app
# then can't reach the server until the mapping is put back.
#
# Usage:
#   scripts/check-reverse.sh              # check every connected phone, fix any that are broken
#   scripts/check-reverse.sh --check      # report only, change nothing
#
# Per phone it does two things, because the mapping existing is necessary but not sufficient:
#   1. looks for tcp:PORT in `adb reverse --list`; re-adds it if missing;
#   2. probes http://127.0.0.1:PORT/api/ping *from the phone* (toybox nc) to prove the whole
#      path works end to end, and says so if it doesn't.
# It never starts the server — if the PC side is down it says so and points at
# scripts/dev-server.sh (which also does the per-phone reverse, but also starts the server and
# creates the test account).
#
# Names: output uses the app's device names if you give a serial:name map, e.g. in your shell
# profile:  export RACEMASTER_PHONE_NAMES="42002c2ed2ecc51d:mighty-bunting ..."
# Otherwise the adb serial is shown.
#
# Exit status: 0 if every phone ends up reachable, 1 if any is not (or the server is down),
# 2 if there are no phones / no adb.
set -uo pipefail

PORT="${RACEMASTER_PORT:-3000}"
ADB_TIMEOUT="${ADB_TIMEOUT:-10}"
PHONE_NAMES="${RACEMASTER_PHONE_NAMES:-}"

CHECK_ONLY=0
case "${1:-}" in
    "") ;;
    --check) CHECK_ONLY=1 ;;
    -h|--help) sed -n '2,/^set /p' "$0" | sed '$d' | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "Usage: $0 [--check]" >&2; exit 2 ;;
esac

if ! command -v adb >/dev/null 2>&1; then
    for candidate in "$HOME/Android/Sdk/platform-tools" "${ANDROID_HOME:-}/platform-tools" "${ANDROID_SDK_ROOT:-}/platform-tools"; do
        if [ -n "$candidate" ] && [ -x "$candidate/adb" ]; then
            export PATH="$candidate:$PATH"
            break
        fi
    done
fi
command -v adb >/dev/null 2>&1 || { echo "adb not found on PATH." >&2; exit 2; }

label() {
    local entry
    for entry in $PHONE_NAMES; do
        if [ "${entry%%:*}" = "$1" ]; then
            echo "${entry#*:}"
            return
        fi
    done
    echo "$1"
}

# NB: every adb call inside the device loop below needs </dev/null — `adb shell` reads stdin,
# which in that loop is the device list, so without it the first phone swallows the rest.

# The sleep matters: when printf ends, nc half-closes its input, and the adb reverse tunnel
# drops the reply on a half-close — so a bare `printf | nc` intermittently reads nothing.

# True if the phone itself gets a ping reply from the server through its 127.0.0.1:PORT.
phone_reaches_server() {
    timeout "$ADB_TIMEOUT" adb -s "$1" shell \
        "(printf 'GET /api/ping HTTP/1.0\r\n\r\n'; sleep 1) | toybox nc -w 3 127.0.0.1 ${PORT}" 2>/dev/null </dev/null |
        grep -q '"ok":true'
}

status=0

server_up=0
if curl -s -m 2 "http://127.0.0.1:${PORT}/api/ping" 2>/dev/null | grep -q '"ok":true'; then
    server_up=1
    echo "Server is up on the PC (port ${PORT})."
else
    echo "Server is NOT answering on the PC at port ${PORT} — run scripts/dev-server.sh to start it." >&2
    status=1
fi

if ! devices=$(timeout "$ADB_TIMEOUT" adb devices | tail -n +2 | awk '$2 == "device" {print $1}'); then
    echo "adb devices timed out after ${ADB_TIMEOUT}s — try 'adb kill-server'." >&2
    exit 2
fi
if [ -z "$devices" ]; then
    echo "No connected phones."
    exit 2
fi

while IFS= read -r serial; do
    name=$(label "$serial")
    if ! mappings=$(timeout "$ADB_TIMEOUT" adb -s "$serial" reverse --list 2>/dev/null </dev/null); then
        echo "${name}: adb did not answer within ${ADB_TIMEOUT}s (wedged transport? unplug/replug it)." >&2
        status=1
        continue
    fi

    had_mapping=1
    if ! grep -q "tcp:${PORT} tcp:${PORT}" <<< "$mappings"; then
        had_mapping=0
        if [ "$CHECK_ONLY" = 1 ]; then
            echo "${name}: reverse tcp:${PORT} is MISSING (--check: not fixing)."
            status=1
            continue
        fi
        if ! timeout "$ADB_TIMEOUT" adb -s "$serial" reverse "tcp:${PORT}" "tcp:${PORT}" >/dev/null 2>&1 </dev/null; then
            echo "${name}: reverse tcp:${PORT} was missing and could not be re-added." >&2
            status=1
            continue
        fi
    fi

    if phone_reaches_server "$serial"; then
        if [ "$had_mapping" = 1 ]; then
            echo "${name}: ok (reverse was in place)."
        else
            echo "${name}: re-instated reverse tcp:${PORT}; phone now reaches the server."
        fi
    elif [ "$server_up" = 1 ]; then
        # Server is fine on the PC but the phone can't get through: genuinely broken.
        echo "${name}: reverse tcp:${PORT} is set but the phone can't reach the server." >&2
        status=1
    else
        echo "${name}: reverse is in place; phone can't reach the server because the server is down."
    fi
done <<< "$devices"

exit "$status"
