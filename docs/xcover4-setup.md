# Samsung XCover 4 lock-down

The race phones (SM-G390F, Android 9 / API 28) only ever run this app, on **data-only SIMs** (no calls, no texts). The aim is as
little network and Bluetooth chatter and battery drain from anything else as possible, and a home screen with just this app.
`scripts/lockdown-xcover4.sh` does everything adb can do; this page says what it does, why that is safe, what it cannot do, and the
steps left for a person.

## Running it

```
scripts/lockdown-xcover4.sh                                      # no arguments: this help, then the connected phones (--list: just the phones)
adb devices                                                      # (the plain adb list: serials only)
scripts/lockdown-xcover4.sh --target SERIAL --number 02          # dry run: lists what would change, changes nothing
scripts/lockdown-xcover4.sh --target SERIAL --number 02 --apply
scripts/lockdown-xcover4.sh --target SERIAL --number 02 --check  # read-only PASS/FAIL per item, exit 1 on any FAIL
scripts/lockdown-xcover4.sh --target SERIAL --number 02 --undo   # put back what --apply changed
```

Build the apps first (`./gradlew assembleDebug assembleRelease`): `--apply` installs both (see below). `--apk-debug [PATH]` and
`--apk-release [PATH]` name a different APK; with no path (or without the option) the defaults `app/build/outputs/apk/debug/app-debug.apk`
and `app/build/outputs/apk/release/app-release.apk` are used. The release APK exists only once `keystore.properties` does
([release-signing.md](release-signing.md)); without it the script just notes that the release app was not installed.

- With no arguments the script prints its help and then lists every connected phone, read-only (`--list` prints just the list): serial, adb state, model, the phone's own name, the
  version of each app installed (release, debug), the app's own device name (e.g. wily-wren), and whether the lock-down is applied (`yes` / `partial` / `no`). The new
  phone is the one not yet named `RM##` and not fully locked down. The app's name is read from the debug build's settings (`run-as`), printing nothing else from that file;
  it is read from whichever installed build is debuggable (the debug build; a release build cannot be read) and shows `(not set yet)`
  before the app has chosen a name.
- `--target` and `--number` are always required. There is no "all phones" mode: one phone per run. `--target` may be any part of the
  serial (say the last four characters) provided exactly one connected phone contains it; an ambiguous or unmatched fragment is
  refused with the candidates listed.
- `--number NN` (two digits) renames the phone `RM<NN>` (Samsung device name and Bluetooth name). The app's own two-word device name
  (e.g. "wily-wren") is a separate setting inside the app and is not changed. A phone already called `RM<other number>` is refused
  (usually a wrong `--number` or `--target`) unless you add `--rename`; `--check` and `--undo` are not affected.
- It assumes nothing about the phone: it reads each value first and acts only on the difference, skips packages the firmware does not
  have, and refuses another model or Android version unless `--force`.
- **The apps:** the release build (`mobile.racemaster`) and the debug build (`mobile.racemaster.debug`, orange icon) are two different
  apps: a debug-signed APK can never update a release-signed one, so the app's own Software update (Options) updates each only to its
  own kind. `--apply` installs each (`adb install -r -g`: keeps its data, grants the permissions it declares) if it is missing from the
  phone or older than its APK; the same version is left alone and a newer one on the phone is never downgraded. The APK's version comes
  from the `output-metadata.json` Gradle writes beside it. The script never builds, and `--undo` never uninstalls either app. A debug
  APK that is missing while the debug app is not installed is a FAIL; a missing or unsigned release APK is only noted. Every per-app
  step (Data Saver exemption, Doze whitelist, never-disabled, launcher icon, "install unknown apps") covers both apps. Launch only one
  of the two on a phone at a time: both would use Bluetooth, the local server port and the battery.
- **One-off migration:** a phone installed before the split has the *debug-signed* app under the release name (`mobile.racemaster`).
  Android refuses to install the release build over it; the script reports that and the command, and never uninstalls anything
  itself: `adb -s SERIAL uninstall mobile.racemaster` (this loses that app's data on that phone: its login and device name), then
  `--apply` again.
- Every change `--apply` makes is first appended to `lockdown-state/RM<NN>.txt` (git-ignored; it holds the adb serial). `--undo`
  replays it newest-first. Packages are **disabled** (`pm disable-user`), never uninstalled.
- Prerequisite: adb must already work. A phone straight from a factory reset is invisible to adb until USB debugging has been switched
  on by hand, once (there is no way round this). The sequence is in the script's `--help` under "FIRST TIME" and is repeated here:
  1. Get through the setup wizard to the home screen, skipping everything you can (Wi-Fi, accounts, backup).
  2. Settings > About phone > Software information > tap **Build number** 7 times (enter the PIN if asked).
  3. Settings > **Developer options** (now at the bottom): switch on at the top, turn **USB debugging** on, confirm.
  4. Plug in with a data cable, straight into the PC. If `adb devices` lists nothing, pull down the shade, tap the USB notification and
     choose "Transferring files".
  5. `adb devices` shows the phone as `unauthorized`: on the phone tick "Always allow from this computer" and tap **Allow**.
     (No prompt: re-plug, or Developer options > Revoke USB debugging authorizations, then re-plug.)
  6. `adb devices` shows `device`; run the script. From then on it keeps developer options and USB debugging on itself.
  Nothing listed at all: another cable or port, `adb kill-server && adb start-server`; on Linux, "no permissions" means the Android udev
  rules are missing (e.g. the `android-udev` package).
- After `--apply`: run `--check`, reboot the phone, run `--check` again. (Done on wily-wren: all items persisted.)

## What it changes

Each group below gives what changes, then why.

- **Name**
  - Change: `device_name` and `bluetooth_name` are set to `RM<NN>`.
  - Why: phones are told apart in lists. The Bluetooth name is picked up when Bluetooth next restarts.
- **Developer / side-loading**
  - Change: developer options and USB debugging on; stay-awake on USB/AC; the legacy "unknown sources" switch on; Play Protect
    "verify apps over USB" off; "install unknown apps" granted to My Files, Chrome, Samsung Internet and both Racemaster apps.
  - Why: `adb install` needs none of this. On Android 8+ an on-device install needs a per-app grant, which is what the `appops` line
    gives; the others stop Play Protect scanning or prompting for adb installs.
- **Radios**
  - Change: NFC off; Wi-Fi scanning while Wi-Fi is off, off; the GPS and network location providers made sure to be allowed
    (Settings > Location "High accuracy"). The script only turns a provider on, never off.
  - Why: location must stay usable: BLE scanning needs it and the app is to read a GPS position now and then ("Battery saving"
    mode is network only, which gives no GPS fix; adb can switch the provider back on, so the script does, and `--undo` takes it off
    again). Android Beam goes with NFC. Bluetooth and its "scanning while off" switch are deliberately not touched: changing that switch
    makes Android shut Bluetooth down, which adb cannot undo.
- **Clock**
  - Change: "Automatic date and time" and "Automatic time zone" made sure to be on. Nothing is disabled that takes part in time sync.
  - Check: the phone's clock is compared with this PC's (only when `timedatectl` says the PC is NTP-synced), and Android's own NTP
    record is read. `--check` FAILs if the clock is more than 5 s out, or if the last NTP time fix was more than 48 h ago.
  - Why: Android syncs to a time server itself (when the network comes up and once a day) while "Automatic date and time" is on.
    It only steps the clock when it is **more than 5 s out**, and adb cannot set the clock, so a few seconds of error is normal and
    cannot be fixed from here (the app corrects its own timestamps instead, see `clocksync`: it measures each phone's offset from the
    server on every ping, so the script's skew figure is the error the app is meant to work around; not yet verified on the phones). The script reports the measured figure rather than calling the clock "synced". (Seen: three phones
    at +2.7 s, +2.5 s and -0.9 s, each with an NTP fix a few hours old.) (A reboot should make Android take a fresh NTP time, going by Android's source; not tried here.)
- **Packages**
  - Change: an explicit named list is disabled (see `DISABLE` in the script):
    - Google, Microsoft, Facebook (including Instagram and Messenger), Skype, carrier preloads such as My EE;
    - Samsung consumer apps, including Device care;
    - dialer, messaging, contacts, email;
    - updaters, and NFC;
    - Samsung sharing, beacon, geofence, find-my-phone and push services.
  - Why: fewer background services, less network and BLE chatter, and a phone that cannot change under you mid-race.
- **Background**
  - Change: Data Saver on; both Racemaster apps exempt from it and on the Doze whitelist; every other enabled ordinary app denied
    `RUN_IN_BACKGROUND` / `RUN_ANY_IN_BACKGROUND`.
  - Why: see the limits below.
- **Home screen**
  - Change: the launcher's data is cleared, only when the run disabled something, so the layout resets without dead icons or widgets.
  - Why: see "Manual steps".

## Never disabled (the keep-list, `PROTECT_*` in the script)

The script aborts if its own `DISABLE` list ever contains one of these, and never background-restricts them.

- This app, `android`, the system UI, Settings, the launcher, the keyboard, the package installer, the shell.
- **Telephony** (`com.android.phone`, telecom, incallui, carrier config, MMS service, IMS, providers): the data SIM needs them even
  with no calls or texts.
- **Bluetooth, location** (`com.android.bluetooth`, `com.android.location.fused`, `com.samsung.android.location`,
  `com.sec.location.nsflp2`, Google Play services): BLE scanning on API 28 needs location, the app's scan results need the stack, and
  these are what GPS and network positioning run on, so a future GPS read in the app needs nothing more disabled or protected. The app
  already declares `ACCESS_FINE_LOCATION` (granted by the `adb install -g`); API 28 has no separate background-location permission.
- **Text-to-speech** (`com.google.android.tts`, `com.samsung.SMT`): `BibSpeaker` speaks each bib.
- **WebView**: Android insists on one provider and re-enables it itself once Chrome is disabled.
- **Knox / MDM** components and the content providers.

## What adb cannot do (be honest about these)

- **Data Saver only limits metered networks** (mobile data, or Wi-Fi marked metered). Android 9 has no adb firewall for ordinary
  Wi-Fi. What actually stops other apps' background network use is disabling them and denying them background running.
- It cannot remove the Google or Samsung accounts, switch off Samsung's own software-update setting, or edit the home screen layout.
- Disabling an app with `pm` is refused for a few protected Samsung components (the script drops those from its list; the theme
  engine was one).

## Manual steps (per phone)

1. Settings > Accounts: remove the Google and Samsung accounts (stops sync traffic).
2. Settings > Software update: auto download off (the updater packages are disabled, but the setting is the tidy half).
3. Put the app back on the home screen: after `--apply` the home screen is empty. Swipe up for the app tray, long-press the app
   you will run (normally the release one; the debug one has the orange icon), **Add to Home**. (Doing it by script would be tapping hard-coded screen coordinates; not worth the fragility.)
4. Screen timeout and brightness to taste.
5. Settings > Connections: **switch Bluetooth on** (adb cannot: on Android 9 the shell has no Bluetooth permission, and `--apply`
   leaves it as it found it, so a phone that came with it off still has it off; `--check` fails until it is on). Leave Wi-Fi and
   Location on too.

## Known consequences

- Device care (`com.samsung.android.lool`) is disabled: Settings' Battery, Battery saver, Apps and Storage pages still open, but Settings' own "Device care" entry no longer works. (Tested on RM04.)
- Knox's "Workspace" (`com.samsung.android.knox.containeragent`, listed in Settings > Apps) cannot be disabled: Android switches it back on within a fraction of a second. It has no launcher icon, so it is left alone. The script re-checks a few seconds after disabling and reports a FAIL for any package Android re-enables, rather than calling it changed.

- With Chrome, Samsung Internet and My Files disabled, an APK can only be installed over adb, or by the app's own Software update,
  for which `--apply` grants each app "install unknown apps". Re-enable one
  (`adb shell pm enable <package>`) if a phone ever needs to side-load on its own; the install grant is already in place.
- With the dialer, messaging and contacts disabled the phone cannot call or text at all. The phones are meant to have data-only SIMs.
- Samsung's "Finder search" box remains at the top of the app tray.
