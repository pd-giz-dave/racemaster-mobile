# progress as per-author append-only logs

Replaces the old `progress.json` (a mutable snapshot of one row per runner). This is the Android
copy of the racemaster web app's `docs/progress-log.md`; the two must stay identical in meaning (the
phone-specific part is the last section). `app/src/test/resources/progress-log-fixture.json` is a log
produced by the web app's own `js/progress-log.js`, and `ProgressLogTest` checks this app folds it to
the same view - regenerate it there when the rules change.

## Why

`progress` is a derived join: the web app combines its registration entries with the times it pulled
from phones, and phones read it (who is expected, bib -> course, beacon -> bib, who started/finished).
It has to reach phones with the server off-line, through a Mule, over WiFi or Bluetooth. So nothing
central can number or stamp it, and a transfer has to survive a link that drops part-way.

## Model

* An **author** is one web-app instance, identified by a random `authorId` (8 hex chars).
  Each author has **its own log** per race label, numbered `lineNumber` 1, 2, 3... by the author
  itself. If an author's stored log is lost it starts a *new* `authorId`; numbers are never reused.
* Phones and the server never author progress. They store and relay the authors' logs.
* A **record** is `{lineNumber, stamp, bib, set?, clear?, remove?}`:
  * `stamp` - ms since epoch, `max(now, previousOwnStamp + 1)`, so strictly increasing per author.
  * `bib` - the runner. `bib 0` is the race header.
  * `set` - `{field: value}`. `clear` - `[field]`. `remove: true` - the bib is gone.
* **Fields**: `name category startTime finishTime beaconNumber beaconClosedAt
  beaconBatteryPercent beaconCountedAt`, one `cp<N>` per checkpoint (value is `HH:MM:SS` or `Retire`),
  and for bib 0 `raceName raceDate course timingMethod`.
* **A log is per race label, and a label is per course** (`deriveRaceLabel(event, course)`), so the
  course and its timing method are stated once in the header, not on every runner. A runner moving
  to the other course is a `remove` in one log and new facts in the other.

## Merge (the same on every replica, any order, any number of times)

For each `(bib, field)` the fact with the highest `(stamp, authorId)` wins; a winning `clear` means
"no value". A `remove` at `(stamp, author)` hides every fact of that bib with a lower `(stamp,
author)`. Per-field facts (not whole rows) so an author that simply has not yet seen a phone's data
cannot erase another author's value: absence is never a record.

## What an author writes

It compares the row it derived now with the row **it itself last emitted**:

* value new or changed -> `set` (skipped if the merged view already holds exactly that value);
* value was non-empty, now empty -> `clear` (the user cleared/deleted something *here*);
* a bib the merged view holds that its rows no longer have -> `remove` (any author's bib, not only
  its own: after a browser wipe the new author owns nothing, but the dataset is still the truth for
  who is registered);
* anything else -> nothing.

## Cursor, pages, resume

A receiver's checkpoint is a **vector** `{authorId: highestLine}`. Wire text form
`a1b2c3d4.17,e5f6a7b8.3`.

A sender serves **pages** `{author, from, upTo, records}`: for each author it holds beyond the
receiver's vector, ascending by line, whole records only, at most N records in total per reply;
`more: true` says records remain. `from` is the receiver's cursor for that author.

* **Fold on serve**: within one author a record whose every fact is superseded by a later record of
  the same author is dropped (stamps only rise within an author, so this cannot change the merge
  result). Line numbers keep their original values, so they have gaps; the cursor means "I hold the
  folded state up to here". The author's highest line is never dropped.
* **Apply rule**: a receiver applies a page only if `from <= its cursor for that author`, then its
  cursor becomes `upTo`. Otherwise it discards the page and its unchanged cursor makes the sender
  start again from there. Applying is idempotent.
* **Resume** needs no sender state: ask the receiver for its vector (`DeviceInfo`, WiFi `/status`,
  the server's reply) and send from there.

## The folded view

`foldView(state)` produces `{raceName, raceDate, timingMethod, generatedAt, entries}` where `entries`
have the old row shape minus `course` (`bibNumber name category startTime finishTime cpTimes
beaconNumber beaconClosedAt beaconBatteryPercent beaconCountedAt`); the course is in the header. `generatedAt` is the ISO time of the highest
stamp. UI code keeps reading this; only the transfer paths speak logs.

## Where each thing lives

| | Stores | Speaks |
|---|---|---|
| Web app | own log + everything it has pulled, in the browser | pages to phones (BLE/WiFi) and to the server |
| Server | `progress-<author>.json` per author, stored as given | pages, by vector |
| Phone | facts with `(stamp, author)` + a cursor per author | pages to/from peers and the web app |

Code: `js/progress-log.js` (shared by the browser and the server).

## The contract with a phone (web app -> phone, over Bluetooth or WiFi)

What the web app sends and expects; the Android side implements the other end.

* **Reported cursor.** The phone reports `progressVector` (the `a1b2c3d4.17,e5f6a7b8.3` text, `""` when it
  holds nothing for its current race) in BLE `DeviceInfo` and in the WiFi `GET /api/local/status`. It
  is the vector of the race the phone is *currently* on.
* **Envelope**, written to the BLE PROGRESS characteristic (400-byte writes, a lone `0x00` ends it) or
  POSTed to `/api/local/<raceLabel>/progress` as `{payload: envelope}`:
  `{ pages: [{author, from, upTo, records}], more, targetDeviceId?, targetRaceLabel?, fromRaceLabel?, targetDeviceName? }`.
  `more` says the sender has further pages for this receiver. The `target*` fields address a delivery
  at one device (a relay through a Mule) and, when `targetRaceLabel` is present, tell that device to
  adopt the race - they ride on every page and the phone applies the adoption once. An envelope with
  `pages: []` and an adoption target is the adoption signal alone, sent when nothing is held yet for
  that race.
* **Page size** per envelope: 20 records over Bluetooth, 40 over WiFi (`js/progress-delivery.js`).
* **The loop** (`deliverProgressPages`): send one envelope, re-read the phone's vector, send the next
  from there; stop when the phone's vector does not move, when it cannot be read, when nothing more is
  pending, or after 50 pages in a visit (the rest continues next visit). Nothing is assumed applied
  because a write succeeded.
* **A phone's rejection is silent**: it discards a page whose `from` is beyond its cursor for that
  author (or that fails validation) and its vector simply does not move.
* **Relay**: the web app cannot ask a relayed phone what it holds. It sends from the
  `progressVector` the Mule's relay manifest reports for that phone (`RelayManifestEntry.progressVector`)
  and, if the manifest has none, from what it last forwarded for that (Mule, phone) pair.
* **Adoption** sends from the phone's reported vector, which belongs to its old race (different
  authors), so it means "send everything for the target race".

## On the phone (Android)

The phone never authors; it stores, folds, reports its cursor and pages the logs on.

* **`progress/ProgressLog.kt`** is the Kotlin twin of `js/progress-log.js` (vectors, `foldRecords`,
  `effectiveFacts`, `foldView`, `pageSince`, `sanitisePage`, `applyPages`), plus `chunkEnvelope` and
  `mergePages` for the relay inbox.
* **Storage** (`ProgressRepository`): `progress_log` holds one row per (local race, author) with the
  folded records as JSON; `progress` is the readable view folded from them on every change (header,
  one `ProgressEntry` per runner). Everything that reads progress (bib validation, Count/Close Mode,
  the Races page) reads the view. A stored label that differs from the one a page arrives under means
  the race was adopted into a new identity: the old logs are dropped, not mixed.
* **Cursor**: `DeviceInfo.progressVector` over Bluetooth and `progressVector` in the WiFi `/status`.
* **Announcement**: the WiFi `/status` also reports `announcedRaces`, what the web app last announced to this phone; the web app announces only when what it has loaded differs from that.
  At most `ProgressTuning.MAX_REPORTED_AUTHORS` authors, in sorted order (see there), so DeviceInfo
  stays inside one read.
* **Receiving** (all transports go through `ProgressRepository.receivePages`): Bluetooth write
  (`PeripheralSyncService.handleProgressPayload`), WiFi `POST /api/local/<race>/progress`, and the
  server `GET /api/mobile/<race>/progress?since=<vector>` loop (`refreshFromServer`).
* **Paging out** to another phone (`MulePullClient.readDeviceInfoOnce`): from that phone's reported
  vector, `ProgressTuning.BLE_PAGE_RECORDS` records per write, each with its own timeout, up to
  `MAX_PAGES_PER_VISIT` pages, advancing the assumed vector by what was just written. A phone holding
  more authors than it may report is credited with what this phone remembers of the authors its
  report left out (`peerVectorFrom`; they always sort after the last one listed) - without that the
  fourth author was re-sent in full on every visit. The memory is saved (`peer_progress_vectors` in
  DataStore, written at most every `MuleTuning.PEER_VECTOR_SAVE_INTERVAL`), so a restart does not
  re-send it. Entries are keyed by device and race label, so a new race starts empty, and an entry not
  touched for `raceStaleAfterDays` is dropped at load, so phones switched on days later start clean.
* **Relay inbox** (`targeted_progress`, one envelope per target device): a page addressed to another
  device is merged into what is waiting for it (`mergePages`: touching or overlapping pages are united,
  pages with a hole between them keep only the one reaching further - the other could not be applied
  after it anyway). It is handed on split into Bluetooth-sized pieces; only the pieces actually
  written leave the inbox, so a link that dies half way costs the piece in flight.
* **Relay manifest**: `RelayManifestEntry.progressVector` is what this phone last read from the origin
  (saved across restarts; null when it never did), so a web app that can only reach the origin through
  this Mule pages from the origin's real cursor instead of sending the whole log. The next direct read of
  the origin replaces it, so a phone that lost its progress is corrected then. Before handing an inbox
  envelope on, the Mule also drops the pages the target is known to hold (`pagesNotYetHeld`).
