#!/usr/bin/env bash
# Locks one Samsung XCover 4 (SM-G390F, Android 9) down to running just this app: less
# network and BLE chatter, less battery drain from irrelevant services, and only this app
# (plus Settings) left on the home screen. The phones are assumed to carry DATA-ONLY SIMs,
# so the dialer, messaging, contacts and email apps are disabled too. See
# docs/xcover4-setup.md for the why, the keep-list reasons, the limits of what adb can do
# and the steps that can only be done by hand.
#
# Usage: scripts/lockdown-xcover4.sh [options]
#
#   (no arguments)                    this help, then the connected phones (read-only)
#   --list                            just the connected phones
#   -h, --help                        this help on its own
#   --target T --number NN            dry run: show what WOULD change, change nothing
#   --target T --number NN --apply    do it
#   --target T --number NN --check    read-only: PASS/FAIL per item, exit 1 on any FAIL
#   --target T --number NN --undo     put back what --apply changed (from the snapshot)
#
# Options:
#   --list    one line per connected phone: serial, adb state, model, the phone's own name
#             (RM##), the version of each app installed (release, debug) and the app's own
#             device name (e.g. wily-wren, read from the debug build's settings; a release
#             build cannot be read this way), and whether the lock-down is applied. A
#             phone whose name is not yet RM## and whose lock-down is not "yes" is the new
#             one. Changes nothing.
#   --target  the adb serial of the ONE phone to act on (required; there is deliberately no
#             "all phones"). `adb devices` lists them. Any part of a serial will do (e.g.
#             the last four characters), as long as exactly one connected phone contains it;
#             a full serial always wins.
#   --number  two digits; the phone is renamed RM<NN> (Samsung device name and Bluetooth
#             name). The app's own two-word device name is a separate setting inside the app
#             and is not touched.
#   --rename  allow renaming a phone that is already called RM<some other number> (refused
#             otherwise: it is usually a wrong --number)
#   --apk-debug [P]    the debug APK to install; P is optional. Default when omitted:
#                      app/build/outputs/apk/debug/app-debug.apk (`./gradlew assembleDebug`)
#   --apk-release [P]  the same for the release APK; default app/build/outputs/apk/release/
#                      app-release.apk (`./gradlew assembleRelease`; only a signed one can
#                      be installed: needs keystore.properties, docs/release-signing.md)
#                      (--apply installs both apps with or without these two options.)
#   --force   run on a model / Android version other than SM-G390F / API 28 (the lists below
#             were made for that one)
#
# The apps: the release build (mobile.racemaster) and the debug build
# (mobile.racemaster.debug, orange icon) are two different apps that sit side by side,
# because a debug-signed APK can never update a release-signed one: each updates itself
# only to its own kind (see the app's Options > Software update). Launch only ONE of them
# on a phone at a time (both would use Bluetooth, the local server port and the battery).
# --apply installs each first (`adb install -r -g`: keeps its data, grants the permissions
# it declares) when it is missing from the phone or older than its APK. It never
# downgrades, never uninstalls, and never builds (run ./gradlew assembleDebug
# assembleRelease first). A missing or unsigned release APK is only noted. Each APK's
# version is read from the output-metadata.json Gradle writes beside it. --undo does not
# uninstall either app.
#
# One-off, for a phone that still has the OLD debug-signed app under the release name
# (mobile.racemaster, from before the two were split): Android refuses to install the
# release build over it, and this script says so rather than uninstalling anything.
# Uninstall that one by hand (`adb -s SERIAL uninstall mobile.racemaster`), which loses
# the app's data on that phone (login, device name), then run --apply again.
#
# Assumes nothing about the phone: every step READS the current value first and acts only on
# the difference, a package that is not on this firmware is skipped, and nothing depends on
# an earlier run. Everything is reversible: packages are disabled (`pm disable-user`), never
# uninstalled (nor is the app), and every change --apply makes is first written to
# lockdown-state/RM<NN>.txt for --undo.
#
# Per item it reports: changed / already / absent (not on this phone) / would (dry run) /
# PASS / FAIL.
# Exit status: 0 ok, 1 --check found a FAIL or a step failed, 2 bad arguments or phone not
# usable, 3 internal list error.
#
# AFTER --apply, by hand on each phone (adb cannot do these; see docs/xcover4-setup.md):
#   1. Check it took: run again with --check, then reboot the phone and run --check once
#      more.
#   2. Put the app back on the home screen: --apply resets the home screen when it disables
#      apps, which leaves it empty. Swipe up for the app tray, long-press the app's icon,
#      tap "Add to Home".
#   3. Settings > Accounts: remove the Google and Samsung accounts (stops sync traffic).
#   4. Settings > Software update: switch off automatic download.
#   5. Set the screen timeout and brightness to taste.
#      (Both apps' icons are in the tray: add the one you will run, normally release.)
#   6. Switch Bluetooth on (Settings > Connections > Bluetooth): adb cannot, and --apply
#      leaves it as it found it, so a phone that came with it off still has it off. Leave
#      Wi-Fi and Location on too: the app needs them.
# Re-running --apply never resets a home screen you have arranged since: it only does so on
# a run that disables something.
#
# FIRST TIME, e.g. straight after a factory reset. adb cannot see the phone until USB
# debugging has been switched on ON the phone, once, by hand (Android deliberately allows no
# way round this). Then this script does the rest, including keeping it on:
#   1. Get through the setup wizard to the home screen. Skip everything you can (Wi-Fi,
#      Google and Samsung accounts, backup, tips): none of it is needed.
#   2. Settings > About phone > Software information > tap "Build number" 7 times in a row
#      (enter the screen PIN if it asks). A message says developer mode is on.
#   3. Back to the top of Settings: "Developer options" is now at the bottom of the list.
#      Open it, make sure the switch at the top is On, then turn "USB debugging" On and
#      confirm the warning.
#   4. Plug the phone into the PC with a data cable (not a charge-only one), ideally
#      straight into the PC and not a hub. If `adb devices` shows nothing, pull down the
#      notification shade, tap the "USB" notification and choose "Transferring files".
#   5. On the PC run `adb devices`: the phone is listed as "unauthorized". Wake the phone:
#      it shows "Allow USB debugging?". Tick "Always allow from this computer" and tap
#      Allow. (No prompt? Unplug and re-plug; or in Developer options choose "Revoke USB
#      debugging authorizations" and re-plug.)
#   6. `adb devices` now lists the phone as "device". Run this script, dry run first.
# Nothing listed at all: try another cable or port, `adb kill-server && adb start-server`,
# and on Linux look for "no permissions" in `adb devices` (needs the udev rules for Android,
# e.g. the android-udev package). "offline": unplug, re-plug, toggle USB debugging.
set -uo pipefail

# Two apps: release is the real application id, debug has ".debug" added (app/build.gradle.kts). Every per-app step below loops over both.
APP_PKG_RELEASE="${RACEMASTER_APP_PKG:-mobile.racemaster}"
APP_PKG_DEBUG="$APP_PKG_RELEASE.debug"
APP_PKGS=("$APP_PKG_DEBUG" "$APP_PKG_RELEASE")
ADB_TIMEOUT="${ADB_TIMEOUT:-30}"
REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
STATE_DIR="$REPO_DIR/lockdown-state"
APK_DEBUG="$REPO_DIR/app/build/outputs/apk/debug/app-debug.apk"
APK_RELEASE="$REPO_DIR/app/build/outputs/apk/release/app-release.apk"
apk_of() { if [ "$1" = "$APP_PKG_DEBUG" ]; then echo "$APK_DEBUG"; else echo "$APK_RELEASE"; fi; }
EXPECT_MODEL="SM-G390F"
EXPECT_SDK="28"

TARGET="" NUMBER="" MODE="dry" FORCE=0 RENAME=0
die() { echo "error: $*" >&2; exit "${2:-2}"; }
NOARGS=0; if [ $# -eq 0 ]; then NOARGS=1; set -- --list; fi
usage() { sed -n '2,$p' "${BASH_SOURCE[0]}" | sed '/^[^#]/,$d' | sed 's/^# \{0,1\}//'; }

while [ $# -gt 0 ]; do
  case "$1" in
    --target) TARGET="${2:-}"; shift 2 ;;
    --number) NUMBER="${2:-}"; shift 2 ;;
    --apply|--check|--undo)
      [ "$MODE" = dry ] || die "give only one of --apply, --check, --undo"
      MODE="${1#--}"; shift ;;
    --list) MODE=list; shift ;;
    --force) FORCE=1; shift ;;
    --rename) RENAME=1; shift ;;
    --apk-debug|--apk-release)   # the path is optional: a bare one (last, or followed by another option) means the default APK
      OPT="$1"
      if [ $# -ge 2 ] && [[ "$2" != -* ]]; then
        if [ "$OPT" = --apk-debug ]; then APK_DEBUG="$2"; else APK_RELEASE="$2"; fi
        shift 2
      else shift; fi ;;
    -h|--help) usage; exit 0 ;;
    *) echo "error: unknown argument: $1" >&2; echo >&2; usage >&2; exit 2 ;;
  esac
done

command -v adb >/dev/null || die "adb not found on PATH"

# ---- --list: which phones are connected, and which one is new ------------------------------------------------------------------
# Reads only the app's device name out of its settings file: that file also holds the server login, which is never printed.
APP_NAME_PY='
import sys
d = sys.stdin.buffer.read()
def varint(b, i):
    r = s = 0
    while True:
        c = b[i]; i += 1; r |= (c & 0x7f) << s; s += 7
        if not c & 0x80: return r, i
def fields(b):
    i = 0
    while i < len(b):
        k, i = varint(b, i); f, w = k >> 3, k & 7
        if w == 2:
            n, i = varint(b, i); yield f, b[i:i + n]; i += n
        elif w == 0: _, i = varint(b, i)
        elif w == 1: i += 8
        elif w == 5: i += 4
        else: return
try:
    for f, e in fields(d):
        if f != 1: continue
        key = val = None
        for g, v in fields(e):
            if g == 1: key = v
            elif g == 2: val = v
        if key == b"device_name" and val is not None:
            for h, s in fields(val):
                if h == 5: print(s.decode()); sys.exit(0)
except Exception:
    sys.exit(1)
sys.exit(3)
'
list_phones() {
  local ser st model name appname ds vend lock out pkg v ver_rel ver_dbg
  P() { timeout 15 adb -s "$ser" shell "$@" </dev/null 2>&1 | tr -d '\r'; }   # (ser is the loop variable below)
  printf '%-18s %-13s %-9s %-16s %-10s %-10s %-14s %s\n' SERIAL "ADB STATE" MODEL "PHONE NAME" RELEASE DEBUG "APP NAME" "LOCK-DOWN"
  while IFS=$'\t' read -r ser st; do
    [ -n "$ser" ] || continue
    if [ "$st" != device ]; then
      printf '%-18s %-13s %s\n' "$ser" "$st" "(not usable: see --help, FIRST TIME)"; continue
    fi
    model="$(P getprop ro.product.model)"; name="$(P settings get global device_name)"
    # Each app's installed version ("-" if absent). The app's own device name is read from whichever one is debuggable (run-as): the debug build.
    ver_rel="-"; ver_dbg="-"; appname="-"
    for pkg in "$APP_PKG_DEBUG" "$APP_PKG_RELEASE"; do
      v="$(P dumpsys package "$pkg" | sed -n 's/.*versionName=\([^ ]*\).*/\1/p' | head -1)"
      [ -n "$v" ] || continue
      if [ "$pkg" = "$APP_PKG_DEBUG" ]; then ver_dbg="v$v"; else ver_rel="v$v"; fi
      [ "$appname" = "-" ] || continue
      out="$(timeout 15 adb -s "$ser" exec-out run-as "$pkg" cat files/datastore/app_settings.preferences_pb 2>/dev/null </dev/null \
             | python3 -I -c "$APP_NAME_PY" 2>/dev/null)"
      case $? in 0) appname="$out" ;; 3) appname="(not set yet)" ;; esac
    done
    ds="$(P cmd netpolicy get restrict-background | sed -n 's/^Restrict background status: *//p')"
    vend=0; P pm list packages -d | grep -Fxq package:com.android.vending && vend=1
    if [ "$ds" = enabled ] && [ "$vend" -eq 1 ]; then lock=yes
    elif [ "$ds" != enabled ] && [ "$vend" -eq 0 ]; then lock=no; else lock=partial; fi
    printf '%-18s %-13s %-9s %-16s %-10s %-10s %-14s %s\n' "$ser" "$st" "$model" "$name" "$ver_rel" "$ver_dbg" "$appname" "$lock"
  done < <(adb devices | awk 'NR>1 && NF>=2 {s=$1; $1=""; sub(/^ /,""); print s "\t" $0}')
}
if [ "$MODE" = list ]; then
  # With no arguments at all, show the help first (the usual next question is how to use what the list shows); --list is just the list.
  if [ "$NOARGS" -eq 1 ]; then usage; echo; echo "Connected phones:"; echo; fi
  [ -n "$(adb devices | awk 'NR>1 && NF>=2')" ] || { echo "No phones are connected to adb. A phone straight from a factory reset needs USB debugging switched on by hand first: see --help, FIRST TIME." >&2; exit 2; }
  list_phones; exit 0
fi

[ -n "$NUMBER" ] || die "--number NN is required (two digits, e.g. --number 02)"
[[ "$NUMBER" =~ ^[0-9]{2}$ ]] || die "--number must be exactly two digits, got '$NUMBER'"
NEWNAME="RM${NUMBER}"
SNAPSHOT="$STATE_DIR/$NEWNAME.txt"

connected() { adb devices | awk 'NR>1 && NF>=2 {print $1 " (" $2 ")"}'; }
if [ -z "$TARGET" ]; then
  echo "error: --target SERIAL is required. Phones adb can see right now:" >&2
  connected | sed 's/^/  /' >&2
  exit 2
fi
# Resolve a full or partial serial to exactly one connected phone. A full serial wins outright; otherwise the text may match anywhere
# in a serial (case-insensitively), and must match exactly one, so a typo or an ambiguous fragment never picks a phone for you.
ALL_SERIALS="$(adb devices | awk 'NR>1 && NF>=2 {print $1}')"
if ! grep -Fxq -- "$TARGET" <<<"$ALL_SERIALS"; then
  MATCHES="$(grep -iF -- "$TARGET" <<<"$ALL_SERIALS")"
  case "$(grep -c . <<<"$MATCHES")" in
    1) TARGET="$MATCHES" ;;
    0) # Nothing matched as typed. Typos between look-alike characters (letter i/l/I vs digit 1, letter o/O vs digit 0) are the
       # usual cause, so retry with those folded together and, if that finds one phone, name it in the message below.
       fold() { tr 'ILilOo' '111100' <<<"$1"; }
       FOLDED="$(fold "$TARGET")"
       while IFS= read -r s; do
         case "$(fold "$s")" in *"$FOLDED"*) DID_YOU_MEAN="${DID_YOU_MEAN:+$DID_YOU_MEAN, }$s" ;; esac
       done <<<"$ALL_SERIALS" ;;   # falls through to the "not connected" message below
    *) echo "error: '$TARGET' matches more than one connected phone; give more of the serial:" >&2
       while IFS= read -r m; do echo "  $m" >&2; done <<<"$MATCHES"; exit 2 ;;
  esac
fi
ADB_STATE="$(adb devices | awk -v s="$TARGET" '$1==s {print $2}')"
case "$ADB_STATE" in
  device) ;;
  unauthorized) die "$TARGET is 'unauthorized': wake and unlock the phone and tap Allow on the \"Allow USB debugging?\" prompt (see --help, FIRST TIME), then retry" ;;
  no) die "$TARGET shows 'no permissions' in adb devices: the Android udev rules are missing on this PC (e.g. install the android-udev package), then re-plug (see --help, FIRST TIME)" ;;
  offline) die "$TARGET is 'offline': unplug and re-plug it (or toggle USB debugging), then retry" ;;
  "") echo "error: no connected phone has '$TARGET' in its serial. adb sees:" >&2; connected | sed 's/^/  /' >&2
      [ -z "${DID_YOU_MEAN:-}" ] || echo "did you mean: $DID_YOU_MEAN ? ('$TARGET' only matches it if i/l are read as 1 and o as 0)" >&2
      echo "(a phone straight from a factory reset will not appear until USB debugging is switched on by hand: see --help, FIRST TIME)" >&2; exit 2 ;;
  *) die "$TARGET is in adb state '$ADB_STATE', not usable" ;;
esac

A() { timeout "$ADB_TIMEOUT" adb -s "$TARGET" "$@"; }
SH() { A shell "$@" </dev/null 2>&1 | tr -d '\r'; }          # one shell command, output trimmed of CRs (</dev/null: adb shell would otherwise eat the stdin of any loop this runs in)
BATCH() { printf '%s\n' "$1" | timeout 300 adb -s "$TARGET" shell 2>&1 | tr -d '\r'; }  # many commands in one adb round trip

# ---- what is this phone? ------------------------------------------------------------------------------------------------------
MODEL="$(SH getprop ro.product.model)"; SDK="$(SH getprop ro.build.version.sdk)"
if [ "$FORCE" -eq 0 ] && { [ "$MODEL" != "$EXPECT_MODEL" ] || [ "$SDK" != "$EXPECT_SDK" ]; }; then
  die "this is a '$MODEL' on API '$SDK'; these lists were made for $EXPECT_MODEL on API $EXPECT_SDK. Use --force to run anyway"
fi
CURNAME="$(SH settings get global device_name)"
# A phone already called RM<nn> with a different nn is almost certainly the wrong --number (or the wrong --target): refuse before any
# change unless --rename says it is intended. --check only reports the name as a FAIL, and --undo restores the old name anyway.
if [[ "$CURNAME" =~ ^RM[0-9]{2}$ ]] && [ "$CURNAME" != "$NEWNAME" ] && [ "$RENAME" -eq 0 ] && { [ "$MODE" = dry ] || [ "$MODE" = apply ]; }; then
  die "this phone is already called $CURNAME, not $NEWNAME. Wrong --number or --target? Pass --rename if you really mean to rename it"
fi
echo "phone: serial $TARGET, model $MODEL, API $SDK, Samsung name '$CURNAME' -> '$NEWNAME', mode: $MODE"
[ "$MODE" = dry ] && echo "(dry run: nothing is changed. Add --apply to do it.)"

# ---- the lists ----------------------------------------------------------------------------------------------------------------
# Packages disabled. An explicit list on purpose (never a wildcard) so a firmware difference cannot take out something essential.
# Anything not installed on this phone is reported "absent" and skipped.
DISABLE=(
  # Google consumer apps and their helpers
  com.android.chrome com.android.vending com.google.android.apps.docs com.google.android.apps.maps com.google.android.apps.photos
  com.google.android.apps.tachyon com.google.android.gm com.google.android.googlequicksearchbox com.google.android.marvin.talkback
  com.google.android.music com.google.android.videos com.google.android.youtube
  com.google.android.partnersetup com.google.android.apps.restore com.google.android.apps.turbo com.google.android.feedback
  com.google.android.printservice.recommendation com.google.android.syncadapters.calendar com.google.android.syncadapters.contacts
  com.google.android.backuptransport
  # Microsoft, Facebook, Skype, Hiya (preloaded third-party)
  com.microsoft.office.excel com.microsoft.office.powerpoint com.microsoft.office.word com.microsoft.skydrive
  com.facebook.katana com.facebook.appmanager com.facebook.services com.facebook.system com.skype.raider com.hiya.star
  # Carrier/regional preloads seen on EE-branded phones (RM04): Instagram and Messenger stubs, the My EE app
  com.instagram.android com.facebook.orca uk.co.ee.myee
  # Samsung consumer apps
  com.samsung.android.app.notes com.samsung.android.app.reminder com.samsung.android.calendar com.sec.android.app.shealth
  com.sec.android.app.voicenote com.sec.android.gallery3d com.sec.android.app.camera com.samsung.android.app.camera.sticker.stamp.preload
  com.sec.android.mimage.photoretouching com.sec.android.app.sbrowser com.sec.android.app.samsungapps com.samsung.android.themestore
  com.sec.android.easyMover.Agent com.samsung.android.smartswitchassistant com.samsung.android.scloud
  com.samsung.android.mobileservice com.samsung.android.aircommandmanager com.sec.android.widgetapp.easymodecontactswidget
  com.sec.android.widgetapp.samsungapps com.sec.android.widgetapp.webmanual com.sec.android.app.popupcalculator
  com.sec.android.app.clockpackage com.samsung.android.app.clockpack com.sec.android.app.fm com.sec.android.app.magnifier
  com.samsung.android.app.galaxyfinder com.samsung.android.app.social com.samsung.storyservice com.samsung.android.video
  com.samsung.android.stickercenter com.samsung.android.provider.stickerprovider com.samsung.android.app.watchmanagerstub
  com.sec.android.daemonapp com.samsung.android.game.gos com.enhance.gameservice com.samsung.android.kidsinstaller
  com.samsung.knox.securefolder com.sec.android.app.myfiles com.samsung.android.emojiupdater com.sec.android.app.billing
  com.monotype.android.font.chococooky com.monotype.android.font.cooljazz com.monotype.android.font.foundation com.monotype.android.font.rosemary
  # Dialer / messaging / contacts / email (data-only SIM: no calls or texts). incallui, telecom, telephony stay (the data SIM needs them).
  com.samsung.android.dialer com.samsung.android.contacts com.samsung.android.messaging com.samsung.android.email.provider
  com.samsung.rcs com.samsung.android.smartcallprovider
  # Anything that scans or chats on the network / BLE for its own purposes (device sharing, beacons, geofence, find-my-phone, push)
  com.samsung.android.allshare.service.fileshare com.samsung.android.allshare.service.mediashare com.samsung.android.app.simplesharing
  com.samsung.android.beaconmanager com.samsung.android.ipsgeofence com.samsung.android.fmm com.sec.spp.push com.osp.app.signin
  com.samsung.android.rubin.app com.samsung.android.da.daagent com.sec.android.diagmonagent
  # Device care (Samsung's battery / storage / memory manager, no launcher icon): tried on RM04, it stays disabled and Settings'
  # Battery, Battery saver, Apps and Storage pages still open without a crash. Its own "Device care" entry in Settings stops working.
  com.samsung.android.lool
  # Updaters (a race phone must not change under you)
  com.wssyncmldm com.sec.android.soagent com.google.android.configupdater com.google.android.gms.policy_sidecar_aps
  com.samsung.android.timezone.updater com.samsung.android.timezone.autoupdate_O
  # NFC and Android Beam: the radio is also switched off below; disabling the package stops it being switched back on
  com.android.nfc com.android.apps.tag
)

# (com.google.android.webview below: Android insists on one WebView provider and re-enables this one by itself once Chrome is disabled.)
# Never disabled, and never background-restricted (this includes everything GPS and network location need: com.android.location.fused,
# com.samsung.android.location, com.sec.location.nsflp2 and Google Play services). Also guards the DISABLE list above: a listed package that matches here aborts the run.
PROTECT_EXACT=(
  "$APP_PKG_RELEASE" "$APP_PKG_DEBUG" android com.android.phone com.android.server.telecom com.samsung.android.incallui com.samsung.android.app.telephonyui
  com.android.mms.service com.android.carrierconfig com.android.carrierdefaultapp com.android.bluetooth com.android.location.fused
  com.samsung.android.location com.sec.location.nsflp2 com.google.android.gms com.google.android.gsf com.google.android.ext.services
  com.google.android.ext.shared com.android.settings com.android.settings.intelligence com.sec.android.app.launcher
  com.sec.android.inputmethod com.google.android.packageinstaller com.android.externalstorage com.android.shell com.android.keychain
  com.android.emergency com.google.android.tts com.samsung.SMT com.google.android.webview com.android.se com.android.stk com.android.stk2 com.android.certinstaller
  com.android.captiveportallogin com.android.documentsui com.android.inputdevices com.android.proxyhandler com.android.pacprocessor
  com.android.vpndialogs com.android.defcontainer com.android.managedprovisioning com.android.companiondevicemanager
  com.sec.android.provider.badge com.sec.ims com.sec.imsservice com.sec.epdg com.sec.unifiedwfc com.sec.phone com.sec.modem.settings
  com.sec.android.RilServiceModeApp com.sec.app.RilErrorNotifier com.samsung.android.mdm com.samsung.android.kgclient
  com.samsung.klmsagent com.skms.android.agent com.sec.android.providers.security com.samsung.android.securitylogagent
  com.sec.android.sdhms com.wsomacp com.gd.mobicore.pa
)
PROTECT_PREFIX=(
  com.android.providers. com.android.systemui com.samsung.android.knox. com.sec.enterprise. com.knox. com.sec.factory android.auto_generated_rro com.android.internal. com.android.cts.
)
# Switched on for installing an APK from the phone itself. adb install needs none of this; it is here so a phone re-enabling a file
# manager or browser can still side-load.
SIDELOAD_INSTALLERS=( com.sec.android.app.myfiles com.android.chrome com.sec.android.app.sbrowser )
# The launcher icons that are allowed to remain: both apps, and Settings.
ALLOWED_ICONS=( "$APP_PKG_RELEASE" "$APP_PKG_DEBUG" com.android.settings )

in_disable_list() { local x; for x in "${DISABLE[@]}"; do [ "$1" = "$x" ] && return 0; done; return 1; }
# (com.samsung.android.knox.containeragent, "Workspace" in Settings > Apps, is under the Knox prefix below on purpose: Android switches it
# back on within a fraction of a second whenever it is disabled, so it cannot be removed. It has no launcher icon.)
is_protected() {
  local p="$1" x
  for x in "${PROTECT_EXACT[@]}"; do [ "$p" = "$x" ] && return 0; done
  for x in "${PROTECT_PREFIX[@]}"; do case "$p" in "$x"*) return 0 ;; esac; done
  return 1
}
for p in "${DISABLE[@]}"; do
  is_protected "$p" && die "internal list error: '$p' is in both DISABLE and the protected list" 3
done

# ---- bookkeeping --------------------------------------------------------------------------------------------------------------
CHANGED=0 ALREADY=0 ABSENT=0 FAILED=0 WOULD=0 DISABLED_NOW=0
say() { printf '  %-8s %s\n' "$1" "$2"; }
# Every failure goes through here: counted, shown where it happened, and listed again in the summary so none is lost in a long run.
FAILS=()
fail() { FAILED=$((FAILED+1)); FAILS+=("$1"); say FAIL "$1"; }
snap() { [ "$MODE" = apply ] && { mkdir -p "$STATE_DIR"; printf '%s\n' "$*" >>"$SNAPSHOT"; }; }
ok_already() { ALREADY=$((ALREADY+1)); [ "$MODE" = check ] && say PASS "$1" || say already "$1"; }
absent() { ABSENT=$((ABSENT+1)); say absent "$1"; }
need_change() {   # $1 = description; returns 0 if the caller should now act (apply mode), else records the dry-run / check outcome
  case "$MODE" in
    apply) return 0 ;;
    check) fail "$1"; return 1 ;;
    *) WOULD=$((WOULD+1)); say would "$1"; return 1 ;;
  esac
}
done_change() { CHANGED=$((CHANGED+1)); say changed "$1"; }
fail_change() { fail "$1 -- $2"; }

if [ "$MODE" = apply ]; then
  mkdir -p "$STATE_DIR"
  [ -f "$SNAPSHOT" ] || printf '# serial %s\n# model %s\n# original name %s\n' "$TARGET" "$MODEL" "$CURNAME" >"$SNAPSHOT"
  head -1 "$SNAPSHOT" | grep -q "^# serial $TARGET\$" || die "$SNAPSHOT belongs to a different phone; move it aside or pick another --number"
fi

# ---- helpers that read first, then act ----------------------------------------------------------------------------------------
get_setting() { SH settings get "$1" "$2"; }
ensure_setting() {   # ns key want [description]
  local ns="$1" key="$2" want="$3" desc="${4:-$1 $2}" cur
  cur="$(get_setting "$ns" "$key")"
  if [ "$cur" = "$want" ]; then ok_already "$desc = $want"; return; fi
  need_change "$desc: $cur -> $want" || return
  snap "setting $ns $key $cur"
  SH settings put "$ns" "$key" "$want" >/dev/null
  if [ "$(get_setting "$ns" "$key")" = "$want" ]; then done_change "$desc: $cur -> $want"; else fail_change "$desc" "did not stick"; fi
}

# pm list once, then membership tests
refresh_packages() {
  ALL_PKGS="$(SH pm list packages)"; ENABLED_PKGS="$(SH pm list packages -e)"
}
has_pkg() { grep -Fxq "package:$1" <<<"$ALL_PKGS"; }
is_enabled() { grep -Fxq "package:$1" <<<"$ENABLED_PKGS"; }
ensure_disabled() {
  local p="$1"
  if ! has_pkg "$p"; then absent "$p (not installed)"; return; fi
  if ! is_enabled "$p"; then ok_already "$p disabled"; return; fi
  need_change "disable $p" || return
  snap "pkg $p"
  local out; out="$(SH pm disable-user --user 0 "$p")"
  if grep -q "disabled-user" <<<"$out"; then DISABLED_NOW=$((DISABLED_NOW+1)); JUST_DISABLED+=("$p"); done_change "disabled $p"; else fail_change "disable $p" "$out"; fi
}
JUST_DISABLED=()

appop_mode() {   # pkg op -> current explicit mode, or "default"
  local line; line="$(SH cmd appops get "$1" "$2" | head -1)"
  if [[ "$line" =~ ^$2:\ ([a-z_]+) ]]; then echo "${BASH_REMATCH[1]}"; else echo default; fi
}
ensure_appop() {   # pkg op want
  local p="$1" op="$2" want="$3" cur
  has_pkg "$p" || { absent "$p appop $op (not installed)"; return; }
  cur="$(appop_mode "$p" "$op")"
  if [ "$cur" = "$want" ]; then ok_already "$p $op = $want"; return; fi
  need_change "$p $op: $cur -> $want" || return
  snap "appop $p $op $cur"
  SH cmd appops set "$p" "$op" "$want" >/dev/null
  if [ "$(appop_mode "$p" "$op")" = "$want" ]; then done_change "$p $op: $cur -> $want"; else fail_change "$p $op" "did not stick"; fi
}

# ---- --undo -------------------------------------------------------------------------------------------------------------------
if [ "$MODE" = undo ]; then
  [ -f "$SNAPSHOT" ] || die "no snapshot at $SNAPSHOT: nothing to undo for $NEWNAME"
  head -1 "$SNAPSHOT" | grep -q "^# serial $TARGET\$" || die "$SNAPSHOT was made for a different phone; refusing"
  echo "undoing from $SNAPSHOT (newest change first)"
  while IFS= read -r line; do
    set -- $line
    case "$1" in
      setting) if [ "$4" = null ]; then SH settings delete "$2" "$3" >/dev/null; else SH settings put "$2" "$3" "$4" >/dev/null; fi
               say restored "setting $2 $3 -> $4" ;;
      pkg) SH pm enable "$2" >/dev/null; say restored "enabled $2" ;;
      appop) SH cmd appops set "$2" "$3" "$4" >/dev/null; say restored "$2 $3 -> $4" ;;
      datasaver) SH cmd netpolicy set restrict-background "$2" >/dev/null; say restored "Data Saver -> $2" ;;
      bgwhitelist) SH cmd netpolicy remove restrict-background-whitelist "$2" >/dev/null; say restored "uid $2 removed from Data Saver whitelist" ;;
      idle) SH dumpsys deviceidle whitelist "-$2" >/dev/null; say restored "$2 removed from the Doze whitelist" ;;
      locprov) SH settings put secure location_providers_allowed "-$2" >/dev/null; say restored "location provider $2 removed again" ;;
      nfc) [ "$2" = on ] && SH svc nfc enable >/dev/null; say restored "NFC -> $2" ;;
    esac
  done < <(grep -v '^#' "$SNAPSHOT" | tac)
  mv "$SNAPSHOT" "$SNAPSHOT.undone-$(date +%Y%m%d-%H%M%S)"
  echo "done. (snapshot kept as $SNAPSHOT.undone-*)"
  exit 0
fi

# ---- the steps ----------------------------------------------------------------------------------------------------------------
# Wake the screen: some commands are quieter, and the operator should see the phone. Never fails the run.
if [ "$MODE" = apply ] && ! SH dumpsys power | grep -q "mWakefulness=Awake"; then SH input keyevent KEYCODE_WAKEUP >/dev/null; fi
refresh_packages

echo "== apps"
# Version of an APK on disk (Gradle's output-metadata.json beside it) and of the copy on the phone; empty if unknown.
apk_version() { sed -n 's/.*"versionCode": *\([0-9]*\).*/\1/p' "$(dirname "$1")/output-metadata.json" 2>/dev/null | head -1; }
installed_version() { SH dumpsys package "$1" | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -1; }
install_apk() {   # $1 = package, $2 = its APK, $3 = description
  need_change "$3" || return
  local out; out="$(timeout 300 adb -s "$TARGET" install -r -g "$2" </dev/null 2>&1 | tr -d '\r' | tail -3)"
  refresh_packages
  if grep -q Success <<<"$out" && has_pkg "$1"; then done_change "$3 (now version $(installed_version "$1"))"
  elif grep -q INSTALL_FAILED_UPDATE_INCOMPATIBLE <<<"$out"; then
    fail_change "$3" "signed with a different key from the copy on the phone, so Android refuses to replace it. If this is the old debug-signed app under the release name, uninstall it once by hand (loses its data on this phone): adb -s $TARGET uninstall $1"
  else fail_change "$3" "$out"; fi
}
install_app() {   # $1 = package
  local pkg="$1" apk apkv havev; apk="$(apk_of "$1")"
  if [ ! -f "$apk" ]; then
    if has_pkg "$pkg"; then say note "no APK at $apk, so the installed $pkg (version $(installed_version "$pkg")) is left as it is"
    elif [ "$pkg" = "$APP_PKG_RELEASE" ]; then
      if [ -f "$(dirname "$apk")/app-release-unsigned.apk" ]; then say note "$pkg is not installed and only an UNSIGNED release APK exists (it cannot be installed): add keystore.properties, see docs/release-signing.md"
      else say note "$pkg is not installed and there is no APK at $apk (./gradlew assembleRelease, needs keystore.properties)"; fi
    else fail "$pkg is not installed and there is no APK at $apk (run ./gradlew assembleDebug, or pass --apk-debug)"; fi
    return
  fi
  apkv="$(apk_version "$apk")"
  if ! has_pkg "$pkg"; then install_apk "$pkg" "$apk" "install $pkg (APK version ${apkv:-unknown}) from $apk"; return; fi
  havev="$(installed_version "$pkg")"
  if [ -z "$apkv" ]; then ok_already "$pkg installed (version $havev; the APK's version is unreadable, so not reinstalled)"
  elif [ "$havev" = "$apkv" ]; then ok_already "$pkg installed, version $havev = the APK"
  elif [ "${havev:-0}" -gt "$apkv" ]; then say note "$pkg on the phone (version $havev) is newer than the APK ($apkv); not downgrading"; ok_already "$pkg installed"
  else install_apk "$pkg" "$apk" "update $pkg from version $havev to $apkv"; fi
}
for pkg in "${APP_PKGS[@]}"; do install_app "$pkg"; done
APP_INSTALLED=()
for pkg in "${APP_PKGS[@]}"; do
  if has_pkg "$pkg"; then APP_INSTALLED+=("$pkg")
  else echo "  warning: $pkg is not installed on this phone; the steps that name it are skipped$([ "$MODE" = dry ] && echo " (in a dry run; --apply installs it first, then runs them)")"; fi
done

echo "== name"
ensure_setting global device_name "$NEWNAME" "Samsung device name"
ensure_setting secure bluetooth_name "$NEWNAME" "Bluetooth name (shown to other phones after Bluetooth next restarts)"

echo "== developer mode, adb, side-loading"
ensure_setting global development_settings_enabled 1 "developer options"
ensure_setting global adb_enabled 1 "USB debugging"
ensure_setting global stay_on_while_plugged_in 3 "stay awake while on USB/AC"
ensure_setting secure install_non_market_apps 1 "unknown sources (legacy switch)"
ensure_setting global verifier_verify_adb_installs 0 "Play Protect: don't scan adb installs"
ensure_setting global package_verifier_enable 0 "package verifier"
# The apps themselves too, so a downloaded update (Options > Software update) opens Android's installer without a trip to Settings.
for p in "${SIDELOAD_INSTALLERS[@]}" "${APP_INSTALLED[@]}"; do ensure_appop "$p" REQUEST_INSTALL_PACKAGES allow; done

echo "== clock"
# A race phone must keep a time of day that is synced to a time server. Android does that itself (NetworkTimeUpdateService asks an NTP
# server when the network comes up and once a day, and the carrier's NITZ time also sets it) as long as "Automatic date and time" is
# on. Nothing this script disables is part of that, but a phone that came with it off keeps whatever its drifting clock says, so it is
# switched on here. Android only steps the clock when it is MORE than 5 s out (TimeErrorThresholdMs in `dumpsys
# network_time_update_service`), and adb cannot set the clock (no root), so a few seconds of error is normal and cannot be removed from
# here. What this step can do honestly is measure: the phone's clock against this PC's, which is itself only trusted when timedatectl
# says it is NTP-synced, and Android's own NTP cache age.
ensure_setting global auto_time 1 "automatic date and time (network time)"
ensure_setting global auto_time_zone 1 "automatic time zone"
CLOCK_MAX_SKEW_S=5       # Android's own tolerance: more than this means the phone is not syncing at all
NTP_MAX_AGE_H=48         # Android polls once a day; two days without an NTP fix means it cannot reach a time server
if [ "$(timedatectl show -p NTPSynchronized --value 2>/dev/null)" = yes ]; then
  T0="$(date +%s.%N)"; PHONE_T="$(SH date +%s.%N)"; T1="$(date +%s.%N)"
  # skew = phone - PC at the midpoint of the adb round trip; the round trip is the measurement's own uncertainty
  SKEW="$(awk -v a="$T0" -v b="$T1" -v p="$PHONE_T" 'BEGIN { if (p+0 == 0) { print "?"; exit } printf "%.1f %.1f", p-(a+b)/2, (b-a)/2 }')"
  if [ "$SKEW" = "?" ]; then say NOTE "could not read the phone's clock"
  else
    read -r SK RT <<<"$SKEW"
    if awk -v k="$SK" -v m="$CLOCK_MAX_SKEW_S" 'BEGIN { exit !((k<0?-k:k) <= m) }'; then ok_already "clock within ${CLOCK_MAX_SKEW_S}s of this PC (phone minus PC = ${SK}s, +/-${RT}s)"
    elif [ "$MODE" = dry ]; then say NOTE "clock is ${SK}s out from this PC (more than ${CLOCK_MAX_SKEW_S}s; --apply cannot set it, see the comment in the script)"
    else fail "clock is ${SK}s out from this PC (more than ${CLOCK_MAX_SKEW_S}s: it is not syncing; Settings > General management > Date and time, check the network)"; fi
  fi
else
  say NOTE "this PC's clock is not NTP-synced (timedatectl), so the phone's clock was not compared with it"
fi
NTP_AGE_MS="$(SH dumpsys network_time_update_service | sed -n 's/^NTP cache age: *\([0-9]*\).*/\1/p' | head -1)"
if [ -z "$NTP_AGE_MS" ]; then say NOTE "no NTP fix reported since boot (the phone may be offline, or this firmware does not report it)"
elif [ "$NTP_AGE_MS" -le $((NTP_MAX_AGE_H*3600000)) ]; then ok_already "last NTP time fix $((NTP_AGE_MS/3600000)) h ago"
elif [ "$MODE" = check ]; then fail "last NTP time fix was $((NTP_AGE_MS/3600000)) h ago (more than ${NTP_MAX_AGE_H} h): no route to a time server?"
else say NOTE "last NTP time fix was $((NTP_AGE_MS/3600000)) h ago: check the phone can reach the internet"; fi

echo "== radios and scanning"
NFC_STATE="$(SH dumpsys nfc | sed -n 's/^State: *//p' | head -1)"
if [ "$NFC_STATE" = off ] || [ -z "$NFC_STATE" ]; then ok_already "NFC off (state '${NFC_STATE:-unknown, NFC package disabled}')"
elif need_change "turn NFC off (state '$NFC_STATE')"; then
  snap "nfc on"; SH svc nfc disable >/dev/null; sleep 1
  [ "$(SH dumpsys nfc | sed -n 's/^State: *//p' | head -1)" = off ] && done_change "NFC off" || fail_change "NFC off" "still on"
fi
ensure_setting global wifi_scan_always_enabled 0 "Wi-Fi scanning while Wi-Fi is off"
# Location must stay usable: BLE scanning on this Android version needs it, and the app is to read a GPS position from time to time. The
# GPS provider and the network provider must both be allowed (Settings > Location "High accuracy"; "Battery saving" would be network
# only, which is no GPS fix at all). Unlike Bluetooth, adb can switch a provider on (`settings put secure location_providers_allowed +gps`,
# tried on a phone, and put back), so this one is fixed rather than just reported. The location packages themselves are on the keep-list.
LOC="$(get_setting secure location_providers_allowed)"
for prov in gps network; do
  case ",$LOC," in
    *",$prov,"*) ok_already "location provider $prov allowed" ;;
    *) if need_change "allow location provider $prov (allowed now: '${LOC:-none}')"; then
         snap "locprov $prov"   # (undo is "-$prov": a plain `settings put` of the old list is ignored for this key)
         SH settings put secure location_providers_allowed "+$prov" >/dev/null
         LOC="$(get_setting secure location_providers_allowed)"
         case ",$LOC," in *",$prov,"*) done_change "location provider $prov allowed" ;; *) fail_change "location provider $prov" "did not stick (allowed: '${LOC:-none}')" ;; esac
       fi ;;
  esac
done
# Bluetooth, and Android's "Bluetooth scanning while Bluetooth is off" switch, are deliberately NOT changed. Changing that switch makes
# Android shut Bluetooth down, and adb cannot bring it back: on Android 9 the shell user has no BLUETOOTH_ADMIN permission, so
# `svc bluetooth enable` quietly does nothing. A phone whose Bluetooth was only on because a Samsung service had asked for it at boot
# (beaconmanager) was left with Bluetooth off by an earlier version of this script. The app needs Bluetooth, so this step only reports
# whether it is on.
bt_state() { SH dumpsys bluetooth_manager | sed -n 's/^  state: *\([A-Z_]*\).*/\1/p' | tr '\n' ' ' | awk '{print $1}'; }
BT="$(bt_state)"
if [ "$BT" = ON ]; then ok_already "Bluetooth on"
elif [ "$MODE" = check ]; then fail "Bluetooth is $BT: switch it on in Settings > Connections (adb cannot)"
else say NOTE "Bluetooth is $BT: switch it on in Settings > Connections (adb cannot; the app needs it)"; fi

echo "== disable packages"
for p in "${DISABLE[@]}"; do ensure_disabled "$p"; done
# Android accepts the command for some packages and then switches them straight back on (Knox's "Workspace", WebView): look again a
# few seconds later so "changed" is only ever reported for a package that stayed disabled.
if [ "$MODE" = apply ] && [ "${#JUST_DISABLED[@]}" -gt 0 ]; then
  sleep 3; refresh_packages
  for p in "${JUST_DISABLED[@]}"; do
    if is_enabled "$p"; then
      CHANGED=$((CHANGED-1)); DISABLED_NOW=$((DISABLED_NOW-1))
      fail_change "disable $p" "Android switched it back on within seconds, so it cannot be kept disabled: take it off the DISABLE list"
    fi
  done
fi
[ "$MODE" = apply ] && refresh_packages

echo "== background restrictions"
DS="$(SH cmd netpolicy get restrict-background | sed -n 's/^Restrict background status: *//p')"
if [ "$DS" = enabled ]; then ok_already "Data Saver on"
elif need_change "turn Data Saver on (was '$DS')"; then
  snap "datasaver $([ "$DS" = enabled ] && echo true || echo false)"
  SH cmd netpolicy set restrict-background true >/dev/null
  [ "$(SH cmd netpolicy get restrict-background | sed -n 's/^Restrict background status: *//p')" = enabled ] && done_change "Data Saver on" || fail_change "Data Saver" "did not turn on"
fi
for APP_PKG in "${APP_INSTALLED[@]}"; do
  UID_APP="$(SH cmd package list packages -U "$APP_PKG" | sed -n "s/^package:$APP_PKG uid:\([0-9]*\).*/\1/p" | head -1)"
  if [ -z "$UID_APP" ]; then fail_change "find the uid of $APP_PKG" "not reported by pm"
  elif SH cmd netpolicy list restrict-background-whitelist | grep -qw "$UID_APP"; then ok_already "$APP_PKG (uid $UID_APP) exempt from Data Saver"
  elif need_change "exempt $APP_PKG (uid $UID_APP) from Data Saver"; then
    snap "bgwhitelist $UID_APP"; SH cmd netpolicy add restrict-background-whitelist "$UID_APP" >/dev/null
    SH cmd netpolicy list restrict-background-whitelist | grep -qw "$UID_APP" && done_change "$APP_PKG exempt from Data Saver" || fail_change "Data Saver whitelist" "did not stick"
  fi
  if SH dumpsys deviceidle whitelist | grep -q ",$APP_PKG,"; then ok_already "$APP_PKG on the Doze whitelist"
  elif need_change "put $APP_PKG on the Doze whitelist"; then
    snap "idle $APP_PKG"; SH dumpsys deviceidle whitelist "+$APP_PKG" >/dev/null
    SH dumpsys deviceidle whitelist | grep -q ",$APP_PKG," && done_change "$APP_PKG on the Doze whitelist" || fail_change "Doze whitelist" "did not stick"
  fi
done

# Everything still enabled that is an ordinary app (uid >= 10000) and not protected may not run in the background. System-uid
# components and the protected list are left alone. Reported in the dry run so the list can be reviewed before --apply.
RESTRICT=()
while read -r pkg uid; do
  [ -n "$pkg" ] && [ "${uid:-0}" -ge 10000 ] 2>/dev/null || continue
  is_enabled "$pkg" || continue
  is_protected "$pkg" && continue
  in_disable_list "$pkg" && continue   # (dry run: it is about to be disabled, so it is not "left")
  RESTRICT+=("$pkg")
done < <(SH cmd package list packages -U | sed -n 's/^package:\([^ ]*\) uid:\([0-9]*\).*/\1 \2/p')
echo "  ${#RESTRICT[@]} other enabled app(s) to keep out of the background:"
for p in "${RESTRICT[@]}"; do
  ensure_appop "$p" RUN_IN_BACKGROUND deny
  ensure_appop "$p" RUN_ANY_IN_BACKGROUND deny
done

echo "== home screen"
# A disabled app's shortcut stays on the home screen as a dead icon, and its widgets as empty boxes. Android has no adb way to edit the
# layout, but clearing the launcher's own data resets it to the factory layout, which leaves out every disabled app. That also removes
# this app's own home shortcut: put it back by hand (long-press its icon in the app tray, "Add to Home"). Only done when this run
# actually disabled something, so re-running --apply never wipes a home screen you have since arranged.
if [ "$MODE" = apply ] && [ "$DISABLED_NOW" -gt 0 ]; then
  SH am force-stop com.sec.android.app.launcher >/dev/null
  if SH pm clear com.sec.android.app.launcher | grep -q Success; then
    done_change "home screen reset to the factory layout (add this app back with long-press > Add to Home)"
  else fail_change "home screen reset" "pm clear failed"; fi
  sleep 3; SH input keyevent KEYCODE_HOME >/dev/null
fi
ICONS="$(SH pm query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER | sed -n 's|^ *\([a-zA-Z0-9_.]*\)/.*|\1|p' | sort -u)"
STRAGGLERS=""
for p in $ICONS; do
  keep=0; for a in "${ALLOWED_ICONS[@]}"; do [ "$p" = "$a" ] && keep=1; done
  in_disable_list "$p" && keep=1   # (dry run: about to be disabled, so its icon is about to go)
  [ "$keep" -eq 0 ] && [ "$p" != com.sec.android.app.launcher ] && STRAGGLERS="$STRAGGLERS $p"
done
if [ -z "$STRAGGLERS" ]; then ok_already "no launcher icons other than the app(s) and Settings"
elif [ "$MODE" = check ]; then fail "launcher icons still present:$STRAGGLERS"
else fail "launcher icons that will still be on the home screen:$STRAGGLERS"; fi

# ---- summary ------------------------------------------------------------------------------------------------------------------
echo
echo "summary for $NEWNAME: changed $CHANGED, already $ALREADY, absent $ABSENT, would $WOULD, failed $FAILED"
if [ "$FAILED" -gt 0 ]; then
  echo "failed ($FAILED):"
  n=0; for f in "${FAILS[@]}"; do n=$((n+1)); printf '  %2d. %s\n' "$n" "$f"; done
fi
[ "$MODE" = apply ] && [ "$CHANGED" -gt 0 ] && echo "snapshot: $SNAPSHOT (use --undo to reverse)"
[ "$MODE" = apply ] && echo "now: re-run with --check, then reboot and --check again; then do the manual steps listed under AFTER --apply in --help (the home screen needs this app added back)."
[ "$FAILED" -eq 0 ]
