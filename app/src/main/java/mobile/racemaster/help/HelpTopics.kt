package mobile.racemaster.help








/** Short, scannable guidance for one screen (or a small group of closely related screens) —
 *  the opposite of the old essay-per-topic Help screen nobody actually read. The same
 *  [HelpTopic] renders both as a per-screen on-demand popup (see
 *  [mobile.racemaster.help.HelpTopicDialog], wired via each screen's own top bar) and
 *  as one entry in the full [HelpScreen] index — write it once, it never drifts between the two. */
data class HelpTopic(val title: String, val tips: List<String>)

/** One topic per screen, except where several screens share a single topic because they're
 *  really the same concern seen from different places (e.g. Setup Race and Move both just
 *  edit a race's name/location/mode) — see each screen's own `helpTopic` wiring for which one it
 *  uses. [all] is what the full Help screen indexes, in the order a new operator would actually
 *  meet each screen. */
object HelpTopics {
    val Overview = HelpTopic(
        title = "Overview",
        tips = listOf(
            "Any number of phones can log a race side by side: Time Mode times finishers " +
                "like a stopwatch, Bibs Mode records bib numbers in order — location-aware, " +
                "so a station out on the course logs \"Pass\" instead of Start/Finish.",
            "Every race has a location (e.g. \"Finish\", \"CP1\") so different stations' logs " +
                "can be matched up afterwards.",
            "Keep the screen on for the whole race.",
            "In Time Mode, an external clicker or the volume buttons can stand in for tapping " +
                "SPLIT — see Time Mode's own help.",
            "Mode Picker's \"I am <name>. Visible mule is …\" line shows who this phone is and " +
                "which Mule phones it can currently see (\"none\" if no Mule is in range) — a " +
                "quick check before relying on one.",
            "Exit on Mode Picker (or Back there) asks first, then stops the app completely — " +
                "Bluetooth syncing, its notification and the background Bluetooth process — " +
                "rather than just hiding it.",
        ),
    )

    val SetupDevice = HelpTopic(
        title = "Setup Device",
        tips = listOf(
            "Setup Name: the label every other phone and the web app sees this device by. A phone " +
                "starts with a name worked out from its Android id, so it gets the same name " +
                "back after a reinstall; Default Name puts that name back in the field after " +
                "you have typed another (a name you choose yourself is lost on uninstall).",
            "Setup Server: only needed if this phone pushes data to the server directly, or " +
                "(with Mule Mode on) also relays other phones' data — skip it to stay purely " +
                "Bluetooth. See \"Setup Server\" below for details.",
            "Options: Mule Mode on/off, Bluetooth on/off, server sync on/off, and more — see " +
                "\"Options\" below.",
            "Connect to Web App via WiFi: lets the Racemaster web app on a laptop reach this " +
                "phone over WiFi — for a laptop on a dongle network with no internet. Join " +
                "this phone to the dongle's WiFi and leave Racemaster open: the web app's " +
                "Mobile Files page (\"Scan for phones (WiFi)…\") finds it by itself, with " +
                "nothing to type. The connection can be turned off here too.",
            "Once a server's set up, every mode screen shows its own \"Server: …\" status line " +
                "— now naming which account it's logged in as (\"Online — name\"), or \"Not " +
                "logged in\" / \"Login expired\" if it isn't; if the last-seen time looks " +
                "stale, something's stopped.",
            "Below that, three status rows flag anything that could quietly break things " +
                "mid-race: \"Keep screen on\" (the screen can sleep without it), Bluetooth " +
                "(Mule Mode can't scan, host, or sync without it), and Notifications (API 33+ " +
                "only — the ongoing sync notification just won't update text without it). Each " +
                "shows Grant if missing, or Revoke to re-test the grant by hand.",
            "Under those, plain status lines show this phone's Race, Server and login, " +
                "Bluetooth (visible, or pulling from nearby phones), Connection health (recent " +
                "failed connects out of attempts — if it's high, try a different Mule phone), " +
                "Server sync, and Battery: charge, estimated health, and hours remaining at the " +
                "current drain (\"gathering data…\" until it has enough readings).",
        ),
    )

    val SetupServer = HelpTopic(
        title = "Setup Server",
        tips = listOf(
            "Enter the Racemaster server URL plus a username/password — only needed if this " +
                "phone pushes its own data to the server, or (with Mule Mode on) also relays " +
                "other phones' data to it.",
            "Log-in saves these and starts using them straight away; tap a field's history " +
                "dropdown to reuse a URL or login typed before.",
            "No Server clears any saved login and reverts to pure device-to-device " +
                "Bluetooth syncing.",
            "\"No internet connection detected\" just means logging in right now will " +
                "probably fail — it doesn't block typing or saving.",
        ),
    )

    val Options = HelpTopic(
        title = "Options",
        tips = listOf(
            "Enable/Disable Mule Mode: turns scanning for and pulling data from nearby " +
                "devices on or off.",
            "Bluetooth and server sync each have their own on/off toggle, independent of " +
                "each other and of Mule Mode.",
            "Force sync now triggers an immediate push (and pull, if muling); Stop/Resume " +
                "auto-sync pauses or resumes the automatic background cycle.",
            "Fast peer sync is a separate on/off switch for Count/Bibs Mode's same-race " +
                "pairing feature — on by default. Turn it off only to rule out peer-sync " +
                "itself while troubleshooting; it stops both the pairing/picker UI and merging " +
                "with a nearby same-mode phone.",
            "Bluetooth logging is off by default — turn it on only while actively chasing a " +
                "connection problem. The recorded trace (connects, collisions, advertising) " +
                "shows up as a file in Race History to view, share, or delete once you're done.",
            "Speak bibs aloud reads each digit of a recorded bib out loud instead of just " +
                "beeping — useful at a quiet checkpoint, not recommended at a busy finish line. " +
                "Pick Male/Female voice once it's on; \"Fix text-to-speech\" appears if the " +
                "phone's own speech engine is disabled and needs enabling in system settings.",
            "\"Skip races older than\" and the heartbeat interval are tuning knobs — the " +
                "defaults are fine for most races. A longer heartbeat (say 300 seconds) saves " +
                "mobile data on a SIM phone; the web app judges the phone Offline after three " +
                "of its own beats, so it does not flag it early.",
            "Software update asks the server you are logged in to whether a newer build of " +
                "this same app (debug or release) is published. It also checks once a few " +
                "seconds after the app starts, but never while Server sync is off. Review " +
                "update shows what changed; nothing is downloaded until you confirm there " +
                "(about 20 MB, so mind the data plan), and installing restarts the app, so " +
                "never do it mid-race. The Mode Picker shows the same section only when an " +
                "update is on offer.",
            "The clock line at the bottom shows how well this phone's time of day agrees " +
                "with the server's. Every time the phone records is corrected to the server's " +
                "clock, so all phones agree to well under a second even when their own clocks " +
                "differ by a few seconds. Red means it is not synced (no contact with the " +
                "server since the app started, or too long ago): connect it to the server " +
                "before the race starts.",
        ),
    )

    val SetupRace = HelpTopic(
        title = "Setup Race / Move",
        tips = listOf(
            "One race per device at a time — name, location and mode are all set here; type " +
                "any Seniors/Juniors suffix straight into the name. Bibs Mode at \"Pen\" or " +
                "\"Close\" behaves as Count Mode/Close Mode did before — location now decides " +
                "that, not a separate mode.",
            "Scan for a race lists recent races from the server or from nearby Mule phones " +
                "(including one the web app has announced) — pick one to fill in its exact name " +
                "so this phone's data lands in the right place. With no server and no Mule in " +
                "range, just type the name.",
            "Disabled while a race is already active — Reset it first, or use Progress's own " +
                "\"Resume\" if it was stopped by accident.",
            "Move (\"This Race\" in every mode's own top bar) edits name/location/mode " +
                "mid-race — location can change any time, name locks once the race has started.",
            "Moving to a location already visited picks up exactly where it left off, " +
                "instead of starting over.",
        ),
    )

    val TimeMode = HelpTopic(
        title = "Time Mode",
        tips = listOf(
            "START begins the stopwatch and logs a fixed \"Start\" marker (S0); SPLIT logs " +
                "the current time every tap.",
            "RESET closes this segment and starts a fresh count — nothing is deleted; tap it " +
                "again to walk back through earlier segments.",
            "Undo last removes only the most recent split, back to this segment's own Start.",
            "A USB or Bluetooth clicker (or the volume buttons) can stand in for tapping SPLIT.",
            "Tap any split row to give it a short note.",
            "Move (\"This Race\" in the top bar) edits this race's name/location/mode mid-race, " +
                "same as every other mode.",
        ),
    )

    val BibsMode = HelpTopic(
        title = "Bibs Mode",
        tips = listOf(
            "START opens the keypad — type a bib's 3 digits (leading zeros for numbers under " +
                "100, e.g. \"007\") and it auto-saves the moment the 3rd digit is entered.",
            "The small Start/Pass/Finish buttons set what a bib auto-saves as, set " +
                "automatically from the race's own Location — tap to switch.",
            "If the default guessed wrong, tap Event right after to correct the type, or tap " +
                "any logged row afterward to fix it.",
            "A repeated bib for the same event is flagged \"dup of S…\", not blocked — a Start " +
                "and a Finish for the same bib is normal.",
            "At a checkpoint, a bib can also be recorded automatically from its beacon the " +
                "moment it's reliably detected — same announce/beep as typing it in. A bib " +
                "already in this segment's list, by beacon or by typing, won't record again " +
                "until that entry's undone.",
            "RESET closes this segment and starts a fresh count; Undo last removes only the " +
                "most recent entry. There is no backspace: C clears the digits, retype the 3.",
            "At the Start location a start is recorded the moment the 3rd digit is typed, and " +
                "GO (the keypad's bottom-right key, or the volume keys / a clicker) then sets " +
                "that entry's time to now — type the bib, then press GO at the real start " +
                "instant. Picking an event such as Seniors and pressing GO stages a mass start " +
                "the same way. GO works once per entry. Start only records starts.",
            "When the race's timing method is Beacons, the Start phone also listens for " +
                "beacons: a bib whose beacon is not in range is refused (the runner may not be " +
                "wearing it) unless you choose Start anyway, which records it flagged " +
                "\"no-beacon\". The right-hand list shows the bibs in range that have not " +
                "started, nearest first.",
            "Opening Bibs Mode at Start or Finish while two or more phones are already paired " +
                "there shows \"Already too many phones here\" — ask one of them to exit, then " +
                "try again.",
            "Two Bibs phones at the same race/station share what they've each recorded over " +
                "Bluetooth automatically — \"Paired with: <name>\" near the top means it's " +
                "actually working; \"Nearby: <name>\" means a same-race phone is in range but " +
                "not yet confirmed. With three or more such phones nearby, every one of them " +
                "shows a picker — tap the ONE phone to pair with; a phone left out gets a clear " +
                "notice and returns to Mode Picker. Leaving this screen (Home, Back, or Stop), " +
                "or walking out of range, un-pairs automatically.",
        ),
    )

    val MuleMode = HelpTopic(
        title = "Mule Mode",
        tips = listOf(
            "Mule Mode is an on/off toggle, not a separate recording mode — a phone can record " +
                "its own race and relay other phones' data at the same time.",
            "Turn it on for a phone with internet access sitting near a phone that has none.",
            "It syncs automatically with every nearby RaceMaster phone over Bluetooth — no " +
                "pairing needed.",
            "The timestamps on this screen (\"Last push to server\", \"Web app last " +
                "seen/pushed\") are the quickest way to tell it's actually working — if one " +
                "looks old, something's stopped.",
        ),
    )

    val RaceHistory = HelpTopic(
        title = "Races / History",
        tips = listOf(
            "Lists every race this device has recorded or received, plus any progress files " +
                "it's been sent.",
            "Each split/entry is colour-coded: red — still only on this phone, orange — " +
                "picked up by a Mule but not yet confirmed further, green — confirmed reaching " +
                "the server or a connected web app.",
            "\"Resume\" brings back a race that's still active but isn't this device's current " +
                "one (e.g. after switching away without resetting first).",
            "Deleting a race removes it everywhere — here, the server, any Mule, and the web " +
                "app — but it stays listed as pending delete until the server or a Mule has " +
                "taken the deletion. \"Delete now\" on a pending row removes it from this phone " +
                "only. A race still active in a mode asks you to Reset it first (its history is " +
                "kept), then offers the delete again. It cannot be undone.",
            "A same-mode peer's own activity (what Count/Bibs Mode's Bluetooth pairing has " +
                "taught this device from another phone) lists separately, one row per peer — " +
                "a read-only diagnostic view with its own delete, not part of any race's own " +
                "history.",
            "\"Announced\" rows show each race the server, a Mule (over Bluetooth) or the web " +
                "app (over WiFi) has told this phone about this session — what it is, where it " +
                "came from and when. Read-only, and it starts empty again after the app restarts.",
            "If Bluetooth logging is turned on (Options), its connection-trace file appears " +
                "here too once something's actually been recorded — view, share, or delete it " +
                "from here.",
            "\"Delete stale\" (top bar, shown only when there's something to sweep) bulk-" +
                "removes every race or Mule-pulled source untouched long enough to already be " +
                "skipped from server sync — a routine cleanup, not a sign anything's wrong.",
        ),
    )

    val HistoryLineFormat = HelpTopic(
        title = "Reading a history line",
        tips = listOf(
            "L001 is this row's permanent line number — never reused or renumbered, the one " +
                "true order every row is sorted by.",
            "S001 is the split number within the current segment — it restarts after every " +
                "Reset/relocate. The Start marker itself is S000; a row that isn't itself a " +
                "split (New Race, Location, Ping, and Stop/Reset boundary markers) shows " +
                "\"S–\" instead.",
            "Then the action, the bib number (\"–\" for a Time row or a boundary marker), the " +
                "time elapsed since this segment's Start (\"–\" where that doesn't apply), and " +
                "the wall-clock time it was recorded.",
            "Colour shows how far it's travelled: red — only on this phone, orange — picked " +
                "up by a Mule but not yet confirmed further, green — confirmed reaching the " +
                "server or a connected web app.",
            "Below that, as they apply: an operator's own note (or \"Undo L…\", for a row " +
                "that undid an earlier one), \"dup of S…\" for a repeated bib, \"Edited from " +
                "L…\" for a correction, and \"Synced to: …\" naming exactly which device(s) " +
                "this one row has reached.",
            "A run of consecutive Pings that all share the same colour collapses into one row " +
                "spanning the whole run — \"L010 - L014\" and the first and last Ping's own " +
                "times — rather than listing every identical heartbeat separately.",
            "A same-mode peer's own activity (Race History's \"Peers\" list) shows a simpler " +
                "read-only line instead — just the time, the action, and its beacon/bib number, " +
                "with no line number, colour, or \"Synced to\" of its own; it's someone else's " +
                "record relayed here, not this device's own history.",
        ),
    )

    val BeaconOperations = HelpTopic(
        title = "Beacons",
        tips = listOf(
            "Five jobs share this hub: Check (confirm a beacon's on and its number matches its " +
                "label), Close (post-race battery read + power-off) and Count (pre-start " +
                "headcount) — both also their own Setup Race mode now, for a phone dedicated to " +
                "that job all race long; Close's own button here is a shortcut straight to it " +
                "that works regardless of the active race's own mode, since it may genuinely be " +
                "needed outside a race context, while Count's button just points you to Setup " +
                "Race instead, since Count only ever makes sense against a race already set up " +
                "for it — Program (write a beacon's number ahead of a race), and Range " +
                "Calibration (a data-collection tool, not a race-day job).",
        ),
    )

    val ProgramBeacons = HelpTopic(
        title = "Program Beacon",
        tips = listOf(
            "Scan, then tap a beacon to connect — it authenticates automatically and shows its " +
                "real current configuration, including battery. A beacon whose name already " +
                "looks like one this app programmed goes straight for that password; anything " +
                "else tries the factory default first. If that single guess is wrong, the " +
                "password field that appears pre-fills with whichever guess wasn't tried, as a " +
                "starting point to correct from.",
            "An info icon next to every beacon in the scan list decodes every advertisement " +
                "it's broadcasting, straight from the scan packets, with no need to connect — " +
                "its name, iBeacon, Eddystone, ACC and User frames, each labelled with an " +
                "estimated advertising interval once it's been seen twice. Seeing every type " +
                "needs Location permission, which this app asks for up front.",
            "Programming rewrites the password away from the default, then writes a single " +
                "device-name frame into slot 1 — \"RM.\" plus the Beacon Number you enter " +
                "(0-999) plus the signed Measured power you enter or calibrate — at a 200ms " +
                "interval, TX power +2.5dBm (re-programming an older beacon rewrites its " +
                "power), and its trigger explicitly off so it advertises " +
                "continuously, not just on a button click or being picked up. Every other slot " +
                "is cleared.",
            "Measured power is entered as a plain number (0-90) — no sign needed, it's always " +
                "treated as negative. It needs calibrating per TX-power setting, not guessed: " +
                "hold the beacon exactly 1 metre from the phone and tap Calibrate; it stays " +
                "filled in for the next beacon too, so you only need to do this once per " +
                "session.",
            "Power Off and Factory Reset sit next to Set Program, each behind its own " +
                "confirmation — Power Off needs the beacon's own button pressed to bring it " +
                "back on, Factory Reset wipes the password and every slot back to firmware " +
                "defaults.",
            "Watch the log at the bottom — Set Program re-reads the beacon afterward and " +
                "only reports success once the written values are confirmed, not just acked. " +
                "It lists newest first and keeps itself scrolled to the top while you're " +
                "watching it live.",
            "Mule Mode is paused — both syncing and being visible to other Mules — for as " +
                "long as this screen stays open, and resumes automatically once you leave. " +
                "The two were found to compete for the same Bluetooth radio, badly enough to " +
                "throw off the scan list's advertising-interval estimates.",
        ),
    )

    val IdentifyFob = HelpTopic(
        title = "Check Beacon",
        tips = listOf(
            "Hold one race beacon close to the phone — its Beacon Number (the same number " +
                "entered on Program Beacon when it was programmed) shows as big as the screen " +
                "allows, so it's easy to check against the beacon's own label.",
            "Lists every beacon within half a metre, nearest first — if more than one shows " +
                "up, move the others further away so only the one you're checking is listed.",
            "Read-only: this doesn't pair a bib to a beacon — that pairing happens at " +
                "registration in the Racemaster web app, not on the phone.",
        ),
    )

    val CloseMode = HelpTopic(
        title = "Close Mode",
        tips = listOf(
            "Lists beacons held close to the phone — within half a metre, the same range as " +
                "Check Beacon — nearest first, so hold the beacon you're closing against the " +
                "phone. Tap Close beside one to connect, read its battery, and power it off — " +
                "there is no confirmation. The result is logged here and syncs to the server the " +
                "same way any other recorded entry does. A beacon you have just closed leaves the " +
                "list at once and is ignored for a few seconds while it powers down.",
            "A beacon already closed this race still shows up if it's heard again (\"closed " +
                "×N\") — e.g. a runner who went straight to this station without crossing the " +
                "finish line first. Closing it again is fine; it just adds another record. " +
                "Everything closed so far stays in the list below the nearby list until you leave " +
                "Close Mode, with a running \"N of M closed\" count shown up top.",
            "The web app should be connected to this phone over WiFi: it is how runner split " +
                "times are printed. The screen says whether it is, and warns in red when it " +
                "has not been heard from for two minutes.",
            "Set up as its own Setup Race mode, location fixed to \"Close\" — lets a dedicated " +
                "close-station phone be told apart from every other device in the web app's own " +
                "device list, since it never logs a Bib or Time entry of its own.",
            "\"This Race\" in the top bar opens Move — rename, relocate, or switch this race's " +
                "mode without stopping, the same screen Bibs/Count Mode's own Move opens. " +
                "STOP, at the bottom of the screen, is the only way to actually leave Close " +
                "Mode, since it has no Reset. Also reachable without a race in Close mode at " +
                "all via the Beacons hub's own \"Close\" shortcut, in which case STOP stays " +
                "disabled unless the race that's genuinely active right now is Close.",
        ),
    )

    val CountMode = HelpTopic(
        title = "Count Mode",
        tips = listOf(
            "A pre-start headcount: shows a running count of unique beacons seen nearby, no " +
                "tapping required — just walk runners past the phone one at a time. Beacon 000 " +
                "(the sweep) is never counted.",
            "Does nothing at all until this race has an actual beacon expectation list (from " +
                "progress.json) — with none yet, nearby beacons are simply ignored rather than " +
                "being counted against a total of 0.",
            "Only close-range beacons count, and each one only once — a beacon that's already " +
                "been seen doesn't add to the total again, so lingering near the phone is " +
                "harmless.",
            "A seen beacon can be ejected (tap it, confirm) if it shouldn't count — e.g. " +
                "withdrawn before the gun. An ejected beacon that's still detected nearby is " +
                "bolded as a cue it's back and ready to un-eject (tap, confirm again); either " +
                "way it carries the same red/orange/green sync colour as the Seen list below it. " +
                "Once un-ejected it moves to Not Seen until it's detected again, with a link to " +
                "eject it once more. A beacon only the paired phone has seen can be ejected from " +
                "this phone too.",
            "Set up as its own Setup Race mode, location fixed to \"Pen\" — lets a dedicated " +
                "headcount phone be told apart from every other device in the web app's own " +
                "device list, since it never logs a Bib or Time entry of its own.",
            "\"This Race\" in the top bar opens Move — rename, relocate, or switch this race's " +
                "mode without stopping. STOP and RESET sit side by side as buttons at the " +
                "bottom of the screen instead: STOP clears this race's mode (beacons already " +
                "seen stay recorded, and still count if Count is set up again later); RESET " +
                "additionally clears the running tally itself, so restarting genuinely starts " +
                "from zero rather than resuming — both return to Mode Picker.",
            "Unlike Close, there's no standing shortcut to this screen from the Beacons hub — " +
                "Count only ever makes sense against a race already set up for it, so the " +
                "Beacons hub's own \"Count\" button just points you back to Setup Race instead.",
            "Two Count phones on the same race share what they've each seen over Bluetooth " +
                "automatically — \"Paired with: <name>\" near the top means it's actually " +
                "working; \"Nearby: <name>\" means a same-race phone is in range but not yet " +
                "confirmed. With three or more such phones nearby, every one of them shows a " +
                "picker — tap the ONE phone to pair with; a phone left out gets a clear notice " +
                "and returns to Mode Picker. Leaving this screen (Home, Back, Stop, or Reset), " +
                "or walking out of range, un-pairs automatically.",
            "Starting Count Mode with 2 or more same-race phones already nearby assumes " +
                "they're already paired with each other and won't even start scanning — " +
                "\"Already too many phones here\" sends you back to Mode Picker to ask one of " +
                "them to exit first, then retry. And if this phone goes quiet — no peer, no " +
                "beacons seen, for a while — it offers \"Left the pen?\" to exit cleanly rather " +
                "than carry on unattended.",
        ),
    )

    val RangeCalibration = HelpTopic(
        title = "Range Calibration",
        tips = listOf(
            "A data-collection tool, not a race-day job: the shipped distance estimate shown " +
                "elsewhere in the app is known to be inaccurate, and this records real " +
                "(context, measured distance, beacon, signal) samples to work out a better one " +
                "later, offline — it doesn't fix the estimate itself.",
            "Pick the Context that matches where you're standing, enter the distance you've " +
                "actually measured to a beacon, then tap Record on that beacon's row below. " +
                "\"Today's estimate\" next to each beacon is the app's current (inaccurate) " +
                "formula, shown only so you can see at a glance how far off it is right now.",
            "Share sends every sample recorded so far — this session and every earlier one, " +
                "the file keeps accumulating across app restarts — as a CSV you can analyse " +
                "afterward. Clear wipes it, behind a confirmation, to start a clean session.",
        ),
    )

    val all: List<HelpTopic> = listOf(
        Overview, SetupDevice, SetupServer, SetupRace, BeaconOperations, IdentifyFob,
        ProgramBeacons, CloseMode, RangeCalibration, Options, TimeMode, BibsMode, CountMode,
        MuleMode, RaceHistory, HistoryLineFormat,
    )
}
