package mobile.racemaster.help








/** One version's worth of user-visible highlights, newest first — see [HelpScreen]'s own
 *  "What's New" card. Add a new entry here (at the front of [WhatsNew.versions]) whenever a
 *  release has something a marshal would actually notice; a pure internal/bugfix bump doesn't
 *  need one. Deliberately starts from the current version rather than reconstructing one for
 *  every past release. */
data class VersionNotes(val version: String, val highlights: List<String>)

object WhatsNew {
    val versions: List<VersionNotes> = listOf(
        VersionNotes(
            version = "0.0.36",
            highlights = listOf(
                "Much less mobile data for phones that talk to the server over a SIM. A race " +
                    "with everything already on the server is now checked every 5 minutes " +
                    "instead of every 5 seconds (anything new is still sent at once), the " +
                    "server reachability check and the progress fetch run once a minute, and " +
                    "the login check once every 5 minutes. With Server sync off the phone no " +
                    "longer contacts the server at all (the header and mode screens show " +
                    "Paused). WiFi to the web app uses no mobile data and is unchanged.",
                "The heartbeat now says how often the phone sends it, so the web app judges " +
                    "each phone Offline after three of its own beats. Set a longer interval " +
                    "(such as 300 seconds) in Setup Options on SIM phones to save data without " +
                    "them flickering Offline. Needs the matching web app.",
                "Two paired Bibs phones no longer swap each other's heartbeat rows, which cuts " +
                    "the sync traffic between them. The Start chip in Bibs Mode is now just a " +
                    "\"Starting\" label; mass starts are under the Event button.",
            ),
        ),
        VersionNotes(
            version = "0.0.35",
            highlights = listOf(
                "Bibs Mode at the Start location is now a staged start. It only records starts. " +
                    "Type the bib, then press GO (the keypad's bottom-right key, the volume keys " +
                    "or a clicker) at the real start instant to set its time to now; GO also " +
                    "stages a mass start such as Seniors. The backspace key is gone (use C).",
                "With beacon timing, Start refuses a bib whose beacon is not in range (or that " +
                    "has none) and offers Start anyway, which records it flagged. A second " +
                    "column lists the bibs nearby that have not started yet, nearest first. " +
                    "The keypad and bib prompt now stay on screen so the list gets the rest.",
                "Bibs Mode at Start and Finish now checks for a crowd before it starts, like " +
                    "Count Mode: two phones pair up, a third is told there are already too many. " +
                    "A paired phone's retag, undo and GO now show up on the other phone as the " +
                    "same entry instead of a duplicate.",
                "Close Mode closes a beacon with one tap (no confirm box), holds a closed " +
                    "beacon out for a short gap in case it is still in range, and warns when " +
                    "the web app is not on WiFi, so a close is always heard.",
                "Beacon detection keeps running with the screen off on Android 14 and older. " +
                    "Android 15 and newer phones still pause it when the screen is off, so use " +
                    "an older phone (such as the XCover4) for beacon detection.",
                "A phone's name and device id are now worked out from its Android id, so " +
                    "reinstalling the app gives it back the same ones. Setup Name has a Default " +
                    "Name button to return to it.",
                "Steadier Bluetooth: a stuck connection, a GATT server that will not open and " +
                    "a stalled scan now repair themselves (down to resetting the adapter), the " +
                    "app starts faster, a runner can be recorded again at the same checkpoint " +
                    "after a gap, forgetting a device also forgets its relayed copies, and " +
                    "every phone lays out the same whatever its font-size setting.",
            ),
        ),
        VersionNotes(
            version = "0.0.34",
            highlights = listOf(
                "Count Mode is steadier over a long session: a pairing no longer gets stuck on " +
                    "\"Nearby\" while the other phone shows \"Paired\", beacon detection now " +
                    "recovers by itself after hours (Android was quietly deafening the scan after " +
                    "30 minutes), and \"Left the pen?\" no longer fires from old history or after " +
                    "the app restarts. A beacon only your partner saw can now be ejected from this " +
                    "phone too, and an un-ejected beacon moves back to Not Seen.",
                "Close Mode only lists beacons held close to the phone (within half a metre, like " +
                    "Check Beacon) and no longer goes blind after a few hours. Beacons are now " +
                    "programmed at +2.5 dBm, stronger so they carry through a wrist or a runner's " +
                    "back — re-program existing beacons to pick it up.",
                "Mule Mode starts pulling from nearby phones much sooner after you turn it on " +
                    "(typically within half a minute), and connects more reliably to phones whose " +
                    "Bluetooth address has just changed.",
                "The web app can now reach a phone over WiFi: Setup Device has Connect to Web App " +
                    "via WiFi, for a laptop on a dongle network with no internet. Mule Mode shows " +
                    "when the web app was last seen that way, the Races screen lists \"Announced\" " +
                    "races (from the server, a Mule or the web app), and Setup Race's race picker " +
                    "can offer the web app's current race even with no server.",
                "Setup Device and Mode Picker show battery charge, estimated health and hours " +
                    "remaining; Setup Device also lists the race, server and login. Mode Picker " +
                    "shows which Mule phones are visible and has an Exit button that stops the " +
                    "app completely, and Time Mode now has Move like the other modes.",
                "Deleting a race that is still active now brings the delete prompt straight back " +
                    "after you Reset it, instead of dropping you back to the list.",
            ),
        ),
        VersionNotes(
            version = "0.0.33",
            highlights = listOf(
                "Count/Bibs Mode's same-race pairing now tells you plainly whether it actually " +
                    "worked: \"Paired with: <name>\" once two phones have confirmed each other, " +
                    "reverting to \"Nearby: <name>\" the moment that pairing breaks — instead of " +
                    "one ambiguous \"Nearby\" line throughout.",
                "Fixed a bug where a confirmed pairing could get stuck one-sided — one phone " +
                    "showing \"Paired\" while the other never caught up and kept showing " +
                    "\"Nearby\" — and where the other phone's name could stay stuck as a short " +
                    "abbreviation instead of its real device name.",
                "Fixed a bug where swapping which phone you're paired with mid-race could leave " +
                    "the new pair's \"seen\"/\"ejected\" beacon lists out of sync with each " +
                    "other — each phone now shares everything it's learned so far with a new " +
                    "partner, not just what it personally recorded.",
            ),
        ),
        VersionNotes(
            version = "0.0.32",
            highlights = listOf(
                "Count Mode's same-race peer sync now only ever forms one connected pair at a " +
                    "time: with exactly two phones nearby they pair up automatically, but with " +
                    "three or more every phone shows a \"tap the ONE phone to sync with\" " +
                    "picker, and a phone left out gets a clear \"Not selected for peer sync\" " +
                    "notice before being sent back to the Mode Picker, instead of silently " +
                    "colliding with the other two.",
                "Fixed a bug where a same-race peer's newly-counted/ejected/un-ejected beacons " +
                    "could merge successfully in the background but never actually show up on " +
                    "the other phone's screen.",
            ),
        ),
        VersionNotes(
            version = "0.0.31",
            highlights = listOf(
                "Setup Race gains two new modes, Count and Close, each a standing role a phone " +
                    "can be dedicated to for the whole race: Count is a passive pre-start " +
                    "headcount (a running \"unique beacons seen\" total as runners walk past, " +
                    "ignoring the 000 sweep); Close is post-race beacon tidy-up (read battery, " +
                    "power off, logged even if a beacon is re-presented and closed more than " +
                    "once). Both show up in the web app's own device list under a fixed " +
                    "location (\"Pen\"/\"Close\") so an operator can tell a dedicated Count or " +
                    "Close phone apart from everything else, since neither ever logs a Bib or " +
                    "Time entry.",
                "The Beacons hub now has standing \"Close\" and \"Count\" shortcuts too, usable " +
                    "regardless of the active race's own mode — the same screens Setup Race's " +
                    "two new modes open.",
                "Count Mode and Close Mode's top bar now has a \"Stop\" button in place of " +
                    "Relocate — a one-tap confirm that clears the race's mode so a different " +
                    "one can be set up, since neither mode has a Reset of its own. This is also " +
                    "what lets a Count or Close race be deleted afterward from Race History, " +
                    "which previously had no way to treat either mode as finished.",
            ),
        ),
        VersionNotes(
            version = "0.0.30",
            highlights = listOf(
                "The app banner now says plainly whether this phone is actually logged in — " +
                    "\"Online — <account>\" names which account a saved login belongs to, and " +
                    "\"Not logged in\" / \"Login expired\" replace what used to just show as a " +
                    "generic \"Online\" even when no login had ever actually gone through.",
                "Bibs Mode can now record a bib automatically from its beacon the moment it's " +
                    "confidently detected, at a checkpoint only (not yet at the finish) — " +
                    "announced/beeped exactly like a typed-in bib. A bib already in this " +
                    "segment's entry list won't fire again for the rest of the race, whether it " +
                    "got there by beacon or by typing it in — undo the entry to let it detect " +
                    "again.",
            ),
        ),
        VersionNotes(
            version = "0.0.29",
            highlights = listOf(
                "The Mode Picker's \"Beacons\" button now opens a small menu — Check, Close, " +
                    "Program — instead of going straight to beacon programming.",
                "New \"Check\" screen: hold a beacon close to the phone to confirm it's on and " +
                    "read its number back, big enough to check against the label on the " +
                    "beacon itself. Lists every beacon within half a metre, nearest first, and " +
                    "stays steady even with more than one beacon nearby.",
                "\"Close\" (a post-race battery check and power-off) is listed but not yet " +
                    "built.",
                "Program Beacon's scan list is now sorted by beacon name instead of signal " +
                    "strength, so it no longer reshuffles mid-scan while you're trying to tap " +
                    "the right one.",
            ),
        ),
        VersionNotes(
            version = "0.0.28",
            highlights = listOf(
                "Setup Beacons now pauses Mule Mode's Bluetooth entirely — both syncing and " +
                    "being visible to other Mules — for as long as the screen is open, and " +
                    "resumes it automatically on exit. The two were found to compete for the " +
                    "same radio badly enough to throw off the scan list's own advertising-" +
                    "interval estimates.",
                "The scan itself now refreshes its underlying Bluetooth session every 90 " +
                    "seconds automatically — a single long-running scan was found to miss more " +
                    "and more advertisements the longer it stayed open without this.",
                "Programmed beacons now use a stronger signal and faster advertising interval " +
                    "(-1dBm, 200ms, up from -7dBm/300ms) — real-world testing showed this " +
                    "meaningfully shrinks the worst-case delay before a beacon gets detected.",
            ),
        ),
        VersionNotes(
            version = "0.0.27",
            highlights = listOf(
                "Setup Beacons now programs a beacon by writing its ID straight into the " +
                    "device name (slot 1), clearing every other slot — instead of the previous " +
                    "scheme of an iBeacon frame in slot 2. The \"Minor ID\" prompt is now " +
                    "\"Beacon Number (0-999)\", and \"Measured power\" is entered as a plain " +
                    "number (no minus sign needed) and checked against its real 0 to -90dBm range.",
                "The scan info icon now shows an estimated advertising interval next to each " +
                    "frame type once it's been seen twice, and frame names are shorter — just " +
                    "\"iBeacon\", \"Name\", \"ACC\", \"User\" — matching the same short names " +
                    "now used in the connected slot list too.",
                "Fixed Calibrate's Stop button scrolling out of reach while calibration was " +
                    "running. The log also now lists newest-first and keeps its own size fixed " +
                    "on screen.",
            ),
        ),
        VersionNotes(
            version = "0.0.26",
            highlights = listOf(
                "Setup Beacons' info icon now recognizes all 7 of a beacon's advertisement " +
                    "types, not just 5 — ACC and User frames used to show up as raw, " +
                    "undecoded bytes.",
            ),
        ),
        VersionNotes(
            version = "0.0.25",
            highlights = listOf(
                "Setup Beacons' info icon now reliably shows every advertisement type a " +
                    "beacon is broadcasting, including Eddystone — it could previously miss " +
                    "those depending on the phone. This needs Location permission, which the " +
                    "app will now ask for if not already granted.",
                "That info dialog is also easier to read while still scanning: lines stay in " +
                    "a fixed order instead of jumping around, and the iBeacon line is now a " +
                    "simple \"Racemaster\" or \"Default\" flag instead of raw technical detail.",
            ),
        ),
        VersionNotes(
            version = "0.0.24",
            highlights = listOf(
                "Setup Beacons' scan list now has an info icon next to every beacon, showing " +
                    "its decoded advertisement with no need to connect — useful to check " +
                    "whether it's already programmed before bothering to tap in.",
                "Fixed beacons not actually advertising after being programmed: a beacon " +
                    "slot's \"trigger\" (fire a one-shot advert on a button click or being " +
                    "picked up) was being left in whatever state it was already in — Program " +
                    "Beacon now always turns it off, so a programmed beacon advertises " +
                    "continuously like a race needs.",
            ),
        ),
        VersionNotes(
            version = "0.0.23",
            highlights = listOf(
                "Added a \"Setup Beacons\" screen, next to Setup Device, to scan, connect to, " +
                    "and program DX-CP27 Bluetooth beacons directly from the phone — no more " +
                    "separate vendor app.",
                "Programming sets this app's own beacon ID, lets you calibrate signal " +
                    "strength by holding the beacon 1 metre away, and shows the beacon's " +
                    "current battery as both a voltage and an approximate percentage.",
                "Power Off and Factory Reset actions were added for beacons too, each behind " +
                    "a confirmation.",
            ),
        ),
        VersionNotes(
            version = "0.0.22",
            highlights = listOf(
                "Every screen now has a one-tap Home button, alongside Back.",
                "Help has been redone: short, scannable tips behind a \"?\" icon on almost " +
                    "every screen, plus a full index here with the same content.",
                "Opening a large, actively-recording race's history no longer slows down or " +
                    "risks crashing the app.",
                "Top bars are tighter — Back is now an icon like Home — and long race names " +
                    "no longer wrap onto two lines.",
                "Added an option to speak bib numbers as they are entered, this is intended " +
                    "to allow marshalls at checkpoints to put the phone in their pocket when " +
                    "the race is using bluetooth beacons",
            ),
        ),
    )
}
