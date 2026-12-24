#!/usr/bin/env bash
# Bumps app/build.gradle.kts's versionName/versionCode, then builds and republishes the debug
# APK for download from the racemaster web app (see the publishApkToWebApp Gradle task), and
# publishes the debug and (when signed, see docs/release-signing.md) release builds plus the release
# notes for the in-app updater (see scripts/publish-app-releases.sh).
# versionCode always increments by 1; versionName bumps by semver part, or can be set exactly.
#
# Usage:
#   scripts/bump-and-publish.sh              # bump patch (0.0.2 -> 0.0.3), the default
#   scripts/bump-and-publish.sh patch|minor|major
#   scripts/bump-and-publish.sh 1.2.0        # set versionName exactly
#   scripts/bump-and-publish.sh --no-bump    # publish only: rebuild and republish the current version
#
# Not idempotent by default — each run advances the version, since re-publishing the same
# version would leave testers unable to tell whether they're on the latest build (a sideloaded
# APK has no update-check of its own; the version bump is what makes "did I get the new build"
# answerable at all — see the in-app Help screen's own v-number caption). --no-bump is for when
# the version was already bumped (or you deliberately want the same version republished, e.g.
# after a failed publish); it leaves app/build.gradle.kts untouched.
#
# Refuses to start (before changing anything) unless app/src/main/res/raw/whats_new.json already
# has an entry for the version being published: write the release notes first.
#
# Leaves the version bump as an uncommitted change in app/build.gradle.kts for you to review
# and commit yourself — this script never commits.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
GRADLE_FILE="${REPO_ROOT}/app/build.gradle.kts"

USAGE="Usage: $0 [--no-bump | major|minor|patch|X.Y.Z]  (default: patch)"
NO_BUMP=0
BUMP=""
for arg in "$@"; do
    case "$arg" in
        --no-bump) NO_BUMP=1 ;;
        -h|--help) echo "$USAGE"; exit 0 ;;
        -*) echo "Unknown option: $arg" >&2; echo "$USAGE" >&2; exit 1 ;;
        *)
            if [ -n "$BUMP" ]; then
                echo "$USAGE" >&2
                exit 1
            fi
            BUMP="$arg"
            ;;
    esac
done
if [ "$NO_BUMP" = 1 ] && [ -n "$BUMP" ]; then
    echo "--no-bump can't be combined with a bump argument ('$BUMP')." >&2
    exit 1
fi
BUMP="${BUMP:-patch}"

CURRENT_VERSION_NAME=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' "$GRADLE_FILE" | head -1)
CURRENT_VERSION_CODE=$(sed -n 's/.*versionCode = \([0-9]*\).*/\1/p' "$GRADLE_FILE" | head -1)

if [ -z "$CURRENT_VERSION_NAME" ] || [ -z "$CURRENT_VERSION_CODE" ]; then
    echo "Couldn't find versionName/versionCode in ${GRADLE_FILE}" >&2
    exit 1
fi

NOTES_FILE="${REPO_ROOT}/app/src/main/res/raw/whats_new.json"

# Decided before anything is touched: the notes must already describe the version about to be published.
check_notes() {
    if ! python3 -c 'import json,sys; sys.exit(0 if any(e["version"]==sys.argv[2] for e in json.load(open(sys.argv[1]))) else 1)' "$NOTES_FILE" "$1"; then
        echo "No v$1 entry in $NOTES_FILE: add the release notes first, then run this again. Nothing was changed." >&2
        exit 1
    fi
}

if [ "$NO_BUMP" = 1 ]; then
    NEW_VERSION_NAME="$CURRENT_VERSION_NAME"
    check_notes "$NEW_VERSION_NAME"
    echo "versionName ${CURRENT_VERSION_NAME} (versionCode ${CURRENT_VERSION_CODE}) — not bumping"
else
    if [[ "$BUMP" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
        NEW_VERSION_NAME="$BUMP"
    else
        IFS='.' read -r MAJOR MINOR PATCH <<< "$CURRENT_VERSION_NAME"
        case "$BUMP" in
            major) NEW_VERSION_NAME="$((MAJOR + 1)).0.0" ;;
            minor) NEW_VERSION_NAME="${MAJOR}.$((MINOR + 1)).0" ;;
            patch) NEW_VERSION_NAME="${MAJOR}.${MINOR}.$((PATCH + 1))" ;;
            *)
                echo "$USAGE" >&2
                exit 1
                ;;
        esac
    fi
    NEW_VERSION_CODE=$((CURRENT_VERSION_CODE + 1))
    check_notes "$NEW_VERSION_NAME"

    sed -i \
        -e "s/versionCode = ${CURRENT_VERSION_CODE}/versionCode = ${NEW_VERSION_CODE}/" \
        -e "s/versionName = \"${CURRENT_VERSION_NAME}\"/versionName = \"${NEW_VERSION_NAME}\"/" \
        "$GRADLE_FILE"

    echo "versionName ${CURRENT_VERSION_NAME} -> ${NEW_VERSION_NAME}  (versionCode ${CURRENT_VERSION_CODE} -> ${NEW_VERSION_CODE})"
fi

cd "$REPO_ROOT"
./gradlew publishApkToWebApp
echo "Published racemaster-mobile-debug.apk at v${NEW_VERSION_NAME} to ~racemaster/downloads."

# The release build is only signed (so only installable and publishable) with keystore.properties present.
if [ -f "${REPO_ROOT}/keystore.properties" ]; then
    ./gradlew assembleRelease
else
    echo "No keystore.properties: not building a signed release APK (see docs/release-signing.md); only debug will be offered to phones."
fi
"${SCRIPT_DIR}/publish-app-releases.sh"
if [ "$NO_BUMP" = 0 ]; then
    echo "Review and commit the version bump in app/build.gradle.kts when ready — not committed automatically."
fi
