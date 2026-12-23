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

Build the app first (`./gradlew assembleDebug`): `--apply` installs it (see below). `--apk [PATH]` names a different APK; with no path
(or no `--apk` at all) the default `app/build/outputs/apk/debug/app-debug.apk` is used.

- With no arguments the script prints its help and then lists every connected phone, read-only (`--list` prints just the list): serial, adb state, model, the phone's own name, whether this
  app is installed and its own device name (e.g. wily-wren), and whether the lock-down is applied (`yes` / `partial` / `no`). The new
  phone is the one not yet named `RM##` and not fully locked down. The app's name is read from the debug build's settings (`run-as`), printing nothing else from that file;
  it shows `?` for a build that is not debuggable and `(not set yet)` before the app has chosen a name.
- `--target` and `--number` are always required. There is no "all phones" mode: one phone per run. `--target` may be any part of the
  serial (say the last four characters) provided exactly one connected phone contains it; an ambiguous or unmatched fragment is
  refused with the candidates listed.
- `--number NN` (two digits) renames the phone `RM<NN>` (Samsung device name and Bluetooth name). The app's own two-word device name
  (e.g. "wily-wren") is a separate setting inside the app and is not changed. A phone already called `RM<other number>` is refused
  (usually a wrong `--number` or `--target`) unless you add `--rename`; `--check` and `--undo` are not affected.
- It assumes nothing about the phone: it reads each value first and acts only on the difference, skips packages the firmware does not
  have, and refuses another model or Android version unless `--force`.
- **The app:** `--apply` first installs this app (`adb install -r -g`: keeps its data, grants the permissions it declares) if it is
  missing from the phone or older than the APK; the same version is left alone and a newer one on the phone is never downgraded. The
  APK's version comes from the `output-metadata.json` Gradle writes beside it. The script never builds, and `--undo` never uninstalls the
  app. With no APK on disk and no app on the phone, `--check` and `--apply` report a FAIL. A dry run only says "would install".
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

| Group | Change | Why |
|---|---|---|
| Name | `device_name`, `bluetooth_name` = `RM<NN>` | Phones are told apart in lists. The Bluetooth name is picked up when Bluetooth next restarts. |
| Developer / side-loading | developer options and USB debugging on; stay-awake on USB/AC; legacy "unknown sources" on; Play Protect "verify apps over USB" off; "install unknown apps" granted to My Files, Chrome and Samsung Internet | `adb install` needs none of this. On Android 8+ an on-device install needs a per-app grant, which is what the `appops` line gives; the others stop Play Protect scanning or prompting for adb installs. |
| Radios | NFC off; Wi-Fi scanning while Wi-Fi is off, off | Android Beam goes with NFC. Bluetooth and its "scanning while off" switch are deliberately not touched: changing that switch makes Android shut Bluetooth down, which adb cannot undo. |
| Packages | an explicit named list disabled (see `DISABLE` in the script): Google, Microsoft, Facebook, Skype and Samsung consumer apps; dialer, messaging, contacts, email; updaters; NFC; Samsung sharing, beacon, geofence, find-my-phone and push services | Fewer background services, network and BLE chatter; a phone that cannot change under you mid-race. |
| Background | Data Saver on, this app exempt and on the Doze whitelist; every other enabled ordinary app denied `RUN_IN_BACKGROUND` / `RUN_ANY_IN_BACKGROUND` | See the limits below. |
| Home screen | launcher data cleared (only when the run disabled something) so the layout resets without dead icons or widgets | See "Manual steps". |

## Never disabled (the keep-list, `PROTECT_*` in the script)

The script aborts if its own `DISABLE` list ever contains one of these, and never background-restricts them.

- This app, `android`, the system UI, Settings, the launcher, the keyboard, the package installer, the shell.
- **Telephony** (`com.android.phone`, telecom, incallui, carrier config, MMS service, IMS, providers): the data SIM needs them even
  with no calls or texts.
- **Bluetooth, location** (`com.android.bluetooth`, fused and Samsung location, Google Play services): BLE scanning on API 28 needs
  location, and the app's scan results need the stack.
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
3. Put this app back on the home screen: after `--apply` the home screen is empty. Swipe up for the app tray, long-press the app,
   **Add to Home**. (Doing it by script would be tapping hard-coded screen coordinates; not worth the fragility.)
4. Screen timeout and brightness to taste.
5. Settings > Connections: **switch Bluetooth on** (adb cannot: on Android 9 the shell has no Bluetooth permission, and `--apply`
   leaves it as it found it, so a phone that came with it off still has it off; `--check` fails until it is on). Leave Wi-Fi and
   Location on too.

## Known consequences

- With Chrome, Samsung Internet and My Files disabled, an APK can only be installed over adb. Re-enable one
  (`adb shell pm enable <package>`) if a phone ever needs to side-load on its own; the install grant is already in place.
- With the dialer, messaging and contacts disabled the phone cannot call or text at all. The phones are meant to have data-only SIMs.
- Samsung's "Finder search" box remains at the top of the app tray.
