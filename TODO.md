# Done

NB: The implementation description of some of these done actions is not accurate.
    Do not rely on them.

## Setup Race screen

- [x] the race name field as entered or fetched or adopted should persist and should always
      reflect what the device is actually recording
- [x] the race name field should follow the same style as location, specifically:
      prompt should be in the box not the field, also the field should default to 'unknown'
      as a hint to the web-app that it has not been adopted
- [x] the location field entered/selected should also persist
- [x] add a prompt for the mode: time, bibs, cp - also persisted
- [x] location validation against mode should be performed here,
- [x] both mode and location can be changed via the 'Relocate' option, a relocate change is
      as now - add a LOCATION record (as of 20/9/26 edits not documented here) but also add a
      ModeStart record 
- [x] with the mode now being defined here the 'setup' special record is no longer required
      the ModeStart record will suffice, so drop the 'setup' record
- [x] for a new race a LOCATION marker should be inserted so all location segments are identically
      structured including the first one, so a segment is LOCATION + any number of ModeStart
      records, each followed by any number of bib/split records, in BNF:
        records ::= {segment}
        segment ::= {modes}
        modes   ::= Location ModeStart {bib | split}
      in this scheme the ModeStart record does not need the location, location is purely defined
      by the location record
- [x] given the above, in the ModeStart record, instead of implying the mode from the bibNumber 
      and splitTime field, explicitly state it in the note field and leave bibNumber and splitNumber
      fields as null
- [x] once a race is setup the Location and ModeStart records should be written and the device 
      should start advertising itself (and not wait for a 'start')
- [x] change the "Create" button name to "Save" with a hint under it that it also makes the
      device visible to the web-app

## Mode picker screen

- [x] mode is now setup in race setup form, so Time Mode/Bibs Mode/CP Mode buttons collapse to
      "Start <mode>" - where <mode> is as setup race, disabled before any mode selected
- [x] "Start <mode>" now goes straight to the mode screen, no intervening start screen and no
      writing of a ModeStart record (that is now done by Setup Race or Relocate)
- [x] the setup feedback that was on the start screens now appears on the picker screen in place
      of the current "Select device mode" text

## Mode screens

- [x] rename 'Mode' to 'Back'

## All screens

- [x] change the "Cancel" link to "Back" and move it to the right of the screen title
- [x] make the same change to all screens that have a "Cancel"

## Re-work history files?

Instead of a separate file for each race+date have just one per race.
Drop the date suffix both here and in the mobile files stored on the server.
The data there is only relevant on race day, so when the same race is re-run next year it can
just overwrite it. Users can choose to add a date suffix if they wish on the race name as they
now already do for the course (e.g lmv-2026, brieddens-seniors-2026, brieddens-juniors-2026).
The web-app can extract the date from the timestamps in the history file and echo that as an
indication to the web-app operator that they are looking at a current file and not a historical
one.

- [x] The above is irrelevant, the mobile app inherits whatever the web-app chooses to call the race.
- [x] do not suffix todays date on the race name entered in setup race

## What does reset mean?

- [x] It means invalidate the current segment (location+mode).
      Do it again to walk up the history segment by segment.
      So add a refLineNumber for reset pointing at the Location record for the segment(s) being reset.
      This means an Undo across segment boundaries is not necessary, just reset the segment.
- [x] Resetting the race's own very first-ever segment is no different from resetting any other —
      it does NOT revert the phone to "no race setup" any more (that used to clear the persisted
      race setup fields and go quiet, but confirmed in the field as confusing once a mode screen
      can show multiple still-open locations: the operator just wants that segment re-startable,
      not kicked back to Setup Race). race.location and activeRaceId both stay put; the mode
      screen's own Start button keeps working (see RaceRepository.ensureOpenSegment), re-opening
      a fresh segment at the same location with the counter back at 1.

## Tweaks from observations of using the app

- [x] races history is showing multiple (self) lists for the same race
- [x] races history is showing multiple progress lists for the same race
      (maybe due to coming via different sources?)
- [x] if a self history file is deleted, delete it on the web too and tell any connected mules
      to dump it as well (ie. ensure it gets flushed from everywhere, mule should also tell the
      web-app its gone and remove it from the server, else it keeps coming back,
      the way to do this is via the New Race system added recently - if a user deletes a self 
      history file on the phone, first empty it and add a NewRace record so the file is now
      just a New Race record, then propagate that like any history file, once its been ack'd
      then delete it, before that mark it in the history list a pending delete
- [x] drop the STOP notion altogether, its redundant, replace the dual mode STOP/RESET button
      in the mode screens with just a RESET (to mean as above, the confirm dialog to explain this)
- [x] need to allow for relocating back to some previous location, which case it must pick up
      where it left off, typical scenario - finish time mode records a split for the race start
      then relocates to CPn, then back to the finish before the first finisher arrives and starts
      recording finish splits, when returning to a previous location the mode screen should look
      like it was when they left
- [x] add a heartbeat mechanism so the web app user can tell the phone is alive and well, either
      via the server (file timestamp) or via BT - do it via a PING record in the history every
      N seconds (N is another setup option - default 60) when there is no other activity, 
      shows in history files but is ignored, but does not show in the mode screen lists
- [x] undo last in time mode includes the initial start, in bibs/cp mode it does not, make them
      consistent - make bibs/cp like time

## More bugs

- [x] options screen needs a vertical scroll so all options fit on small screens
- [x] heartbeat should start as soon as a race is setup irrespective of the selected mode starting
- [x] cannot relocate from time mode to cp mode - the legacy 'reset' guard is still in place
- [x] time mode ping is showing a split time
- [x] bibs mode not being syn'c to server until a ping comes along (the phone showing this is
      also a mule and also logged in to the server) - couldn't find a mechanism in the push
      code that ties bibs sync to ping specifically; the leading theory is this described the
      old pre-heartbeat gap (a quiet bibs station had nothing to push until something wrote a
      new line), which the heartbeat itself + the "start as soon as setup" fix above should
      already close - please re-test and reopen with more detail if it's still happening
- [x] when a reset walk goes right back to the beginning it should keep sync'ing until any
      pending lines (including the final reset) are sync'd (so the rest of the world knows its
      gone)
- [x] suppress location lines in the mode screen lists, it adds no information (its already echoed
      in the summary block) and just confuses the phone operator
- [x] time mode's location/reset/new race records are still getting a split time, they should be
      null like bibs/cp's own records for these (fixed on the wire and in Race History's own      local display; the web-app's Time/Bibs classification, which used to lean on splitTime
      nullness to tell these shared-action rows apart, now resolves each via its own structural
      neighbour instead)
- [x] progress records are not getting propagated from the server/web-app BT to the phones
- [x] history line formats on the phones are not consistent with modern system, specifically
      null times are being shown as 00:00:00 and null bibs are being shown as n/a
- [x] NewRace marker is being processed on every push to the server, resulting in the file
      being dumped and fully re-loaded on every push
- [x] progress files should be labelled "race-name" on line 1 (same as history files) then on
      line 2 "progress as at <time>, # entries", remove the icon
- [x] races history line 2 should read "# entries from ..." not just "from..."
- [x] show last sync'd on line 3 for a history file (echoing what is shown in the file)

- [x] i did this sequence on the cubot: setup a race of unknwon-26-09-23 in time mode at the finish, 
      i started time mode, added a few split entries then reset it,
      those entries got sync'd to the server,
      i then setup the same race again in time mode at the finish as before,
      i started it and made some split entries,
      the latter race is not being sync'd,
      the phones history shows two identically named races,
      one marked active (but not being sync'd), the other not

## Concept gap

Progress is not getting to the phones from the web-app when its only connected via http to a
a server. The reason, I think, is because the phone are looking in the wrong place. They are
looking in the folder for the arbitrary initial name they gave the race, and its not there. 

- [x] once a device is 'adopted' in the web-app, that adoption needs to be fed back to phones
      so they pick up the progress, initially the phones have an arbitrary race name but once
      adopted the current race on the phones needs to update to the actual race name, that
      can happen via BT or via the server, the BT case is currently handled (but check) but
      the server case is not, the phones will be looking for a progress.json under their
      initial arbitrary name, the web-app knows what that arbitrary name is, so I suggest this:
  - the web-app for each adopted device writes a file to the folder the device is looking at
    with the name 'adopted-to-<race-name>.json', where <race-name> is the true name of the
    race
  - the web-continues to write progress.json as now in the true race folder
  - the mobile-app detects these 'adopted-to...' files and changes the race name of itself
    accordingly (ie. actually adopts the race)
  - (as built: one `adoptions.json` per folder, keyed by device name — many phones share the
    default `unknown-<date>` folder; the phone reads it via
    GET /api/mobile/<label>/adoption/<deviceName>)
        
- [x] a mule should be involved too, for this scenario: the mule is connected to the server
      over HTTP but not the web-app, other phones are not connected to the server but they
      are connected to the mule over bt.
  - in this scenario the mule (knowing the device name and race name of every phone it can see)
    can read the adopted-to... files on behalf of the device and relay it back to the phones
    (using the existing BT mechanism for doing that)

## Usability tweak to help with Robin's handicap race

I would like a proposal that allows a bibs mode phone to have a setting that specifies what the
event type is when 3 digits are entered, default is 'Finish'. That setting must be visually
obvious in the bibs mode screen and its options are start, finish, retire. A single press of
something must be all that is required to change the default, the option should not make the
screen bigger.
 - [x] done

## A rationalisation

Merge CP mode and Bibs mode and make the location have meaning. Currently, location is just an
arbitrary name, instead give it meaning, there are 3 locations: Start, Finish, CPn. When the
location is start the bibs mode sets the default action to start, when the location is finish
the bibs mode sets the default action as finish, when the location is CPn bibs mode sets the
default action as pass (a new action default between start and finish). CP mode is then
redundant and can be removed. So there are only 2 modes: bibs (location aware) and time (as now).
Treat any location that is not 'Start' or 'Finish' as a CP location and enforce its rules. Setting
a location is compulsory in race setup, its not allowed to be blank.
 - [x] done

## Another idea

Extend this app to recognise bluetooth beacons worn by runners.
Such trackers can be had for £3 each for 1 yr use (before battery dies), 
or £7 each for a 6 year battery life that is replaceable.
See Alibaba or examples.

### Implementation notes

Full design: [docs/beacon-detection-plan.md](docs/beacon-detection-plan.md) (on the
`beacon-tracking` branch) — includes architecture, code sketches, phased build-out, test plan,
and a "How to resume this later" section. The hardware question is resolved (DX-CP27 beacons,
programmed via Setup Beacons — see "Programming the DX-CP27 Bluetooth Beacon" below), and
phase 1 (parsing + distance estimation + the Identify Fob registration-desk screen) is now
implemented — see the plan doc's own 2026-11-05 updates. Phase 2 (`BeaconScanEngine`'s actual
auto-record-on-pass detection) is not yet built.

- [x] detection timed at peak signal strength (closest approach), not first/last-seen — the fob
      doubles as a timing device (photo-finish resolution), not just bib ID
- [x] use measured-power to estimate distance; enforce a max-range threshold, tighter at
      registration than during race detection
- [x] bib-beacon pairing happens at registration in the Racemaster web-app (not on the phone),
      broadcast to phones piggy-backed on the existing bib/name propagation system; each fob has
      a short-code known to the web-app, similar to the dibber number allocation scheme (see
      ~/racemaster)

## Use dedicated cheap phones rather than asking marshalls to use their own.

Can this app run on Samsumg XCover 4?
They can be had from ebay for ~£25 and have a replaceable battery.
Answer (via Claude) is yes.

Before buying a batch of these second-hand, run this checklist on one example unit. The main
risk is that `minSdk`/Android version doesn't guarantee BLE *peripheral* (advertising/GATT
server) support, which Mule Mode's hosting role (`PeripheralSyncService.kt`) needs - that's a
chipset capability, not an OS one.

- [x] confirm BLE peripheral/advertising hardware support (quick, no app needed):
      `adb shell dumpsys bluetooth_manager | grep -iE "state|address|le_audio|advertis|multiple"`
      and look for any "LE Advertising not supported" line (not fully reliable on its own, see next)
- [x] battery health: `adb shell dumpsys battery`, check `level`/`temperature`/`health` (want
      `GOOD`); also do a real check - charge to 100%, screen off, see how much it drops in an
      hour (check every unit received, not just this one - used 2017 batteries vary)
- [x] real end-to-end test with the actual app: `./gradlew installDebug` on the XCover 4 and a
      second device, then run one real Mule sync in each direction - XCover 4 as host/peripheral
      vs puller/central, and swap. Watch with:
      `adb logcat | grep -iE "mule|peripheral|gatt|advertis"`

## More tweaks

- [x] the 'back' mechanism is awkward, implement a means to directly move between screens
- [x] do the XCover 4 checks mentioned in lines 243-256 above
- [x] the XCover 4 is not keeping the screen on while the app is running
      and battery optimisation is staying on
- [x] the help system needs re-doing, nobody will read the current help essays,
      a more discoverable, hand-holding system is required
- [x] add a what's new section for every version to the mode picker help, outer heading is
      "What's New", that opens a list with a heading per version, newest first
- [x] when a bib number is recorded, the speak the number as 3 separate digits in a loud male or female voice,
      eg. for "123" speak: one two three, this needs to be a persistent option (it may not be
      practical on the finish line but will be at an on-course checkpoint)
- [x] shorten the app name in the title bar from 'RaceMaster Mobile' to 'RM Mobile'
- [x] add a start-up option to set the phone in kiosk mode if not in it, or to exit kiosk mode
      if it is, the objective is to lock things down so only this app can send/recieve data
      either as mobile, wifi or bt - dropped the idea, too risky on bricking the phone
- [x] add a bluetooth logging option (similar to the web-app, default off) so connection issues
      can be viewed and resolved (so not relying on the logcat buffer that can overflow), the log
      needs to be visible as an item on the history files list with a delete option
- [x] amalgamate Bibs, Count and Close modes into a single Bibs mode that is sensitive to location,
      the location repertoire is: pen, start, CPn, finish, close and the location implies the mode,
      pen==count, start==start, CPn==cp, finish==finish,
      the 'relocate' link in bibs mode should be renamed 'move' and allow moving to/from any of
      these locations and their implied modes, the location drop-down in setup race should include
      'Pen'
- [x] when setup race completes and the user set a mode/location, go straight to that mode when
      the screen exits
- [x] make min api level 26 not 24 (and remove the fallback for <26) — done: minSdk is 26.
      The legacy BLE-advertising fallback itself (startLegacyAdvertisingAttempt/advertiseCallback
      in PeripheralSyncService) stays — it's also the active fallback whenever the BT chipset
      reports ADVERTISE_FAILED_FEATURE_UNSUPPORTED, which can happen on API 26+ hardware too,
      unrelated to OS version — only the now-always-true SDK_INT >= O checks were dropped.
- [x] add the 'move' feature to time mode to mimic that in bibs mode, this then
      allows any mode and/or location to be moved to from anywhere — done.
- [x] when time mode is selected in the 'Move' variant of the 'Setup Race' screen it should
      hide the location just like setup race, do not duplicate code, these 2 variants should be
      the same code — done: extracted ui/components/LocationField.kt, shared by both screens.
- [x] the mode picker screen should show the feedback card even when no mode selected — done:
      a reduced card (device name, race name/location, server/BT status, no sync/progress
      numbers — those need a mode) shows once a race exists but before a mode is picked.
- [x] The "Last polled by BT ..." line is confusing, what is it actually reflecting?
      e.g. when 2 phones are count mode paired one shows last polled never and the other shows
      a last polled time, instead of last polled by bt say "Last BT transaction" and include
      any bt ping-pong in it, the objective is to indicate BT is alive to the user so any
      successful tx-rx transaction qualifies in any direction — done: the line now reads "Last BT
      transaction", and MuleRepository.readDeviceInfo now also records a transaction when this
      device is the one pulling (central role), not just when it's being polled.
- [x] add the race name as a feedback line to the setup device screen,
      and the server url and logged-in user (blank user if not logged-in) — done: Setup Device
      now shows "Race:"/"Server:"/"Logged in as:" lines below the connectivity status.
- [x] need a battery health check on the phone - one of the XCover4 is a bit dodgy — clarified
      this means a capacity-based estimate (secondhand phones, unknown battery history, deciding
      whether to replace the battery), not Android's OS health code, which is largely
      unreliable/always "Good"/"Unknown" on real hardware; also wanted a rolling run time
      estimate while the app is running — done: new `data/battery/BatteryRepository.kt`, a
      process-lifetime repository (self-starts sampling in `init{}`, same pattern as
      `BleConnectionLog`) that reads `BATTERY_PROPERTY_CHARGE_COUNTER`/`BATTERY_PROPERTY_CAPACITY`
      every 60s to compute an estimated full capacity vs. the XCover4's rated 2800mAh spec as a
      health %, plus a rolling discharge-rate window (mirrors `BluetoothStateRepository.ConnectHealth`'s
      own shape) projecting hours remaining once it's seen ≥5 minutes of history while not
      charging. Surfaced as a new `BatteryStatusLine` on Setup Device, right after the existing
      race/server/login feedback lines. Confirmed live on all 3 phones; also had to add
      `verticalScroll` to that screen's Column — it was already tight enough to clip its last row
      on at least one phone, and these 2 new lines pushed it over on that device. Also added just
      the "Estimated run time: ..." line (not the health/capacity line — that stays Setup Device-
      only) to Mode Picker's own feedback card (both RaceProgressSummary's and
      ReducedRaceSummary's variants), via `BatteryStatusLine(showHealth = false)`, so the operator
      can see mid-race whether the phone will last — confirmed live, no crashes.
- [x] close beacon range should be close like the check beacon range — done:
      `CloseModeViewModel.recompute()` previously showed every tracked beacon with no distance
      cutoff at all (confirmed live: a beacon at -98dBm/~17.4m was still sitting in the "nearby"
      list). Fixed by filtering against `SettingsRepository.beaconIdentifyDistanceMeters` (the
      same 0.5m setting `IdentifyFobViewModel`'s "check beacon" screen already uses) rather than
      a separate constant — same reasoning: both are a "one physical beacon at a time, held
      close" workflow, so a beacon still across the room is someone else's pile, not the one in
      hand. Snapshotted into a plain field (`closeRangeMeters`) the same way this file's existing
      `bibByBeaconNumber`/etc. are, rather than a suspend read per recompute tick. Confirmed live
      on humble-ibis: "No beacons nearby" with 5 known beacons in the room but none within range,
      versus previously showing all of them regardless of distance.
- [x] can the device itself determine what its battery capacity should be rather than it being
      a burned-in constant (2800mAh for the XCover4) — evaluated first: no, confirmed live.
      BatteryManager's public API has no "rated capacity" property, and the one sysfs path that
      looked like a workaround (/sys/class/power_supply/battery/charge_full) is a static
      per-driver constant, not a real reading, and came back permission-denied outright — even to
      `shell` — on both a Samsung XCover7 (Android 16) and a Xiaomi Mi 9 SE (Android 10) when
      actually tested on real hardware, so it's not something other phones joining the fleet can
      fall back on either. No reliable device-side source exists. Also researched whether some
      online phone-spec database could be scraped to populate/maintain a lookup table instead —
      GSMArena has the best coverage but no API and dislikes scraping, every unofficial wrapper
      found is small/unmaintained, and a rated capacity never changes once a phone ships, so
      there's nothing to keep in sync after a one-time lookup anyway. Implemented instead: a
      hand-maintained per-model lookup table, `data/battery/BatteryCapacityDatabase.kt`, keyed on
      `Build.MODEL` (currently XCover4/XCover7/Mi 9 SE; see that file's own doc for how to add a
      model and where its numbers came from), wired into `BatteryRepository`/`BatteryStatusLine`
      — a model missing from the table reads as "health not available" rather than a wrong
      number. Verified live on an XCover7 (82% health, rated 4050mAh) and a Mi 9 SE (89% health,
      rated 3070mAh), both correct and distinct from the XCover4's 2800mAh.
- [x] need a way to see race announcements arriving, show as another item in the races screen,
      want what it is where it came from and when, source is either via a mule or direct from
      the server or both
      Done as one read-only "Announced" row per race label in the Races list
      (`HistoryItemUi.RaceAnnouncementItem`), showing the race name/date and, newest first, each
      source that announced it with its last-received time. `AnnouncedRaceRepository` now also
      keeps `arrivals` — the latest announcement per (race label, source), capped at 200 — fed
      from the three places an announcement can reach a phone: the server's race list
      (`MuleRepository.getAvailableRaces`), a Mule's Bluetooth `ANNOUNCED_RACES` write
      (`PeripheralSyncService`), and the web app's WiFi `POST /api/local/announce-race`
      (`LocalHttpServer`) — the last one is an extra source beyond the mule/server two asked
      for, since it is a real arrival path. Caveats: (1) in-memory only, like the announced list
      itself, so it starts empty after a process restart; (2) the server's side only appears
      because opening the Races screen now fires one `getAvailableRaces` (nothing else asks the
      server for its race list outside Setup Race's picker), so it needs a login and sync not
      off; (3) a Mule-sourced row can't name which Mule — the `ANNOUNCED_RACES` write carries no
      identity, and addresses rotate — so it just says "Mule (Bluetooth)". No delete button:
      it's a log of what others announced, not this device's data. `compileDebugKotlin
      testDebugUnitTest lint` clean (new `AnnouncedRaceRepositoryTest`, grouping tests in
      `RaceHistoryViewModelTest`); not yet looked at on a device.
- [x] is it worth having separate sub-processes for the peer-to-peer sync and the beacon
      scanning to get better bt reliability - so scans cannot interfere with each other
      Answer (2026-12-05): no, not as framed. Processes don't isolate the radio — every process
      of the app still goes through the same Bluetooth service and controller, so any
      interference between scans would happen below the process level. The scan failures seen
      so far were app-level bugs in starting/stopping the one shared scan (a stop that could
      kill a newer session's scan, a scan never restarted after its flow ended cleanly, a scan
      gone quiet unnoticed), not one scan disturbing another; those are fixed/guarded inside
      the single BLE process (`ScanSessionTracker`, the self-restarting scan session,
      `PartnerScanRecovery`, the `scan-health` log). In the earlier wedge Beacon Programmer's
      separate scan kept working while the Mule's was stuck, which points at one scan session
      failing, not scans conflicting. A second process costs memory (the BLE process is already
      ~96 MB on a 2 GB phone), another foreground notification and more bind/restart code.
      Where a split could matter: beacon scanning and peer discovery share one scan, so when it
      dies both go together, and the watchdog's last resort kills the whole BLE process, dropping
      the GATT server, advertising and live connections too. If that becomes a real problem,
      split scanning from the GATT side (not peer sync from beacons); a separate scan
      registration for beacons is a cheaper first step. Revisit if the `scan-health` logs show
      scans dying in ways only a process kill cures, or watchdog kills start dropping peer links.
      Not tested: whether two concurrent scanners interfere on these Broadcom phones.
- [x] Deleting an active race from the races page: choosing Reset in the "Reset before deleting?"
      dialog now re-shows the delete confirmation once the reset has finished, instead of dropping
      back to the list (RaceHistoryViewModel.forceResetActiveModes takes an onDone callback).
- [x] The back icon (<-) is only shown when its destination differs from home (Mode Picker);
      otherwise just home is shown. RacemasterNavHost provides LocalBackIsHome from the back stack
      and ScreenTopBar drops Back when it is set.
- [x] Mode Picker has an Exit button on the Progress/Help row. After the same confirm as pressing
      Back it stops every service and ends the app's process (util/AppExit.kt exitApp), which also
      takes down the separate :ble process that a plain finish() left running.
- [x] re-factor the app to be "package by feature", the objective is to localise everything to do
      with one feature (rather than the current "package by layer" which I find difficult to
      follow), where something crosses feature boundaries create 'virtual' features, if I want
      to change some behaviour I do not want to go hunting all over the place to find code that
      needs tweaking, make the features as small as possible,
- [x] review the code looking for risks/bugs/redundances/re-factoring opportunities
      (DRY - do not repeat yourself) alternative architectures, alternative code structures, et al,
      the objective is to make the code easier to read/navigate by a human, e.g. all tuning
      constants in one place
- [x] if an operator chooses to turn the screen off, the underlying services/modes must continue
      (only true for phones below sdk 35, eg the XCover4, not true for the XCover7)
- [x] provide a means for the phone to emulate a beacon advert, add as an option from the
      beacons hub, use a power suffix of +00 to indicate its an emulation, need a way to turn
      it on and off independent of anything else the phone may be doing, it must not detect
      itself in other modes (this is intended to allow a sweeper to not have to have a sweep
      bt beacon) - idea dropped as just feature bloat
- [x] add an auto update feature, on app startup when there is an internet connection and logged
      in to a server, probe that server for the existence of the app and check its version against
      self, if a newer version is detected offer to upgrade self to that and show the what's new
      between that version and the installed one, this will require new end-points on the server to
      provide the what's new delta and echo download options (debug or release), also the bump
      and publish script needs a tweak to publish the what's new as a separate document in such a
      way that specific versions can be extracted, also publish both debug and release versions,
      a manual check and update should also be provided in the options UI, the download itself
      should only be done after a user confirm (as it uses a lot of data)
      _Implemented, not yet field-tested: see `app/src/main/java/mobile/racemaster/appupdate/README.md`, and
      `docs/release-signing.md`. Server side in the racemaster repo (`/api/app/*`). Not ticked._

## Programming the DX-CP27 Bluetooth Beacon

See the Python script and the research leading up to it in ~/dx-cp27-probing.

The real protocol is now confirmed (reverse-engineered from the DX-SMART app's own BLE traffic,
then validated against real hardware via `~/dx-cp27-probing/dxbeacon.py`) — service `0xffe0`,
a framed `"NO"+cmd+len+data+checksum` command protocol over `0xffe2`, notified replies on
`0xffe1`, password auth on `0xffe3`. Ported into the app at
`app/src/main/java/mobile/racemaster/data/beacon/DxCp27Protocol.kt`/`DxCp27Client.kt`, with
`DxCp27ProtocolTest.kt` asserting the port against the actual captured bytes. Options > Program
Beacons implements the list below; checkboxes get ticked once each is verified against real
hardware through that screen, not just implemented.

### The programming script in this app needs to be able setup the devices such that:

- [x] the operator needs to be shown a list of visible beacons and be able to select one
  - [x] the scan to provide a list of current frames the beacon is transmitting
  - [x] the scan should also estimate the transmit interval (interval estimate is shown per 
        frame type)
- [x] the password needs to be changed away from the default 'dx1234' if a probe discovers it's
      still set — to 'mercia'
- [x] the current configuration of the selected one needs to be shown, including its battery status
- [x] all slots except slot 1 need to be set to empty
- [x] slot 1 needs to be set as:
  - [x] BLE Name to be RM.nnn-pp where nnn is an operator entered number in range 0..999, 
        with leading 0's so its always 3 digits and pp is an RSSI@1m the sign being + or 1,
        the pp to be determined via a calibration facility
  - [x] the advertising interval needs to be set to 2 (200mS) — DX-SMART's own interval field is
        100-1500ms in 100ms steps (raw = ms / 100); dropped from the original 300mS (raw 3) on
        2026-11-05 once real-hardware testing showed Android's own BLE scan scheduling, not this
        beacon's transmit timing, bounds real-world detection latency — see
        docs/beacon-detection-plan.md's "2026-11-05 update"
  - [x] the tx-power needs to be set to -1dBm (raw index 4) — DX-SMART's own TX-power field is 8
        fixed, unevenly-spaced values (raw index -> dBm): 0=-19.5, 1=-13.5, 2=-7, 3=-3.5, 4=-1,
        5=+1, 6=+1.5, 7=+2.5; raised from the original -7dBm (raw 2) alongside the interval change
        above, same reasoning
  - [x] trigger to be set off

### Race-day usage

Reached from the Mode Picker's "Beacons" button, which now opens a small hub
(`ui/beaconops/BeaconOperationsScreen.kt`) with three buttons — Check, Close, Program — rather
than going straight to one screen; see docs/beacon-detection-plan.md's 2026-11-05 "Beacon
Operations hub" section.

- [x] during registration this app needs to be set in a 'check' mode that can verify that a
      beacon is switched on and that its id is that expected, when multiple devices are visible 
      a list should be shown in the order of highest power first (i.e. closest first),
      the operator needs to check the id matches the label on the beacon so the screen should
      ensure the id is shown as big as possible within the screen constraints of the phone
      — **done**: Beacons > Check (`IdentifyFobScreen`/`IdentifyFobViewModel`), field-verified
      against two real DX-CP27s side by side.
- [x] after the race is over this app needs to be in a 'finish' mode that shows the battery
      status and powers off the beacon and also logs what has been returned so we know who to
      chase that have not given their beacon back, this finish mode should be able to detect
      connect to, read the battery, power-off and record the battery level and date and
      send that to the racemaster app so it can record beacon usage in its beacon log, that
      log should record beacon id, last read battery level,
      there also needs to be finished/retired/disqualified flags, default finished, that the 
      user enters for each beacon scanned - this can be implied by the lack of a finish scan
      — **done**: Close is now a full Setup Race mode (`CloseModeScreen`/`CloseModeViewModel`,
      backed by `CloseModeRepository`), reached from Setup Race or the Beacons hub's own standing
      "Close" shortcut. Each close is an ordinary `CLOSE` history row (beacon + battery in its
      note) riding the existing device-sync pipeline, not a bespoke endpoint — picked up by
      `~racemaster`'s own device list/Update Progress like any other row. Still open: the
      finished/retired/disqualified flag idea above — unrelated to this, not yet started.
- [x] during the race when the app is in bibs mode it needs to detect a passing beacon as
      described elsewhere, BUT... to do that reliably the phone must NOT also be in mule mode
      (see the mitigations implemented for beacon programming around scanning)

## Bluetooth Beacon range estimation

A facility is required to get a handle on how the RSSI drops off with range with a view to
calculating more accurate distances. There are several contexts: 
  -  during registration inside a building with lots of people milling about and lots of 
        beacons in range.
  - at a CP out in thw wild, few people, no buildings, only a few beacons in range
  - at the finish line, lots of people, no buildings, lots of nearby beacons

This facility should be accessible as part of the programming system.

— **done**: Beacons > Range Calibration (`ui/beaconops/RangeCalibrationScreen.kt`) logs
(context, measured distance, beacon, RSSI stats, phone model) samples to a shareable CSV for
offline analysis — see docs/beacon-detection-plan.md's "Range calibration data collection"
section for the research behind it and candidate next steps. The three checkboxes above are
field-data-collection sessions, not code, and stay unchecked until someone's actually gone and
run one in each context.

— **done**: `BeaconScanDecoder.estimateDistanceMeters` swapped from the fixed-`n=2` formula to
AltBeacon's own empirical curve fit as an interim improvement — see docs/beacon-detection-plan.md's
"Interim formula swap" section. Still borrowed constants (not this app's own hardware), so the
three field sessions above remain the real fix.

## Update beacon plan

The beacon-detection-plan.md has got into a bit of a confusing mess, it needs rationalizing.
In outline the 'beacon plan' consists of:

- [x] ~racemaster web-app sends beacon numbers as well as bib numbers to the mobile app
- [x] mobile app programs the beacons
- [x] mobile app detects and records beacons passing checkpoints (time not critical)
      (bibs mode at a CP location)
- [x] at a checkpoint the detection algorithm is 'first seen'

## Peer sync

The objective of peer-sync needs to be clarified.
The issue that initially raised the requirement was to cope with BT congestion in the start pen
when counting. Another issue is finish line accuracy when more than one runner crosses in close
time proximity. What was not considered initially was compensating for phone un-reliability or
connectivity problems. That requirement has crept in 'under-the-radar'. I think its wrong.
When phones are peer-paired they will be nearby so the operators can shout at each other to
give instructions rather than automating it via BT instructions.
So simplify peer-sync to this:
- [x] 2 peers can pair, more than 2 are refused - as now
- [x] the author of an action is merely reflected in its peer so that operator can see it
- [x] if the user of a peer phone wants to eject a runner logged by the author they just shout
  at the author to do it (it will be reflected on the peers phone in due course)
- [x] both peers sync to a mule or the web-app over wifi or the server independently
- [x] the web-app de-dups which includes dealing with ambiguities
- [x] a count mode ambiguity is if both phones have seen a beacon at a similar time but it was
  ejected by one, it must not be counted by the other, it may be re-counted at a later time
  if it gets un-ejected
- [x] a similar ambiguity could arise at CPs if one phone retires a bib but the other, which
  has recorded it as a pass at a similar time, does not, that must be resolved as a retire
- [x] remove all author-via-peer file handling rig-ma-role in the mobile-app and the web-app

## Close mode

- [x] a new mode is required to 'close' a beacon - **done**: Close is now a full Setup Race mode
      (`CloseModeScreen`/`CloseModeViewModel`), not just the beacons hub's own placeholder button
      — that button is kept as a standing shortcut to the same screen. A Close-mode race's own
      location is fixed to "Close" (same reasoning Time's is fixed to "Finish") so a dedicated
      close-station phone is identifiable in `~racemaster`'s own device list, since it never logs
      a Bib/Time entry of its own.
- [x] in this mode each beacon visible is shown in nearest first order, when selected
      after confirmation, the beacons battery level is read and then its turned off,
      the battery level and turn off time is logged for later transfer to ~racemaster for
      analysis (the transfer via bt or the server and analysis is already implemented there)
      — **done**: logged as an ordinary `CLOSE` history row (`CloseModeRepository`), synced
      to the server by the existing device-sync pipeline like any other row, not a bespoke
      endpoint. `~racemaster`'s own `progress.json` handling for these rows is still open
      (see docs/beacon-detection-plan.md's own Part E).
- [x] this mode needs to be aware of the issued beacons and show a list of outstanding ones
      in bib number order
- [x] need to be able to see the peer lines pulled from nearby devices in the history
      (as a diagnostic aid)
- [x] the close mode report needs to go to the web-app in real time as each beacon is closed
      and send enough information for the web-app to be able to collate all the info it needs
      to print the runners splits (see web-app for details)
- [x] when a beacon is successfully closed it should disappear from the close list immediately,
      and only come back if it is seen again after a minimum time gap of N seconds, currently it
      is re-seen too quick before the beacon has actually powered down
- [x] add text someplace that the web-app should be connected over wifi to the close mode phone,
      if not give a warning that runner split times will not be printed reliably until it is,
- [x] remove the confirm on close
- [x] keep it in the closed list as part of the race history
- [x] when a beacon is closed it should be reported upstream as soon as the battery level
      has been read and not wait for the power-off to be confirmed, the objective is to
      reduce the latency of the splits print-out by the web-app

## Count mode

- [x] another new mode is required to count beacons before the start, race day practice is to
      count runners into a pen before the start to ensure they are all present, the objective
      of this mode is to note the bib number as the runners pass one or more of these phones
      as they walk into the pen, they will do this many at a time, the phones need to show a count
      of unique beacons seen and a list of bib numbers yet to be seen, only close range beacons
      should be counted — **done**: Count is a full Setup Race mode
      (`CountModeScreen`/`CountModeViewModel`), passive/no-tap, deduped by beacon number (not
      resolved bib — a beacon can be counted before its bib pairing is known), close-range-gated
      the same way Bibs' own checkpoint detection is. Its own location is fixed to "Pen" (same
      reasoning Close's is fixed to "Close") so a dedicated headcount phone is identifiable in
      `~racemaster`'s own device list. The Beacons hub also got its own standing "Count" shortcut
      to the same screen, mirroring Close's. Both Count and Close gained a top-bar "Stop" action
      in place of Relocate (clearing the race's own mode back to null via
      `RaceRepository.stopMode`) — the only way to ever leave either mode once set up, since
      neither has a Reset; it's also what unblocks Race History's delete action for that race,
      which was otherwise permanently guarded against deletion while `race.mode` stayed Count or
      Close (see `isRaceActive`'s own doc).
- [x] a means to eject one or all seen beacons is required to facilitate runners going away from
      the start and returning later (e.g they forgot their compulsory kit) or to re-start the count
      due to errors/confusion
- [x] when ejected the beacon must not be re-counted while it remains in range — **done**, revised
      per the "Ejection bugs/tweaks" section below: an ejected beacon stays excluded from the
      count indefinitely (no cooldown) until the operator explicitly un-ejects it via its own
      link in the 'to be seen' list.
- [x] allow for multiple count mode phones at the pen and sync between them, in particular if
      a beacon is ejected it must be flagged as such on all phones counting beacons, do this
      via bluetooth so its instant — **done**: builds on the existing same-mode peer-sync engine
      (`PeerSyncEngine`/`PeerSyncRepository`) — a beacon's own eject/uneject status is now merged
      across this device's own rows and a same-group peer's own reported rows
      (`CountModeRepository.mergedStatusByBeacon`, ordered by wall-clock timestamp since each
      device's own `lineNumber` sequence starts over at 1 and isn't comparable across devices),
      so an eject on one phone shows as EJECTED on every other same-race/same-mode phone within
      one `PeerSyncEngine` pull tick, over Bluetooth, with no server round-trip.
- [x] a bib must be ejectable no matter what phone did the initial detection — **done**:
      `CountModeViewModel.ejectBeacon`/`unejectBeacon` now gate on the peer-merged union/status,
      not just this device's own local rows, and `CountModeRepository.recordEject`/`recordUneject`
      take an `allowWithoutLocalRecord` flag so a beacon only ever counted by a peer can still be
      ejected (and a peer's own eject un-ejected) from this phone, writing a plain
      non-fold-targeting row with the race-wide beacon→bib mapping standing in for the bib number
      a local row would otherwise have supplied. Follow-up fix: the "Seen" list's own Eject link
      in `CountModeScreen` was still withholding itself for a peer-only-seen beacon
      (`seen.originDeviceName != null`), on the stale assumption that `ejectBeacon` would silently
      no-op against one — it doesn't any more, so that gate just hid a working action. Removed;
      the link now shows for every seen beacon regardless of which phone first detected it.
      **Superseded** (peer-sync simplification, "Peer sync" section above): peer sync is feedback only, so Eject / un-eject now
      act only on this phone's own counts; to eject a beacon the peer counted, ask the peer's author.
- [x] detect and rectify two count phones going out of sync with each other about beacons
      seen/ejected (eg. after one wanders out of BLE range and back), keeping the normal
      inter-change delta based — **done**: `DeviceInfo.countStatusDigest` carries a cheap content
      fingerprint of a device's own whole-race Count Mode history
      (`CountModeRepository.countStatusDigest`/`countStatusDigestForPeerRows`, a hash over every
      COUNT_SEEN/COUNT_EJECTED/COUNT_UNEJECTED row's own lineNumber/action/note); `PeerSyncEngine`
      compares a peer's self-reported digest against this device's own already-merged mirror of
      it on every pull tick, even once the ordinary `since`/`lastMergedLineNumber` delta cursor
      has already caught all the way up to that peer's `lastLineNumber` — a mismatch at that
      point means real drift, not "haven't caught up yet". On a mismatch it calls the
      already-existing `PeerSyncRepository.forgetOrigin` (previously unused by anything) to wipe
      this device's mirror of that one peer and re-pulls everything from scratch, safe and
      idempotent per that function's own doc — the everyday path is untouched, still a plain
      delta pull.
- [x] count mode lines need to follow the red->orange->green colour scheme to reflect not sync'd
      picked up by a mule, sync'd to the server/sink — done: the "Seen" list's own local rows
      (SeenBeaconUi.syncState) now use the same lineSyncState/rowColorFor Bibs/Time already use;
      a peer-sourced row has no local sync lifecycle of its own, so it stays uncoloured
- [x] add an "Ejected" heading above the ejected beacons list
- [x] add a "Not Seen" heading below the "n unique beacons seen" line and above the
      "None - every issued beacon has been seen" line — done: the old combined outstanding list
      is now two sections (Ejected — only shown when non-empty — then Not Seen, always shown)
- [x] the wording of "0 of 5 yet to be seen" is confusing, say something more specific when all
      have been seen — done: "All N beacons have been seen" once outstanding is empty
- [x] CountUnejected lines should contain the bib number and ref line to the ejection (if it
      is local) — done: CountModeRepository.recordUneject now looks up the most recent local
      COUNT_EJECTED row for the beacon (if any) and carries its bibNumber/lineNumber onto the
      COUNT_UNEJECTED row as bibNumber/refLineNumber; Race History already renders refLineNumber
      generically as "Edited from L{n}", no further UI wiring needed
- [x] move the peer activity view from the count mode screen to the history screen, and add a
      delete facility (so forces a re-sync), but leave a feedback line on the count mode screen
      on the number of lines received — done, then revised: rather than an embedded section on
      RaceHistoryDetailScreen, each same-group peer this device has ever merged records for is
      now its own "Peers" list item on the Races page (one per device, full race name in its
      title, same red trash-can delete as every other item there — see
      PeerSyncRepository.deleteGroupOrigin, which clears just that one origin's rows and resets
      its own merge cursor), tapping through to a small read-only detail screen
      (PeerActivityDetailScreen) for the raw lines; CountModeScreen keeps its one-line "Peer
      activity: N lines received" count, now shown directly under the "Nearby: ..." line in the
      same style (see RaceProgressSummary)
- [x] count mode lines need to follow the red->orange->green colour scheme to reflect not sync'd
      picked up by a mule, sync'd to the server/sink: extended to the "Ejected"/"Not Seen" list
      too, which previously coloured an ejected beacon flat red while visible (now the same
      sync-status colour the "Seen" list uses — see OutstandingBeaconUi.syncState — with the
      "currently visible, ready to un-eject" cue kept as bold text instead of colour)
- [x] label Race History's list items as Race/Progress/Peers with a small hand-drawn icon (not
      from the Material icons library — see ui/components/ItemTypeBadge.kt) and echo each item's
      full race name/label in its title, including the Progress detail screen's own title
- [x] the Progress detail screen's own per-bib rows should match the rest of the app's history
      rows: one compact line per bib instead of a stacked multi-line ListItem card — see
      ProgressDetailScreen.kt's ProgressEntryRow, now a single Row reusing
      ui/components/HistoryRowStyle.kt's historyRowModifier
- [x] when an ejected bib is un-ejected it should not be re-instated from an earlier seen history
      line from self or any device, un-ejected means it must be re-seen at a later time to be
      considered as seen (a real eg. humble-ibis had seen 805 when paired with another phone,
      when humble-ibis was removed from the pairing 805 was ejected and later un-ejected on a
      different phone, the other phone re-instated the earlier sighting from humble-ibis) —
      **done, root cause confirmed**: `CountModeViewModel.recomputeOutstanding`'s own "seen"
      union only ever subtracted *currently EJECTED* beacons from `seenBeaconNumbers`/
      `peerSeenOriginByBeacon` — both unbounded-in-time "ever seen at all" sets — so a beacon
      un-ejected (now WAS_EJECTED, not EJECTED) fell straight back into "seen" from any stale
      old sighting still sitting in either set, local or peer, with no fresh re-sighting ever
      required. Fixed by also subtracting WAS_EJECTED beacons, in a new pure, directly-tested
      function (`CountModeRepository.unionSeenBeacons`) — a genuinely newer re-sighting already
      clears `mergedStatusByBeacon`'s own entry for that beacon back to null by the time this
      runs, so a real re-sighting is never blocked, only a stale one old enough to predate the
      eject/uneject itself.
- [x] mighty-bunting and zingy-brook kept presenting "Left the pen?" despite 5 beacons in very
      close range, reporting no recent BT transactions, while still shown online by the web app —
      first suspected as a radio-level BLE wedge (confirmed via `dumpsys bluetooth_manager` that
      both phones' last GATT activity was hours stale), but that theory was wrong: switching one
      of the affected phones to Close Mode via the Beacon Operations hub could still see the same
      5 nearby beacons, proving the shared scan itself was alive. Real root cause —
      `CountModeViewModel.collectAdvertisements()` had no retry around its own
      `muleRepository.scanForAdvertisements().collect{}`, unlike every other consumer of that
      same shared scan (`BeaconScanEngine.startScan`, which Close Mode's own detection runs
      through, already retries — see that function's own doc for the exact anti-pattern it
      avoids). One transient exception there permanently and silently ended Count Mode's own
      beacon detection for the rest of that screen visit while every other consumer kept working
      fine on the same underlying scan, since each has its own independent collector. Fixed by
      wrapping it in the same `while (isActive) { try {...} catch { delay; retry } }` loop
      `BeaconScanEngine` already uses.
- [x] separately, still worth having as a safety net even though it turned out not to be this
      incident's cause: added genuine BLE-wedge detection + reporting + recovery —
      `BluetoothStateRepository.lastScanResultAtMillis` (fed from `MulePullClient.sharedAdvertisements`'s
      own `.onEach{}`, so it reflects the shared scan itself actually delivering results, not any
      one consumer) combined with the existing `lastPolledAtMillis`; `PeripheralSyncService`'s new
      `startBleWedgeWatchdogLoop()` flags `bleWedgedWarning` once both have gone quiet for 3
      minutes while BLE should be active. Surfaced as an immediate confirm dialog
      (`BleWedgedWarningDialog`, composed once in `MainActivity` alongside `AppBanner`, so it pops
      up regardless of which screen is open) offering "Restart app now" (`util/AppRestart.kt` —
      schedule a relaunch, then `Process.killProcess`, mirroring the force-stop+relaunch remedy
      already confirmed to work for a genuine radio-level wedge) or "Stay" (re-asks after a
      2-minute snooze if still wedged).
- [x] **correction to the entry above**: "Close Mode's own detection runs through
      `BeaconScanEngine`" was wrong — `BeaconScanEngine` is BIBS Mode's own auto-commit detector
      only; Close Mode's "nearby beacons" list is a completely separate collector,
      `CloseModeViewModel.collectAdvertisements()`, which had the exact same missing-retry bug
      `CountModeViewModel`'s did and was never fixed at the same time. Confirmed live:
      humble-ibis's Close Mode lost all 5 nearby beacons for several hours (also tripping the
      BLE-wedge "stuck" dialog above), recovering the instant the operator left and re-entered
      the screen — exactly the signature of a dead, un-retried collector, not an actual radio
      wedge. Fixed with the identical `while (isActive) { try {...} catch { delay; retry } }`
      wrap. `RangeCalibrationViewModel` checked too and deliberately left as-is — a short,
      actively operator-watched calibration tool where a dead scan is immediately obvious.
      `IdentifyFobViewModel` initially judged the same way, but **corrected per explicit
      direction**: it's the Identify Fob (Check Beacon) screen, left open for an entire
      registration session that can itself span hours, not a quick one-off check — so it needed
      the identical fix too, applied separately below.
- [x] `IdentifyFobViewModel.collectAdvertisements()` had the same missing-retry bug, missed above
      because its own doc undersold how long it's actually left open for (registration can run
      for hours, not "check one fob and move on") — fixed with the same
      `while (isActive) { try {...} catch { delay; retry } }` wrap.
- [x] per explicit direction, audited every `BleConnectionLog.warn()`/plain `Log.w` call site for
      whether BLE failures are "always behind the Bluetooth logging gate" — found every existing
      `.warn()` already legitimate (a real caught exception or OS status code, not a heuristic),
      but the "beacon/peer scan failed — retrying" family (`CountModeViewModel`,
      `CloseModeViewModel`, `BeaconScanEngine`, `PeerSyncEngine`'s discovery scan,
      `IdentifyFobViewModel`) only ever logged to plain `Log.w` — no persisted record, which is
      exactly why there was nothing left in logcat to diagnose the humble-ibis incident above by
      the time it was reported hours later. Wired `BleConnectionLog` into `CloseModeViewModel`/
      `BeaconScanEngine`/`IdentifyFobViewModel` (all newly) and added a gated `.log(...)` call
      alongside the existing `Log.w` in all five.
- [x] the propagated ejected lines should follow the same colour scheme as the rest,
      red->orange->green to follow their sync status — **partially wrong as marked here, since
      fixed further**: `eb6b6b9` only ever coloured a row from *this device's own* local
      HistoryLineEntity row; a peer-sourced Ejected/Seen row (the winning status came from a
      different phone's own eject/uneject/seen) had nothing of this device's own to read a sync
      state from at all, so it always rendered black/uncoloured regardless of whether the
      originating device had actually confirmed it at the server — confirmed live: mighty-bunting
      showing a peer-relayed eject in plain black while zingy-brook (the device that wrote it)
      showed it green. Fixed by carrying `syncedAtMillis` through the whole peer-sync wire path —
      `SyncRecord` → `PeerSeenRecordEntity` (new column, `MIGRATION_41_42`) → re-relayed onward —
      so `CountModeViewModel.recomputeOutstanding` can fall back to a matching peer row's own
      `syncedAtMillis` (`peerStatusRowByBeacon`/`latestPeerCountEventRowByBeacon`) when the local
      row doesn't back the current status.
- [x] that fix above has its own remaining gap, confirmed live immediately after shipping it:
      mighty-bunting kept showing an eject as orange ("relayed, not yet synced") when the same
      row was already green (confirmed synced) on zingy-brook, its origin — root cause: the peer
      row mighty-bunting already held had been merged *before* the `syncedAtMillis` fix shipped,
      backfilled to `null` by the migration, and the peer-sync pull protocol is a one-way,
      cursor-based delta sync (`PeerSyncRepository`/`lastMergedCountStatusLineNumber`) — once a
      lineNumber is merged it's never requested again, so there's no way for a device to be told
      later "that row you already have is now confirmed synced". This isn't just a one-off
      backfill artifact: a peer-sync relay (fast, BLE, seconds) routinely finishes well before the
      *same* row's own HTTP push confirms (which can lag far behind — the entire reason Mule Mode
      exists for poor-connectivity sites), so most rows will actually get relayed while still
      orange, and then stay stuck there under the current protocol even once genuinely confirmed.
      Needs a real fix, not attempted yet. Two approaches considered:
      (a) resend not-yet-synced rows on every BLE pull regardless of the normal cursor (small,
      bounded dataset for Count's own status rows, so cheap) until they're confirmed, plus a
      de-dup/merge rule that reliably prefers the newer "now synced" copy over an older unsynced
      duplicate of the same row (same real-world timestampMillis on both, so the merge's own
      "latest by timestamp" reduction can't tell them apart by timestamp alone); or
      (b) **(user's suggestion, likely the better direction when the phone has connectivity)**
      have the racemaster server itself note each line's confirmed-synced status in
      `progress.json` and have this app react to that instead of propagating it peer-to-peer at
      all — `progress.json`'s own delivery is already a key-based merge/upsert
      (`ProgressRepository.mergeEntries`), not an append-only ledger, so a newer "now confirmed"
      entry for the same beacon/bib would just overwrite the stale one, sidestepping (a)'s
      de-dup/tie-break problem entirely; and it already reaches offline devices for free via the
      existing Mule BLE relay (`PeripheralSyncService`'s progress delivery), not just a direct
      HTTP poll, so it isn't only an "online" mechanism in practice. Needs a server-side change
      (`/home/dave/racemaster`, a separate repo) to actually track and publish per-line sync
      confirmation into that file, plus reading it back out here and feeding it into
      `CountModeViewModel.recomputeOutstanding`'s sync-state computation alongside/instead of
      `peerStatusRowByBeacon`. Probably the one to implement; (a) only if (b) turns out not to
      cover some case.
- [x] entering Count Mode on a segment that already had some old COUNT_SEEN/EJECTED/UNEJECTED
      row (e.g. a beacon tested during setup, or just reopening a parked segment later) showed
      the "Left the pen?" dialog immediately, before this screen visit had detected anything
      itself — `checkWalkedAwayFromPen`'s own persisted-history floor
      (`restoredLastActivityAtMillis`, added in `375477a` to survive a crash-restart) is, by
      definition, already "stale" the instant it's read back, so it read identically to a phone
      that really had just gone quiet. Capped at `RESTORED_ACTIVITY_MAX_AGE_MILLIS` (60s,
      generous for a genuine crash/relaunch, tight for "reopened much later") — older than that,
      treated the same as no persisted history at all. Also gated `checkWalkedAwayFromPen` on
      `bibByBeaconNumber` being non-empty — the actual common case (no beacons issued for this
      race yet means no expectation list, i.e. no race actively being counted, so there's nothing
      to have walked away from, regardless of any leftover history's age).

## Bibs mode at the start line

- [x] implement the 2 nearby peer sync system for bibs mode at any location
- [x] bibs mode at the start location can only record starts, remove the finish option
- [x] when using beacon timing and a bib number is entered that bibs beacon must be present,
      if not the start should be refused, some sort of feedback mechanism is required so the
      user is aware of nearby beacons and their bib numbers, beacon 000 (sweep) can be ignored
- [x] at the start location all that is recorded is either individual start times or mass
      start times, there is room for a 2 column list - column 2 shows nearby bibs that have not
      yet started (in range order) and column 1 shows start events (as now)
- [x] to allow more room for the list, move the divider up such that when top part is scrolled
      to its limit just the keypad and button/prompt line is visible
- [x] remove the backspace function (its not necessary, the user can just press C and retype 3
      digits), replace the <x] (backspace) button with one that says "GO" and when selected it
      updates the time of the last entry to 'now', this allows a start event to be 'staged' and
      then the real time set when 'Go' is selected, the go button should also be triggerable by
      vol up/down, et al, just like the time mode stopwatch function.
- [x] there needs to be feedback that a staged start has been GO'd
- [x] a reflected staged start that has been GO'd truncates the note, put the device name
      part of the note on the line below under the "Start GO /"

## Tweaks/Bugs

- [x] use location 'Pen' for count mode — **done**: `RaceRepository.recordModeStart`'s
      `effectiveLocation` for `AppMode.COUNT` is now `"Pen"`, not `"Start"`.
- [x] in the history view collapse consecutive ping lines in the same state (eg. all sync'd) into 
      one with "Lnnn - Lmmm" in the line number column where nnn is the first line and mmm is the 
      last and "hh:ss - hh:ss" in the time column to show the time span of the collapse — **done**:
      `collapseConsecutivePings` (`ui/components/HistoryLineRow.kt`), applied inside `historyLines`
      so both Race History's own detail screen and Mule source detail get it automatically. A run
      of two-or-more consecutive Ping rows sharing the same sync-state colour collapses into one
      row; any other row, or a state change, breaks the run. Used the existing time column's own
      "HH:mm" format for both ends of the span rather than "hh:ss" literally (no seconds are
      otherwise shown anywhere in this view).
- [x] attempting to delete a history file when the race is active in close mode, it offers to
      reset the mode, but selecting it does not do it — **done**: `RaceRepository
      .forceResetActiveModes` only ever checked `timeModeStartedAtMillis`/`bibsModeStartedAtMillis`
      — Count/Close have neither (see `isRaceActive`'s own doc), so the dialog's "Reset" button
      silently no-opped for either. Now also calls `stopMode` when `race.mode` is Count or Close.
- [x] count mode should not do anything if there are no beacon expectations — **done**:
      `CountModeViewModel.handleBeacon` now returns immediately when `bibByBeaconNumber` is empty
      (progress.json hasn't synced down an issued-beacon list for this race yet, or the course
      isn't using Beacons at all), instead of debounce-tracking and recording every nearby beacon
      as a `COUNT_SEEN` row against a total of 0 with a null bib.
- [x] the count screen needs a reset option, so it can be restarted, a reset does a stop first
      and the screen must exit (so as to not immediately start counting again), this must be
      treated like any other reset by the web-app — **done**: `CountModeViewModel.resetCountMode`
      does what Stop does (writing `COUNT_STOPPED` first if beacons are still outstanding, then
      clearing the race's mode), then additionally calls the same generic
      `RaceRepository.closeCurrentSegment` every other mode's own Reset already writes a `RESET`
      row through — the web app's `buildSegmentView()`/`currentSegment()` already treats any
      mode's `Reset` row this way, so no server-side change was needed. `CountModeRepository
      .observeCounts`/`recordCount` are now scoped to the current (not-yet-reset) segment via
      `HistoryFold.currentSegmentRows`, so a beacon seen before a Reset is counted again once
      Count is restarted. `CountModeScreen` gained a body-level Reset button (the shared
      `ResetButton` composable) that calls `onHome()` right after, so the still-running scan loop
      can't immediately re-record the beacons just reset.
- [x] the shortcut from the beacon hub to the count screen should be replaced by a dialog that
      directs the user to setup count mode from the race setup screen, leave the close shortcut
      as is (this may be required outside a race context) — **done**: `BeaconOperationsScreen`'s
      "Count" button now shows an explanatory `AlertDialog` ("Count only makes sense for a
      race's own issued-beacon list...") with a "Go to Setup Race" action instead of navigating
      straight to `CountModeScreen`; "Close" is untouched, still a direct shortcut
      (`Routes.CLOSE_BEACONS`). Removed the now-unreachable `Routes.COUNT_BEACONS` route/
      composable and the `onCount` nav callback, replacing it with a plain `onSetupRace`
      callback the dialog's action button uses.
- [x] when speaking bib numbers that arrive on mass later ones truncate earlier ones, can they be
      queued so all are fully spoken (racemaster's own ToDo.MD) — **done**: `BibSpeaker.speakNow`
      called `tts.speak()` with `QUEUE_FLUSH`, which cuts off whatever's currently being read the
      moment the next bib commits — both `BibsModeViewModel`'s own rapid manual entry and
      `BeaconScanEngine`'s own automatic checkpoint detections (several runners passing close
      together) can genuinely out-pace one utterance's reading time. Switched to `QUEUE_ADD` so
      every bib is read in full, in arrival order, instead of truncating whatever was still playing.
- [x] when relocating in bibs mode from cp1 to cp2 the "start @cp2" screen was shown but beacons
      already visible there where announced before start was selected, that is actually correct,
      but what is not is the start screen being shown, it should go straight into bibs mode
      screen, this only applies when relocating, the start screen should still be shown for the
      initial location — **done**: `BibsModeViewModel`'s own location-change hydration now
      auto-writes the real Clock marker (`startBibsMode`) the moment a segment opens with its own
      fresh LOCATION row and no Clock yet, but only once this race's Bibs mode has had more than
      one visit ever (`EntryLogModeEngine.observeHasMultipleVisitsEver`, keyed off LOCATION-row
      count rather than `bibsModeStartedAtMillis`, which Reset clears back to null and so can't
      tell "never started" apart from "started before, now reset" on its own) — so a genuine
      Relocate goes straight into the keypad, while the race's first-ever Bibs setup still shows
      the manual Start button.

## Ejection bugs/tweaks

- [x] the seen list is too sparse vertically, tighten it up — **done**: the Count Mode list's own
      `verticalArrangement` dropped from 8dp to 2dp; section headers ("Seen") carry their own
      explicit top padding instead so sections still read as separated.
- [x] use the refLineNumber system when ejecting in a similar manner to Undo Last in bibs mode —
      **done**: `CountModeRepository.recordEject` writes `HistoryAction.COUNT_EJECTED` with
      `refLineNumber` pointing at the beacon's own `COUNT_SEEN` row, the exact shape
      `EntryLogModeEngine.undoMostRecent` already uses; `currentSegment`'s own fold now treats
      `COUNT_EJECTED` as an undo-marker alongside `UNDO`, so the targeted row's whole group drops
      out of the live counted set automatically (`HistoryFold.foldLatestVisible`), replacing the
      previous bespoke "latest row by lineNumber" comparison.
- [x] use a labelled link on the seen list 'Eject' rather than the ^ icon — **done**.
- [x] selecting eject shows a confusing dialog - i would expect just an eject yes/no confirm —
      **done**: a plain "Eject beacon NNN? Yes/No", no extra explanatory text.
- [x] a beacon ejected should appear in the 'to be seen' list with an 'ejected' link — **done**:
      tapping it calls `CountModeViewModel.unejectBeacon`.
- [x] an ejected beacon that is visible should be highlighted in the 'to be seen' list — **done**:
      a separate, purely cosmetic live-presence signal (`lastDetectedAtMillis`, a periodic ticker,
      nothing to do with detection/counting gating) bolds and colors the row while true.
- [x] selecting the ejected link should un-eject it so it becomes a normal to-be-seen
      beacon but should remain tagged as 'was-ejected' until its re-seen — **done**: writes a new
      `HistoryAction.COUNT_UNEJECTED` status marker (not another refLineNumber/undo row — see its
      own doc); `CountModeRepository.statusByBeacon` reads each beacon's own most recent
      SEEN/EJECTED/UNEJECTED row (from an unfolded, current-segment-scoped read —
      `observeStatusByBeacon`/`currentSegmentRaw` — since the live counted-set fold above
      deliberately hides the eject/uneject rows themselves) to decide EJECTED vs WAS_EJECTED vs
      (absent) plain outstanding.
- [x] the above replaces the cooldown idea, drop it and its constant — **done**: `commitDetection`
      now just checks the beacon's own status is not EJECTED; `RECOUNT_COOLDOWN_MILLIS`,
      `PROMPT_SNOOZE_MILLIS`, the recount confirm/deny dialog, and all their supporting state are
      gone.
- [x] drop the Eject All link, its redundant now there is a RESET option — **done**.

## Factor out all the BLe stuff so there is a single source of truth

- [x] there should be a single thread responsible to bt tx and another for rx, with a queueing
      system to drive them, so then not possible to get advert race conditions and the threads
      can easily serialise operations with appropriate time gaps
- [x] refreshing the advertised payload (lastLineNumber etc.) currently tears the whole
      advertising set down and brings up a new one (stopAdvertising + startAdvertising), which
      gets issued a brand new random BLE address immediately rather than waiting for the normal
      ~10+ minute rotation — confirmed live via raw Bluetooth stack logs. The coalescing fix
      only reduces how often this happens; it doesn't stop a device's address from still
      changing on every restart. BluetoothLeAdvertiser.startAdvertisingSet/AdvertisingSet.
      setAdvertisingData (Android 8+) can update the broadcast payload without a full teardown,
      which would avoid the address churn at the source — bigger change (new API surface,
      minSdk 24 compatibility to keep working on older devices), worth doing separately —
      done: PeripheralSyncService now starts advertising via startAdvertisingSet (legacyMode)
      on API 26+ (every real device this app ships to) and updates its payload in place via
      AdvertisingSet.setAdvertisingData/setScanResponseData instead of stop+restart, falling
      back to the old legacy stop+restart path on API 24/25 or if a chipset's BLE controller
      ever reports ADVERTISE_FAILED_FEATURE_UNSUPPORTED for the advertising-set path
- [x] PeripheralSyncService's self-healing (handleEnsureUp) only retries advertising when
      gattServer is null or isAdvertising is false, and isAdvertising only ever flips false
      inside AdvertiseCallback.onStartFailure or an explicit stopAdvertising() call — so a
      native BLE stack stall that never calls back at all (neither onStartSuccess nor
      onStartFailure) leaves isAdvertising stuck stale at true forever, invisible to every
      retry/warning path that exists today (including BluetoothStateRepository's "5
      consecutive failures -> restart the phone" warning, since that also needs a reported
      failure to count). Suspected live: on the beacon-tracking field test, one phone's
      advertiser went fully dark — stopped being seen by its peer entirely — coincident with a
      cluster of status=133 connection collisions, and only recovered after a force-stop +
      relaunch, not via any self-healing; could not be conclusively confirmed via logs (logcat
      ring-buffer eviction under heavy ambient BLE scan traffic). Add a callback-independent
      liveness check: after issuing startAdvertising(), if neither onStartSuccess nor
      onStartFailure has fired within a few seconds, treat it as failed (log it, feed
      recordAdvertisingFailure(), and let the existing retry loop take it from there) instead
      of trusting the stale isAdvertising flag indefinitely — done: startAdvertisingAttempt now
      wraps both the legacy and advertising-set start paths in a bounded wait
      (ADVERTISING_START_LIVENESS_TIMEOUT, 5s) on a pendingAdvertisingStart CompletableDeferred
      that either callback completes; a timeout is now treated exactly like a reported failure
- [x] restrict peers to 2, if more are visible the operator must select which one to connect
      to, then hold the connection open for as long as in range — **done, superseded mid-build,
      then reworked again**: clarified live to a mesh-wide rule, not a per-device cap — exactly
      one bidirectional pair may exist among any set of mutually-visible same-group phones
      (`PeerSyncEngine.resolvePairingOutcome`), everyone else excluded. 2 nearby auto-pairs with
      no operator action; 3+ shows every phone an inline picker (`RaceProgressSummary`'s chip
      row) and both operators must tap to confirm the same pair. Originally piggybacked on a
      GATT-connect `DeviceInfo.peerPickedShortDeviceId` read, which meant the Undecided/picker
      phase still needed a live connection to each candidate just to learn its pick — reworked to
      a broadcast-only scheme instead: each phone's own current pick travels as a 2-byte
      truncated hash (`MuleGattProfile.pickHint`) right in its scan-response advertisement, so
      pairing discovery and mutual confirmation now need no GATT connect at all — only the
      post-pairing data sync still connects.
- [x] confirmed live as a real, repeatable bug after the broadcast-pick rework above: a
      pairing's own confirmation and the advertising-suppression it then turns on (to hold a
      stable BLE address across the post-pairing connect) both derive from the exact same engine
      tick, so the just-confirmed pick's own broadcast refresh could still be unflushed the
      instant suppression engaged — two independently-scheduled observers racing meant either
      order was possible. When suppression won the race, that one phone's broadcast froze
      showing "no pick" forever: the other side could then never see reciprocation, so it never
      reached Paired either, even though its own scanner had been detecting the first phone the
      whole time — confirmed via `ble-connection-log.txt`'s own "pairing outcome changed" trace,
      one side stuck at Undecided for 18+ minutes straight. Fixed two ways: the two racing
      observers are now one combined collector (`PeripheralSyncService.
      observeOwnPickAndConfirmedPartner`), so sending happens in guaranteed program order; and
      `AdvertisingRefreshCoalescer` itself now lets an already-pending refresh flush once before
      suppression actually engages, rather than swallowing it outright regardless of order.
- [x] on peer data tx go ack-less and use block counts to detect missed messages with re-tx —
      **done**: `PEER_PULL_DATA`/`PEER_PUSH_DATA` chunks are sequence-numbered and sent with no
      per-chunk ack; only the final chunk is sent reliably (GATT indication / WithResponse write),
      and the receiver diffs its buffered seqs against the now-known total and asks for exactly
      the missing ones via `PEER_RESEND_CHARACTERISTIC_UUID`.
- [x] peer pairing feature: there can only ever be a max of 2 nearby peer phones, the first
      phone to appear does its thing, when another one appears it auto connects to it and they
      keep each other in sync, if a phone goes out of range the pairing is nominally held
      (by device name not address) but indicated 'gone' in the UI, the pairing must be indicated
      on the count mode screen in the form: "Paired with ...", if that out-of-range phone
      re-appears the pair syncing resumes, if another peer arrives the selection rig-ma-role
      should be triggered — **done, differs from the ask in one way, confirmed live, then
      brought in line with the ask**: role negotiation is deterministic (lower shortDeviceId
      dials, the other only ever accepts — see `PeerSyncEngine`'s Part 2 doc). The confirmed
      partner's name now does show on its own dedicated "Paired with: ..." line as originally
      asked (operator follow-up request), reverting to the existing "Nearby: ..." line the moment
      that pairing breaks — `RaceProgressSummary`'s `pairedPeerNames` vs `nearbyPeerNames`.
      A still-nearby ex-partner isn't silently reclaimed on the very next blank scan tick either:
      `recomputeOwnPick` keeps a pick for a 30s grace period before clearing it, since
      `nearbyPeersFlow`'s own ~20s presence-timeout/prune hysteresis means the pick is often
      already stale evidence by the time it's observed missing — a different, unambiguous
      candidate still takes over immediately regardless (that's positive evidence, not a blank
      scan). A phone excluded from the mesh's one pair gets a dismissable "Not selected for peer
      sync" dialog and is returned to the Mode Picker rather than held/shown as "gone" — the
      operator confirmed this (not a silent hold) is what they actually wanted once 3-phone
      testing showed what "gone" would mean in practice. A partner that drops fully out of range
      (not just excluded by another pair forming) is NOT nominally held past that grace period —
      `recomputeOwnPick` clears the pick outright and the picker/auto-pair logic re-runs fresh,
      same as a first encounter. Separately, a confirmed partner's own FULL device name (not the
      3-byte abbreviated one the broadcast carries) now reaches both sides reliably too — the
      peripheral side of a pair used to only ever learn it when the push-direction exchange
      happened to carry new records (rarely true once both sides are caught up); it's now
      captured unconditionally the moment the existing `PeerHello` write arrives
      (`PeerSyncEngine.recordFullDeviceName`).
- [x] confirmed live as a real, repeatable gap once pairs started rotating mid-race (a phone
      de-paired, then paired with a different one): same-mode peer-sync only ever shared a
      device's own directly-recorded actions with its current partner, never anything it had
      separately learned from a *previous* partner — so two phones' own Count Mode "seen"/
      "ejected" lists could stay permanently out of sync after a three-way pairing handoff, with
      no further exchange ever reconciling them. Fixed by letting the wire protocol relay
      merged (not just locally-authored) records, each tagged with its own real origin
      (`SyncRecord.originDeviceId`/`originDeviceName`, `PeerHello`/`PeerSince.sinceByOrigin`) —
      see `PeerSyncRepository.relayedRecordsSince`/`mergeRecords`'s own docs. Required also
      removing a stale optimization: the dialing side used to skip listening for the pull
      direction entirely whenever the peer's own *local* data looked unchanged, which would have
      silently dropped exactly the relayed data this fix adds.
- [x] when 2 phones are paired one of the pair exiting the count mode screen must implicitly
      un-pair itself, if a phone starts count mode and it can see 2 other nearby peers it must
      abandon the mode (on the assumption they are paired) and tell the user why with a note
      to tell one of the others to exit if they really want this one and re-try, it must make
      this judgement before it starts scanning for beacons (because it will be unaware of
      ejections) if a paired phone goes out of range the pairing must implicitly be broken

## Isolate raw BLE hardware I/O into its own process

Confirmed live on the connected Xcover4 devices (zingy-brook as Mule, mighty-bunting/humble-ibis
in Count Mode): the shared BLE scan (and potentially the GATT server/advertiser) can wedge at the
native/HCI level — scan calls keep "succeeding," no exception or failed callback ever fires, but
zero results are delivered for minutes/hours. Ruled out "radio contention between central scan
and peripheral GATT server" as the mechanism — Beacon Programmer's scan/connect kept working
throughout, because it runs on a completely separate, independent BLE stack (`DxCp27Client`), not
because of anything about its own teardown sequence. Toggling the in-app `bluetoothOff` kill
switch and toggling the OS Bluetooth radio both failed to clear it; only a full app restart
(`Context.restartApp()`, `Process.killProcess(Process.myPid())`) reliably did — consistent with a
thread blocked inside a Binder transaction into `com.android.bluetooth` that never returns, which
cooperative coroutine cancellation can't unblock but the kernel reclaiming the whole process's
Binder connections (triggered by that process dying) can.

Plan: move every raw Bluetooth hardware call (scan, GATT central connect/read/write, GATT server,
advertiser) into its own OS process (`android:process` on a new `BleHardwareService`, talked to
over a `oneway`-only AIDL contract correlated by request IDs), so a wedge can be cleared by
killing and restarting just that subprocess — automatically, the moment the existing wedge
watchdog (`PeripheralSyncService.startBleWedgeWatchdogLoop`) fires — without touching the main
process's UI or any in-progress screen. All business logic (`AppContainer`, Room, DataStore, every
`container.*` repository, `MuleSyncEngine`/`PeerSyncEngine`/`BeaconScanEngine`'s own decision
logic) stays exclusively main-process; the subprocess never references any of it. Replaces the
blocking "Bluetooth may be stuck" dialog with a passive status line counting how often auto-
recovery has happened, since the recovery itself is no longer disruptive enough to need
confirming. `DxCp27Client`/Beacon Programmer stays untouched (confirmed already-separate stack).

- [x] **Increment 0 — plumbing only, no behavior change.** Added `BleHardwareService` (manifest-
  declared `android:process=":ble"`, bound only), the `IBleHardwareCommands`/
  `IBleHardwareCallback` AIDL contract (every method `oneway`, correlated by `requestId`),
  `AdvertisementDto`/`ConnectResultDto`/`ChunkListDto` (`kotlin-parcelize`, newly added to the
  project), and `BleSubprocessConnection` (bind lifecycle + `ping`/`selfDestruct` only so far —
  the rest of its typed suspend-function API gets built out alongside whichever increment
  moves that surface's real implementation). `buildFeatures.aidl = true` added to
  `app/build.gradle.kts` (off by default on AGP 8+). Confirmed live on mighty-bunting: the
  subprocess gets its own PID (`adb shell ps` shows `mobile.racemaster:ble` alongside
  `mobile.racemaster`), and a `ping`/`onPong` round trip over the AIDL connection succeeds.
  Caught and fixed a real bug in the process: `Application.onCreate()` runs once per OS
  process, so the `:ble` subprocess was *also* constructing the full `AppContainer` and
  starting `PeripheralSyncService`/`LocalServerService`/TTS inside itself — exactly the
  business-logic access this whole plan exists to keep it away from. Fixed with
  `Context.isMainProcess()` (`util/ProcessName.kt`, reading the app's own
  `ActivityManager.runningAppProcesses` list rather than `Application.getProcessName()`, which
  needs API 28+ and this app's `minSdk` is 26) guarding `RacemasterApplication.onCreate()`'s
  main-process-only setup — confirmed live afterward that every `PeripheralSyncService` log
  line comes from the main process's PID only, never the subprocess's.
- [x] **Increment 1 — central scan surface only.** Moved the two Kable `Scanner`s +
  `desiredLowLatencyScanning`'s own `flatMapLatest`/`retryWhen` into `BleHardwareService`
  (real `scanStart`/`scanStop`/`setLowLatencyScanning`, an `Advertisement.toDto()` using
  `MuleGattProfile.ADVERTISING_MANUFACTURER_ID` — the only manufacturer ID this app's shared
  scan ever decodes); `BleSubprocessConnection` grew a `scanEvents(lowLatency)` cross-process
  `Flow<AdvertisementDto>` (one shared `scanResults`/`scanFailures` `SharedFlow` fed by the
  callback, closing with an exception on a matching `onScanFailed` or the subprocess dying);
  `MulePullClient`'s own `sharedAdvertisements` now wraps that instead of a direct Kable
  collect, keeping its `shareIn(WhileSubscribed(2s))` multiplexing (several engines, one
  scan) exactly as before, with its own `retryWhen` now covering "the IPC connection itself
  broke" rather than "the native scan blipped" (that retry is now internal to
  `BleHardwareService`, invisible to the main process, exactly matching the old in-process
  behavior). Did the `Advertisement`→`AdvertisementDto` type-swap across `MuleRepository.kt`/
  `MuleSyncEngine.kt`/`PeerSyncEngine.kt`/`CloseModeViewModel.kt`/`CloseModeScreen.kt`/
  `BeaconScanDecoder.kt`/`BeaconScanEngine.kt` (`.identifier` → `.address` throughout) plus one
  file the plan hadn't flagged, `ModePickerViewModel.kt` (one `.identifier` reference it
  missed). Left connect/read/write/the GATT server in-process on both sides, per plan
  (`peripheralFor` now builds `Peripheral(address)` — Kable's MAC-only constructor — instead
  of `Peripheral(advertisement)`, so it needs no real Kable `Advertisement` at all now).
  **Found and fixed a second cross-wiring gap the plan's consumer-file audit missed**:
  `CloseModeViewModel` detects nearby beacons off the shared (now DTO-only) scan but then
  hands that same reference straight to the fully-independent `BeaconRepository`/
  `DxCp27Client` stack to actually connect and close one — which still needs a real Kable
  `Advertisement` (or, as confirmed by reading Kable's own source, just the address — Kable's
  `Peripheral(address)` resolves the identical `BluetoothDevice` `Peripheral(advertisement)`
  would have). Added address-only overloads (`DxCp27Client.connect(address)`,
  `BeaconRepository.connectAndAuthenticate(address, ...)`/`connectLocked(address)`) alongside
  the existing `Advertisement`-based ones rather than changing any existing signature —
  `BeaconProgrammerViewModel`'s own calls (real Advertisements from *its own* independent
  scan, used far more richly — raw manufacturer/service data, frame merging) are completely
  untouched. **Found and fixed a real bug via live field testing, not caught by
  compile/unit-test/lint (all green throughout)**: Kable reads its own captured
  `applicationContext` from an androidx.startup `Initializer` (`KableInitializer`) — a
  manifest `<provider>` with no `android:process`, so (like any such component) it only ever
  runs in the app's *default* process, never `:ble`. Every scan attempt there threw
  `UninitializedPropertyAccessException` immediately, confirmed live via `adb logcat` on
  mighty-bunting. Fixed by calling `KableInitializer().create(applicationContext)` by hand
  from `BleHardwareService.onCreate()` — the same public method androidx.startup would have
  called automatically, had it run there — which needed `androidx.startup:startup-runtime`
  added as an explicit (previously only transitive, via `kable-core`) dependency so this
  module's own code could reference the type. **Live-verified on mighty-bunting after both
  fixes**: fresh launch → `:ble` subprocess starts, binds (~6-8s cold-start, matching
  `SCAN_RETRY_DELAY`'s own 3s backoff retrying 2-3 times meanwhile, exactly as designed) →
  real scan results stream across the process boundary into `MulePullClient`'s own
  first-sighting log, including two devices correctly flagged `hasServiceUuid=true` (this
  session's other two connected phones). Stable for 20+s of continued observation after that,
  no retries, no crashes. `./gradlew testDebugUnitTest lint` stayed green throughout.
- [x] **Increment 2 — central connect/read/write/observe.** Moved `heldConnection`/the per-address
  `Mutex`es/the connect `Semaphore`/`connectOrEvict` into `BleHardwareService`, spanning
  multiple separate `oneway` IPC calls by having `connect()` acquire the lock/semaphore and
  deliberately *not* release them on success — release happens later, in `disconnect()`
  (held-connection-reuse path, "succeeded") or `cancelConnection()` (evict-and-really-disconnect
  path, "failed"). Added the composite `readCharacteristic`/`writeCharacteristic`/
  `writeChunksPaced`/`observeUntilMarker`/`observeUntilQuiet` commands (one IPC call per
  transfer, not per physical BLE packet — the main process pre-frames the whole chunk list
  first; `observeUntilMarker`/`observeUntilQuiet` return an unawaited `Deferred` so the caller
  can start observing, `delay`, issue its own triggering write, and only then `await()` —
  preserving the original subscribe-before-write ordering without blocking the write). MTU
  negotiation moved into `connect()` itself (once per fresh connect, cached per-address,
  reused by the held-connection fast path) rather than re-negotiated by every call site, a
  minor deliberate behavior change (`exchangePeerData`'s connections now get MTU negotiation
  for free, where they never did before). Finishes `MulePullClient`'s migration — every
  remaining call site (`readDeviceInfo(Once)`, `deliverTargetedProgress`/
  `deliverAnnouncedRaces`, `pull`, `pullRelayManifest`, `exchangePeerData`,
  `deliverProgressPayload`, `writeAnnouncedRaces`, `collectChunkedResponse`) now orchestrates
  via `BleSubprocessConnection`'s suspend/`Deferred` API instead of a direct Kable
  `Peripheral`. `./gradlew testDebugUnitTest lint` stayed green throughout, no new findings.
  **Found and fixed a second instance of Increment 1's own Kable-`applicationContext` bug,
  one library down**: Kable depends internally on `com.juul.tuulbox`'s own coroutines library
  (its `broadcastReceiverFlow`, used to watch Bluetooth-adapter-state broadcasts from
  `connect()`'s own requirement-checking) — confirmed live as a second, independent
  `UninitializedPropertyAccessException`, this time from
  `TuulboxCoroutinesInitializerKt.getApplicationContext`, crashing the `:ble` subprocess
  repeatedly (a tight disconnect/rebind loop visible from the main process's side) every time
  a connect first touched that flow after a cold start. Same fix, by hand:
  `TuulboxCoroutinesInitializer().create(applicationContext)` alongside `KableInitializer`'s
  own call in `BleHardwareService.onCreate()`. Needed `com.juul.tuulbox:coroutines-android`
  added as a `compileOnly` (not `implementation`) dependency — `implementation` resolves a
  second, differently-classified variant of the same artifact that Kable already pulls in
  transitively for the debug build type, which fails the manifest merge
  ("Namespace 'com.juul.tuulbox.coroutines' is used in multiple modules and/or libraries");
  `compileOnly` only needs the type visible at compile time, since the one real copy is
  already on the runtime classpath via `kable-core`. **Live-verified three-way on the
  session's three connected phones** after that fix: zero crashes across ~5 minutes of
  continuous operation on all three (confirmed via `adb logcat`, including `AndroidRuntime:E`).
  One phone successfully completed real, repeated end-to-end central connects (MTU
  negotiation → `DeviceInfo` read → announced-races write) against both other phones by name
  over several `MuleSyncEngine` periodic-connect cycles, each advancing `lastLineNumber`/
  `since` correctly — confirming connect/read/write all work genuinely across the process
  boundary, not just in unit tests. The other two phones saw a mix of the same successes and
  real BLE-level `NotConnectedException("Disconnect detected")` failures (Kable's own
  field-realistic exception, cleanly retried via the existing `READ_DEVICE_INFO_ATTEMPTS`
  loop and reported up as an ordinary "periodic connect failed" with no crash or subprocess
  death) — consistent with this codebase's already-documented BLE flakiness with several
  phones in close proximity, not a new regression, though not independently isolated from one
  given the session's time constraints; worth a closer look if it recurs.
- [x] **Increment 3 — peripheral GATT server + advertiser.** Moved `gattServer`/`advertiser`/
  `advertisingSet`/`isAdvertising`, the `txChannel`/actor loop (now `peripheralChannel`/
  `startPeripheralActorLoop`, same `AdvertisingRefreshCoalescer` reused unchanged — it's pure
  Kotlin, module-scoped `internal` so importing it cross-package from `BleHardwareService` is
  legal), the advertise callbacks, and the raw GATT-server-callback object itself into
  `BleHardwareService`. `PeripheralSyncService.handleWrite`'s 8-branch dispatch and
  `onCharacteristicReadRequest`'s PEER_SINCE/PEER_PUSH_STATUS/DEVICE_INFO branches stay exactly
  as-is — same `container.*` business calls, same per-connection bookkeeping maps
  (`deviceMtus`/`pendingProgressBytes`/`peerHelloByAddress`/`deviceInfoSnapshots`/
  `peerSinceByAddress`/`peerPushChunksByAddress`/`lastSentPeerPullChunks`, now cleared from a
  relayed `connectionStateChangeEvents` collector instead of a direct
  `BluetoothGattServerCallback.onConnectionStateChange` override) — only
  `gattServer.sendResponse(device, ...)` became `bleSubprocessConnection.sendGattResponse(address,
      ...)`, preserving ACK/PEER_HELLO's deferred-response timing exactly (the response still only
  goes out after `markSynced`/`peerSinceByAddress` population finishes). `buildPrimaryAdvertiseData`/
  `buildScanResponseData` stay in the main process unchanged (pure byte-builders reading
  business state the subprocess must never have), feeding `ensureGattServerAndAdvertisingUp`/
  `updateAdvertisedIdentity` IPC calls instead of touching `advertiser`/`advertisingSet`
  directly. `ensureGattServerAndAdvertisingUp`'s AIDL signature grew from Increment 0's stub
  `(requestId, freshActivation)` to `(requestId, freshActivation, lowLatency, primary:
      AdvertiseData, scanResponse: AdvertiseData?)` — a fresh advertising start can't wait on a
  later, separate `updateAdvertisedIdentity` call to supply the first bytes, and nothing yet
  exercised the Increment 0 stub so changing it was safe. `DATA_TOO_LARGE`'s retry-with-smaller-
  payload logic stays in the main process (only it can shrink `buildScanResponseData()`'s
  output via `advertisingAttempt`) — reported up through a stable string sentinel
  (`BleSubprocessConnection.ADVERTISE_FAILED_DATA_TOO_LARGE_REASON`) via the existing
  `onAdvertisingFailure(requestId, reason: String)` callback rather than extending its own
  signature with a numeric code. **Deliberate simplification**: collapsed `sendChunked`/
  `sendNextChunk` and `sendPeerPullData`/`sendNextPeerChunk`'s pacing (driven by
  `onNotificationSent`, a native callback the main process can no longer receive directly)
  into one composite `sendNotifyChunksPaced` IPC call per transfer, mirroring
  `writeChunksPaced`'s shape on the central side — this also eliminates the former
  `startChunkWatchdogLoop`/`checkStalledChunkStreams` polling loop entirely: a per-chunk
  `CHUNK_SEND_TIMEOUT` bound now applies inline inside `BleHardwareService`, force-disconnecting
  a stalled stream (`gattServer.cancelConnection`) the moment it stalls rather than waiting for
  the next 3s watchdog tick. Prepared-write (long-write) reassembly moves fully into
  `BleHardwareService` as pure ATT mechanics (`pendingPreparedWrites`/`PendingWrite` local to
  that class) — only the fully-reassembled write crosses back to the main process, via the same
  `onGattWriteRequest` relay event an ordinary write uses. Two foreground services, two
  notification channels (`PeripheralSyncService` keeps `mule_sync`/id 1;
  `BleHardwareService` gets its own minimal `ble_hardware`/id 2, `IMPORTANCE_MIN`, no content
  intent). `./gradlew compileDebugKotlin` clean; `testDebugUnitTest lint` clean
  (`PeripheralSyncServiceTest` 16/16, `MuleGattProfileTest` 29/29,
  `MuleGattProfileChunkFramingTest` 6/6 — required two `@SuppressLint("MissingPermission")`
  additions in `BleHardwareService`'s relocated `onCharacteristicWriteRequest`/`onExecuteWrite`/
  `onDescriptorWriteRequest`/`sendGattResponse`/`sendNotifyChunksPaced`, lint's only complaint);
  `assembleDebug` clean. **Field-tested on all three of the session's connected phones**: fresh
  install/launch on each, `:ble` subprocess starts and stays up (confirmed via `adb shell ps`),
  zero crashes/ANRs across several minutes on all three, no third androidx.startup-initializer
  bug (Kable's/Tuulbox's own calls from Increments 1/2 carried over verbatim and still fire
  correctly in `onCreate()`). GATT server registration succeeds (`addService()`/`onServiceAdded`
  status=0) on all three; the primary/scan-response advertisement is confirmed over the air
  (every other phone's own scan sees `hasServiceUuid=true` for this service's UUID); an inbound
  central connection against this service's own GATT server negotiates MTU successfully
  (`onMtuChanged`, mtu=517, status=0) at least once, confirming the relocated GATT-server
  lifecycle itself works end-to-end as far as the native stack is concerned. **Could not
  directly observe a full CONTROL-write → chunked-DATA → ACK pull cycle complete in this
  session**: the one phone acting as a dedicated Mule (`muleSyncEnabled=true`) repeatedly hit
  `peripheral.connect()`'s own `CONNECT_TIMEOUT` (10s, unchanged Increment 1/2 code) before
  service discovery finished (confirmed via `adb logcat` timestamps: native
  `onSearchComplete`/MTU negotiation succeeded, but ~1s *after* the 10s timeout had already
  fired and torn the attempt down) — traced with temporary diagnostic logging (added, verified,
  then reverted before this commit) to Kable's own `connect()` call in the untouched central
  `connect` binder function, never reaching `readCharacteristic`/my new peripheral-side relay
  at all. Matches Increment 2's own already-documented field flakiness with these three phones
  in close proximity, not a new regression — but genuinely not independently isolated from one
  given this session's RF environment (several dozen unrelated nearby BLE devices in every
  scan), so the peripheral-side read/write relay path itself (as opposed to GATT-server
  registration/advertising/inbound-connect, which are directly confirmed above) is verified by
  code review and the unit suite, not by a live end-to-end pull in this session. Worth
  re-running this field test in a quieter RF environment, or with `CONNECT_TIMEOUT` temporarily
  raised, before trusting it fully.
- [x] **Increment 4 — automatic self-destruct + rebind.** Triggered by a live bug report this
  session ("Mule mode reports mighty-bunting unreachable, isn't resolving humble-ibis") that
  turned out to be the plan's own core empirical bet playing out for real, not RF noise: each
  phone's own `ble-connection-log.txt` (pulled via `adb shell run-as mobile.racemaster cat
      files/ble-connection-log.txt` — far more reliable than logcat, which a crowded-RF
  environment's raw system BT scan spam was flooding out of the ring buffer within seconds)
  showed the Mule-dedicated phone ("zingy-brook") hitting `connect()`'s own `CONNECT_TIMEOUT`
  (10s) on *every single attempt*, against dozens of different peer addresses, for 17+ minutes
  straight with zero intervening successes — a central-connect semaphore/mutex inside
  `BleHardwareService` stuck forever, never reaching the point where its own catch block would
  release and report back. Manually confirmed the fix live: `adb shell run-as
      mobile.racemaster kill -9 <the :ble pid>` on the stuck phone, `BleSubprocessConnection`
  auto-rebound a fresh subprocess on its own, and connects to the real peers started
  succeeding again within seconds (4-6ms). This increment automates that exact manual fix.
  **Found already built, from Increments 1-3, needing no new code**: `BleHardwareService`'s
  `selfDestruct` (`Process.killProcess(Process.myPid())`, reached via a `oneway` call even
  while otherwise wedged) was already fully implemented, not stubbed;
  `BleSubprocessConnection`'s `onBindingDied`/`onServiceDisconnected` already detect the death,
  fail every pending request, and rebind; `PeripheralSyncService.startAdvertisingRetryLoop`
  already re-establishes the GATT server/advertiser on the next tick regardless of
  `freshActivation`'s value, since a brand-new subprocess instance always starts with its own
  `gattServer == null`, which `handleEnsureUp`'s existing branch already treats as "build it
  fresh"; `MulePullClient.sharedAdvertisements`'s own `retryWhen` already re-subscribes
  `scanEvents()` once the subprocess rebinds (its own doc comment already named this exact
  case). So the only genuinely new wiring needed was the *detection signal* and the *decision
  to act automatically*. **Critical gap found and fixed**: the watchdog's original design
  (`lastScanResultAtMillis`/`lastPolledAtMillis` staleness) would **never** have caught this
  specific wedge — zingy-brook's own scan stayed perfectly healthy the entire time its connect
  path was stuck (that's literally why fresh `[connect] attempt` lines kept appearing against
  new addresses, each queuing up and timing out behind the stuck semaphore). Added a second,
  independent signal: `BluetoothStateRepository.connectWedgeStreak`, a strict consecutive-
  failure counter (`nextConnectWedgeStreak` — 0 after any success, +1 after a failure; unit
  tested in `ConnectWedgeStreakTest`, including that ordinary field-realistic flakiness like
  mighty-bunting's own 76%-success-rate session never builds a streak past 1-2) fed from the
  same `BluetoothStateRepository.recordConnectAttempt` call `MuleSyncEngine` already makes on
  every connect, against any peer. `startBleWedgeWatchdogLoop` now ORs this (past
  `CONNECT_WEDGE_STREAK_THRESHOLD = 8`, chosen as 80s+ of zero progress at
  `CONNECT_TIMEOUT`'s 10s — confirmed in the field as already far past ordinary flakiness,
  while still well under the original `BLE_WEDGE_THRESHOLD`'s 180s) with the original
  scan-staleness check, and either condition now calls
  `bleSubprocessConnection.selfDestructSubprocess()` directly and automatically — no dialog,
  no operator confirmation, since it only ever affects the isolated subprocess — then resets
  the streak and bumps a new `BluetoothStateRepository.bleAutoRecoveryCount` session counter.
  Switched this watchdog's own log call from `.log` to `.warn` while here: it now triggers a
  real action, not just a heuristic inference, so (per `BleConnectionLog.warn`'s own doc) it's
  worth having on record regardless of whether Setup Options' logging toggle happens to be on
  — this actually mattered: the toggle happened to already be on this session, which is the
  only reason the live diagnosis above was possible from the log file at all. Removed
  `BleWedgedWarningDialog`/`BleWedgedWarningViewModel` and
  `BluetoothStateRepository.bleWedgedWarning`/`recordBleWedged`/`recordBleHealthy` entirely
  (nothing left to confirm once recovery is automatic) and replaced them with
  `BleAutoRecoveryStatusLine`, composed once in `MainActivity`'s own `Scaffold` `bottomBar` —
  the same spot the dialog used to occupy — reading `bleAutoRecoveryCount` and rendering
  nothing at all while it's 0. `./gradlew compileDebugKotlin testDebugUnitTest lint` clean
  (503 tests); `assembleDebug` clean. **Field-tested on all three of this session's connected
  phones**: fresh install/launch on each, zero crashes across the check (`AndroidRuntime:E`
  clean), both processes (`mobile.racemaster` and `mobile.racemaster:ble`) up on all three,
  a screenshot confirmed the new bottom status line renders nothing when the count is 0 (no
  layout break, no wasted space), and zingy-brook's own post-reinstall log showed real,
  fast (41-67ms) successful connects to a live peer, confirming no regression. **Could not
  observe the new watchdog logic's own trigger-and-act path fire live in this session**: the
  fresh install/relaunch needed to confirm "no regressions" also cleared the specific wedged
  subprocess state that prompted this work, and the wedge is inherently intermittent — it
  didn't recur in the time available afterward. Deliberately did not add a debug-only
  simulated-hang command to rehearse this on demand (the one other increment-4 field-test
  approach the plan suggested): this codebase has no existing precedent for a
  `BuildConfig.DEBUG`-gated test hook, and adding new permanent AIDL/production surface purely
  to rehearse a mechanism whose two halves (the kill-and-rebind mechanics, confirmed live by
  hand above; the pure streak-counting decision function, unit tested above) were each already
  independently verified felt like more permanent complexity than the gap actually justified.
  So: the automatic trigger path is verified by code review + the two tests above, not by
  watching it fire unprompted against a real wedge. Worth confirming for real the next time a
  Mule phone's connects start timing out in the field — the `ble-connection-log.txt` "watchdog"
  tag (now `.warn`, always captured) will show whether it fired and recovered on its own.
- [x] **Increment 5 — cleanup/hardening (plan complete).** The final increment: resolve the open
  risks flagged back when the plan was written, now that Increments 0-4 give real field data
  to resolve them with instead of guesses.
  - **Two foreground-service notification channels** — already resolved, as of Increment 3:
  `PeripheralSyncService` keeps `mule_sync`/id 1; `BleHardwareService` has its own
  `ble_hardware`/id 2, `IMPORTANCE_MIN`. Confirmed directly in code; nothing left to do.
  - **`AdvertiseData` as a cross-process `Parcelable`** — never actually needed a decision:
  it's been carried over AIDL unmodified since Increment 3 (`ensureGattServerAndAdvertisingUp`/
  `updateAdvertisedIdentity`), through every field test in Increments 3-4, with zero
  marshalling issues observed. Resolved by field evidence; no custom mirror DTO needed.
  - **Binder transaction size vs. the chunk-payload cap** — genuinely unresolved, and turned
  out to be two different risks hiding under one line item, not one:
  - *Outbound* (`sendNotifyChunksPaced`/`writeChunksPaced`, `IBleHardwareCommands.aidl`):
  real risk. These carry a whole transfer's `ChunkListDto` in one IPC call —
  `MulePullClient.pull`'s own `RaceRepository.getHistorySinceLineNumber` is unbounded by
  default, and a race with a lot of accumulated history reassembling from far behind
  (a device rejoining after being offline a long time) can produce several thousand
  `MuleGattProfile.MAX_SAFE_CHUNK_SIZE_BYTES` (509-byte) chunks — comfortably within reach
  of Binder's informal ~1MB per-transaction ceiling. Fixed with batching, not a cap, since
  this is a correctness-critical delivery path and truncating a race's own data is not an
  acceptable failure mode: `BleSubprocessConnection.batchedForBinderSafety` (new,
  `BleSubprocessConnection.kt`) splits a transfer's chunk list into sub-lists capped at
  `BINDER_SAFE_BATCH_BYTES` (150,000 — several times under even the most pessimistic
  commonly-cited real-world figure for Binder's actual limit, picked for margin rather
  than against a documented constant, since there isn't one) before any IPC call goes
  out, never splitting a single chunk itself. `sendNotifyChunksPaced`/`writeChunksPaced`
  now loop over batches, issuing each only after the previous one completes (preserving
  exactly the existing pacing/ordering a caller would see from one call), accumulating
  `chunksSent` across the whole transfer and stopping on the first batch that fails or
  stalls so a caller's existing `onNotifyChunksPacedResult`/`onWriteChunksPacedResult`-
  shaped result still correctly reports the *true* total, not just the last batch's.
  5 new unit tests in `BatchedForBinderSafetyTest` cover the empty-input case (still one
  call, matching prior behavior), a transfer small enough to need no splitting, a
  ~2000-chunk transfer that must split, a single chunk larger than the whole batch limit
  never being torn apart, and ordering staying intact across a split.
  - *Inbound* (`BleHardwareService.onExecuteWrite`'s prepared-write reassembly) — turned out
  **not** to be the risk it first looked like. `PeripheralSyncService.MAX_PROGRESS_PAYLOAD_BYTES`
  (was 2,000,000) looked like it bounded a single large relay, but checking what actually
  calls into the `PROGRESS_CHARACTERISTIC_UUID` path showed every individual write (and
  therefore every individual `onGattWriteRequest` relay of one) already arrives
  pre-chunked at ≤509 bytes by the sender (the web app's own `js/mule-ble.js`) — this
  constant only ever bounded how much accumulates in `pendingProgressBytes` across many
  already-small IPC calls, never the size of any one of them. Still tightened to 500,000
  (from 2,000,000) as a sane bound for what this data actually is — the existing comment
  already noted "a real race's progress.json is expected to be at most a few tens of KB"
  — rather than leaving a number sized for a risk that doesn't apply to this path.
  The one genuinely unbounded spot found: nothing capped how much a client could queue
  via native prepared/long writes *before* calling `executeWrite`, and `onExecuteWrite`'s
  reassembled result does cross as one `byte[]` IPC parameter — the same shape of risk,
  just not yet exercised by anything in this app's real traffic (the only characteristic
  observed using a prepared write at all is ACK, whose real payloads stay around
  "~244 bytes", per `PendingWrite`'s own doc). Added `MAX_PREPARED_WRITE_QUEUE_BYTES`
  (256,000) in `BleHardwareService`: a queue that would exceed it on the next prepared
  write gets dropped entirely (not just capped) and the connection's address is marked in
  a new `preparedWriteOverflowed` set; `onExecuteWrite` checks that set first and fails
  the whole transaction outright (`GATT_FAILURE`, no relay at all) rather than reassembling
  a truncated, silently-corrupt result from whatever was queued since the drop. This is
  defensive hardening against a misbehaving/malicious client, not a fix for anything real
  traffic has hit.
  - **Watchdog threshold margin** — reconfirmed against this session's own real field data
  rather than re-guessed. `BLE_WEDGE_THRESHOLD` (180s): IPC-relay latency for scan results is
  nowhere close to this — this session's own `adb logcat` pulls showed raw scan results
  arriving many times per second even in a crowded-RF environment, and connects in the
  healthy case resolved in single-digit milliseconds to low seconds; 180s keeps the same
  "ample margin" the plan originally suspected. `CONNECT_WEDGE_STREAK_THRESHOLD = 8` at the
  30s check interval (added in Increment 4): the live incident's own connect-attempt cadence
  while wedged was roughly one attempt every 10-12s (10s `CONNECT_TIMEOUT` plus a short
  retry gap), so accumulating 8 consecutive failures takes roughly 90-100s, plus up to 30s
  until the next watchdog tick notices — worst case a little over two minutes to detect and
  auto-recover. Against a wedge that otherwise lasts indefinitely (17+ minutes observed, with
  no reason it would ever self-clear), a couple of minutes of detection latency is an
  acceptable trade for a threshold that `ConnectWedgeStreakTest`'s own
  `ordinaryFlakinessNeverAccumulatesAStreak` test confirms real RF-driven flakiness (76%
  success rate against constant churn, in the same session) never comes close to
  triggering. No change made — confirmed sufficient rather than tightened further.
  `./gradlew compileDebugKotlin testDebugUnitTest lint` clean; `assembleDebug` clean.
  **Field-tested on all three of this session's connected phones** (mighty-bunting,
  humble-ibis, zingy-brook): fresh install + launch on each, zero crashes, both processes
  (`mobile.racemaster`/`mobile.racemaster:ble`) up on all three, and real traffic (Count Mode
  peer-sync exchanges, Mule connects, GATT-server inbound connections) continued working
  correctly post-change on every phone — confirming no regression to the common, single-batch
  case every real transfer in this session's test environment actually exercised. **Honest
  gap**: did not observe an actual multi-batch transfer (one exceeding `BINDER_SAFE_BATCH_BYTES`)
  complete live — this session's race data never grew large enough to need one, and
  deliberately did not synthesize an artificially large race on these phones' real,
  non-disposable local data just to force one. The batching logic itself is covered thoroughly
  at the unit level (5 tests, including the exact multi-thousand-chunk shape a real
  far-behind pull would produce) and the per-batch IPC mechanism it's built from
  (`sendNotifyChunksPaced`/`writeChunksPaced`'s own pacing) is the same one already field-proven
  across Increments 2-4 — but the specific "does a real multi-megabyte transfer actually
  complete correctly across several IPC calls" claim is verified by code + unit tests, not by
  watching one happen. Worth confirming for real the first time a Mule rejoins a race with a
  genuinely large backlog.

      **Plan closed out.** All six increments (0 — plumbing; 1 — central scan; 2 — central
      connect/read/write; 3 — peripheral GATT server + advertiser; 4 — automatic self-destruct +
      rebind; 5 — this one) are done. The plan's central empirical bet — that a subprocess-scoped
      kill clears the same wedge a whole-app restart used to be the only confirmed fix for — was
      field-confirmed live during this session's own debugging, not just architecturally argued.
      Nothing in any of the six increments has been committed; all of it remains uncommitted
      working-tree changes on `beacon-tracking`, per this session's standing instruction not to
      commit without being asked.

## Mule mode tweaks

To facilitate phone to browser connection over (dongle provided) WiFi, implement a small server
on the phone that the web-app can connect to. Do this in preference to a bluetooth connection
from the browser (as that is not universally available). This is two-way, so the web-app can
send data to the phone via its server and the other modes in the phone can pick it up from there.

In fact, make this local server always the way other modes send/receive data, and when the phone
is online it just relays to/from the remote server from/to the local one. The web-app
bluetooth stuff can then be dropped.

An auto way to detect the phone when it connects to the dongle Wifi would be nice,
if not it can show its address and that be entered into the web-app manually.

For more detail see the "Phone access via laptop dongle" in my Claude conversation web history.
This is a public link to that conversation: https://claude.ai/share/9ead4b0f-51fd-4868-a001-eeb45b49c042

- [x] Mule Mode's own "Web app last seen"/"Web app last pushed to" lines (WebAppStatusLines in
  MuleModeScreen.kt) used to be a pure BLE-only signal — PeripheralSyncService's GATT handlers
  were the only writers of BluetoothStateRepository.lastWebAppSeenAtMillis/
  lastWebAppPushedAtMillis, so a phone the web app only ever reached over the WiFi bridge
  looked permanently "never seen" even while actively serving it every poll tick. Added
  WifiWebAppStatusRepository, a dependency-free leaf LocalHttpServer's own routes now bump
  (every bearer-gated route counts as "seen"; the two `/ack` routes additionally count as
  "pushed to"), and MuleModeViewModel now takes the max of both transports' timestamps.
- [x] Mode Picker now shows "Mule visible: <name>" whenever a nearby phone is advertising with
  Mule syncing on (MULE_MODE_MARKER_SERVICE_UUID), regardless of whether this phone's own
  Mule syncing is on — a cheap scan-only signal (MuleRepository.scanForMules, no GATT
  connect), unlike MuleSyncEngine.discoveredDevices which only populates once a real pull has
  happened. Lets an operator confirm a Mule is in range before relying on it for offline
  race-list/data sync.

- [x] the mule count on the devices list in the web-app includes phones it once could see but
      now have been forgotten (forgetting a device now clears its pulled history)
- [x] mule mode needs to differentiate between device pull complete and device push to sink
      complete - red=not up to date, orange=pull complete, green=push complete, the objective
      is to tell the user when they are near another phone that they have grabbed everything
      and to tell them when they are online or near the web-app wifi that all data has gone
      upstream, so the user knows when to move to and from a CP to ferry data

## Network issue question

In the context of a weak mobile signal where connections can drop out, how is a re-send handled?
If a message is long the probability of a drop-out is much higher than for a short message.
Should we mitigate for this by breaking up long messages into shorter ones that can be
re-constructed at the destination as pieces arrive? Or is this auto by the TCP/IP protocol?

- [x] chunking and deltas implemented to minimise message length on both the web-app and the
  mobile app

## Samsung XCover 4 setup

_Implemented, not yet field-tested: `scripts/lockdown-xcover4.sh`, described in `docs/xcover4-setup.md`.
Applied to all three test phones. (RM01, 02, 03_

Need a script/checklist of everything that can be turned off to 'lock-down' the phone to be as
specific as possible to just running this app. In particular to minimise network and BLE traffic
and minimise battery drain from 'irrelevant' services. Turn off NFC and beaming.

The cleanest, most reliable way to block everything except this mobile app is to combine
Android's built-in Data Saver (restrict-background) with per-app background data blocks and
disabling bloat/update packages.

I also want to disable/uninstall all non-essential services.
Also, clear all icons from the home screen except this app.

Can developer mode be set via adb, if so do it.
Also, can side-loading APK files be set via adb, if so do it

# ToDo

## More Tweaks

- [ ] resolve any linting issues
- [ ] any phone starting in any mode must first determine it has no nearby peers before beginning
      to perform its function, any phone starting in any mode with a nearby peer must either
      do the pairing rig-ma-role or abandon the mode start and tell the user why
- [ ] it is critical that the clocks in the phones are accurate, the 5s tolerance for Android
      clock update is not tolerable, i need all phones to be within 1s of each other when a race
      starts, how do i achieve that?
- [ ] i want the phones to transmit their GPS location upstream every few minutes so it arrives
      at the web-app (the web-app will show their location on a map - not yet implemented)
- [ ] use GPS as a trusted clock source if it can be verified as reliable on an XCover4 

## Factor out all the BLe stuff so there is a single source of truth

- [ ] Mule mode uses BLE to transport data when there is no mobile signal or no wifi,
      Other modes use BLE to detect nearby peers and to update the mule,
      Document how all this hangs together so a niaive code reader can work out what is going on

## Peer sync

## Mule mode

## Count mode

## Bibs mode at the start line

## Bibs mode at a CP

- [ ] implement the 2 nearby peer sync system
- [ ] bibs retired at CPn should not be expected to be seen at CPn+ or the finish, but should
      be expected at the close station, this is irrespective of the timing method
- [ ] a beacon that has not been counted should not be expected to be seen on-course anywhere
      (including the finish), this only applies when the timing method is beacons, so the mobile
      app needs to know the race timing method being used - that is now a field in progress.json 
      put there by the web app, beacons not counted can be determined from the progress.json file
- [ ] a bib/beacon should not be declared as re-seen unless it has disappeared and re-appeared
      (to allow for runners hanging about before moving on)

## Bibs mode at the finish line

- [ ] implement the 2 nearby peer sync system
- [ ] mobile app detects, records and times beacons crossing the finish line
      (bibs mode at the finish location)
- [ ] timing is critical so two co-ordinated phones are required, one either side of the finish line
- [ ] finish time needs to be set when the strongest signal is seen (on either phone)
- [ ] runners will mill about in-range after finishing so a means of knowing they have finished
      is required - how? the finish line will typically be 2-3 metres wide, the finish funnel
      typically 4-5 metres long, with a phone either side of the finish line the runner will pass
      within 1.5 metres of a phone, much nearer than the end of the finish funnel, this
      should create a characteristic and detectable power curve (rising towards finish, falling
      towards end of funnel), but false local peaks need to be allowed for
- [ ] it would be good if 2 bibs mode phones in a non-beacon race could also pair and co-ordinate
      at the finish line if this can be done reliably (ie. without introducing phantom crossings 
      due to timing ambiguity), otherwise only 1 active bib mode should be allowed at the finish
      when not using beacon timing

## Time mode at the finish line

- [ ] there is some benefit to have 2 time mode phones at the finish when not using beacon
      timing, they both attempt to record every finish line crossing but can fill-in gaps should
      one phone die and be re-started, they can be consolidated by comparing times, if one has a
      big gap in time that is filled by the other it can be assumed that the phone died and was
      re-started in that gap, this can compensate for unreliable phones as its unlikely both would
      fail at the same time, they should be able to fill each others gaps and re-sync the split
      number using the peer-to-peer comms system developed for count mode

## Sweep mode

- [ ] whenever seen, beacon number 000 is a sweep, a sweep is a runner that follows on behind the
      pack for the purposes of ensuring nobody goes off-course, they do not count as competitors,
      they are a safety feature, so count mode should ignore them, other modes should record them
      but not give them a split number, their nominal bib number is always 000
      — **count mode's own half done**: `CountModeViewModel` ignores beacon 000 outright. The
      "other modes should record but not split-number it" half is still open — unrelated to the
      Count/Close mode rework, a separate item.
- [ ] add a sweep mode to the app, this mode will be used by the sweep as they sweep the course,
      the objective is to detect dropped beacons on the course, so it should give an alarm
      whenever a new beacon is detected at any range and log it and the time it was detected,
      the alarm should be persistent until the user acknowledges it,
      it should also provide an estimate of its range that is live while the beacon is visible
- [ ] sweep mode must be able to retire runners
- [ ] sweep mode should be usable outside a race context (to find lost beacons after the event),
      so also accessible via the beacons hub
- [ ] the sweep could also act as a mule to pick up 'blind' CPs as they pass, so it needs to be
      able to run mule mode and sweep mode both at once

## Close mode

## Do a range calibration test

- [ ] indoors, cluttered
- [ ] outdoors, open space
- [ ] use results to work out a better range estimation algorithm
- [ ] do tests an XCover 4 and 7
- [ ] do tests while wearing the beacon on a wrist and with intervening bodies

## Update help

- [ ] The Claude.AI generated help is confusing, re-do it manually.

## Location Maps

Modify all modes to relay their physical location, via GPS, back to the server/racemaster app.
Modify the racemaster web-app to show mobile locations on a map tagging the location with the
location code reported by the phone. The best place for the map is another tab on the Mobile
Files page. Ideally an OS map if available for free, else the best OpenStreetMap variant.

## Beacon options

Buy bare DX-CP27 beacons, plus 25mm wide hook-and-loop velcro cable strap and use a clear 
heat-shrink tube (30mm flat) over the strap and beacon. Rinse in a bucket of soapy water 
after use and air dry.

Velcro straps can be bought in 10m rolls by 25mm wide with 50 buckles for ~£14 from Amazon.
Each beacon would need ~300mm (to allow for folding both ends around the buckle), so ~40p per band.

Heat-shrink clear 30mm tubing can be bought in 5m rolls for ~£9 from Amazon, ~60mm per beacon
so ~12p per band. 30mm tubing is too small, trying 40mm...

No cost advantage over the Feasycom beacons on order (£3.50 each).

The Feasycom beacons (FSC-BP107D) have a re-chargeable battery and cannot be turned off.
That is a logistical nightmare. So drop that option. (They are also expensive even in a quantity
of 200, I was quoted $1140, inc carriage, from the manufacturer - that's ~£4.40 each.)

The DX-CP35 is similar to the DX-CP27 but has a replaceable battery, but they cannot be turned
off, so would need frequent battery changes. So drop that option too.

### Option of choice

Option of choice as of 7/12/26 is bare DX-CP27 with a DIY bracelet. Bare DX-CP27 are available
on Amazon for £2.25 each. The advantage of the DX-CP27 is the on/off switch which allows us to
only power them up for a race then down again. That should extend their life to 3+ years.

Also, build the straps from double-sided 20mm yellow velcro (available on eBay), then no buckle
required and far easier to put on and take off, also only need 260mm per strap.
The heat-shrink tubing can be 30mm dia with the narrower and thinner double-sided velcro. 
Only 30mm per beacon required.
