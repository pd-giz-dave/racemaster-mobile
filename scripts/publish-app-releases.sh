#!/usr/bin/env bash
# Publishes the already-built debug and release APKs, and the release notes, to the racemaster
# server's app-releases/ folder, which is what the app's in-app updater (appupdate/) reads through
# the server's /api/app/* endpoints. Run by scripts/bump-and-publish.sh after it builds; it only
# publishes, it never builds.
#
# What it writes into DEST (default ~/racemaster/app-releases, the sibling server checkout):
#   racemaster-mobile-<variant>-<version>.apk   each variant that was built (older ones of that variant are removed)
#   manifest.json    per variant: versionName, versionCode, file, size, sha256 (the server's /api/app/latest)
#   whats-new.json   a copy of app/src/main/res/raw/whats_new.json, from which the server cuts out any range of versions
# Only the variants published in THIS run are updated in manifest.json; the other variant's entry stays
# as it was, with its own version. To get the files to the production server run the server repo's
# scripts/deploy-downloads.sh.
#
# Usage:
#   scripts/publish-app-releases.sh [--dest DIR]
#
# A variant is skipped, with a plain message, when its APK is missing or is not the version in
# app/build.gradle.kts (a stale build). The release APK counts only if it is signed (Gradle names an
# unsigned one app-release-unsigned.apk): without keystore.properties (see docs/release-signing.md)
# only debug is published. Exit status is 0 when at least one variant was published, 1 otherwise.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
GRADLE_FILE="${REPO_ROOT}/app/build.gradle.kts"
NOTES_FILE="${REPO_ROOT}/app/src/main/res/raw/whats_new.json"
DEST="${HOME}/racemaster/app-releases"

usage() { sed -n '2,/^set -/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }
while [ $# -gt 0 ]; do
    case "$1" in
        --dest) [ $# -ge 2 ] || { echo "--dest needs a directory" >&2; exit 2; }; DEST="$2"; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "error: unknown argument: $1" >&2; echo >&2; usage >&2; exit 2 ;;
    esac
    shift
done

VERSION_NAME=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' "$GRADLE_FILE" | head -1)
VERSION_CODE=$(sed -n 's/.*versionCode = \([0-9]*\).*/\1/p' "$GRADLE_FILE" | head -1)
[ -n "$VERSION_NAME" ] && [ -n "$VERSION_CODE" ] || { echo "Couldn't find versionName/versionCode in $GRADLE_FILE" >&2; exit 1; }

# The notes document must describe this exact version, else the phones would be offered an update with nothing to say about it.
FIRST_NOTE=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))[0]["version"])' "$NOTES_FILE")
if [ "$FIRST_NOTE" != "$VERSION_NAME" ]; then
    echo "Not publishing: the newest entry in $NOTES_FILE is $FIRST_NOTE, but the app is $VERSION_NAME." >&2
    echo "Add a $VERSION_NAME entry at the top of that file first." >&2
    exit 1
fi

mkdir -p "$DEST"
PUBLISHED=0

publish_variant() {
    local variant="$1" apk="$2" note="$3"
    local meta; meta="$(dirname "$apk")/output-metadata.json"
    if [ ! -f "$apk" ]; then echo "$variant: NOT published: $apk does not exist${note:+ ($note)}"; return; fi
    local built; built=$(python3 -c 'import json,sys; e=json.load(open(sys.argv[1]))["elements"][0]; print(e["versionCode"], e["versionName"])' "$meta" 2>/dev/null || true)
    if [ "$built" != "$VERSION_CODE $VERSION_NAME" ]; then
        echo "$variant: NOT published: $apk is version '${built:-unknown}', not $VERSION_NAME ($VERSION_CODE); rebuild it"
        return
    fi
    local name="racemaster-mobile-${variant}-${VERSION_NAME}.apk"
    cp -f "$apk" "$DEST/$name"
    find "$DEST" -maxdepth 1 -name "racemaster-mobile-${variant}-*.apk" ! -name "$name" -delete
    local size sha
    size=$(stat -c %s "$DEST/$name"); sha=$(sha256sum "$DEST/$name" | cut -d' ' -f1)
    python3 - "$DEST/manifest.json" "$variant" "$VERSION_NAME" "$VERSION_CODE" "$name" "$size" "$sha" <<'PY'
import json, os, sys
path, variant, vname, vcode, name, size, sha = sys.argv[1:]
try:
    manifest = json.load(open(path))
except (OSError, ValueError):
    manifest = {}
manifest.setdefault("builds", {})[variant] = {"versionName": vname, "versionCode": int(vcode), "file": name, "size": int(size), "sha256": sha}
tmp = path + ".tmp"
json.dump(manifest, open(tmp, "w"), indent=2)
os.replace(tmp, path)
PY
    echo "$variant: published $name ($size bytes) at v$VERSION_NAME"
    PUBLISHED=$((PUBLISHED + 1))
}

publish_variant debug "$REPO_ROOT/app/build/outputs/apk/debug/app-debug.apk" ""
if [ -f "$REPO_ROOT/app/build/outputs/apk/release/app-release-unsigned.apk" ] && [ ! -f "$REPO_ROOT/app/build/outputs/apk/release/app-release.apk" ]; then
    echo "release: NOT published: only an unsigned release APK exists (no keystore.properties, see docs/release-signing.md)"
else
    publish_variant release "$REPO_ROOT/app/build/outputs/apk/release/app-release.apk" "build it with ./gradlew assembleRelease, needs keystore.properties"
fi

if [ "$PUBLISHED" -gt 0 ]; then
    cp -f "$NOTES_FILE" "$DEST/whats-new.json"
    echo "release notes: published whats-new.json (newest entry v$FIRST_NOTE)"
    exit 0
fi
echo "Nothing was published." >&2
exit 1
