package mobile.racemaster.data.repository

import mobile.racemaster.data.db.entity.HistoryAction
import mobile.racemaster.data.db.entity.HistoryLineEntity
import mobile.racemaster.data.db.entity.HistoryMode
import mobile.racemaster.data.db.entity.PeerSeenRecordEntity
import mobile.racemaster.data.mule.toHistoryAction
import mobile.racemaster.data.mule.toServerAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

// See CloseModeRepositoryTest's own doc for why only the pure parseBeaconCount function (not
// recordCount/observeCounts themselves) is unit-tested here. recordCount's own doc already notes
// the repository itself does not dedupe — that's the ViewModel's job (CountModeViewModel's own
// seenBeaconNumbers check before ever calling recordCount) — confirmed by inspection: recordCount
// is a plain insert with no SELECT-before-write, same as CloseModeRepository.recordClose.
class CountModeRepositoryTest {

    @Test
    fun parsesBeaconNumberFromAWellFormedNote() {
        // The old bare form (a pre-this-change row) and the current "...seen=.. of=.." form
        // both still parse the beacon number out.
        assertEquals(5, parseBeaconCount("beacon=5"))
        assertEquals(123, parseBeaconCount("beacon=123"))
        assertEquals(5, parseBeaconCount("beacon=5 seen=3 of=10"))
    }

    @Test
    fun nullOrMalformedNoteParsesToNull() {
        assertNull(parseBeaconCount(null))
        assertNull(parseBeaconCount(""))
        assertNull(parseBeaconCount("battery=80"))
        // Must never cross-match CloseModeRepository's own "beacon=<n> battery=<pct>" note.
        assertNull(parseBeaconCount("beacon=5 battery=80"))
    }

    @Test
    fun parsesCompleteTotalFromAWellFormedNote() {
        assertEquals(10, parseCountCompleteTotal("of=10"))
    }

    @Test
    fun completeTotalNullOrMalformedNoteParsesToNull() {
        assertNull(parseCountCompleteTotal(null))
        assertNull(parseCountCompleteTotal(""))
        assertNull(parseCountCompleteTotal("outstanding=3"))
    }

    @Test
    fun parsesOutstandingCountFromAWellFormedNote() {
        assertEquals(3, parseCountOutstanding("outstanding=3"))
    }

    @Test
    fun outstandingNullOrMalformedNoteParsesToNull() {
        assertNull(parseCountOutstanding(null))
        assertNull(parseCountOutstanding(""))
        assertNull(parseCountOutstanding("of=10"))
    }

    // TODO.md "if a beacon is ejected it must be flagged as such on all phones counting beacons"
    // / "a bib must be ejectable no matter what phone did the initial detection" — mergedStatusByBeacon
    // is the pure cross-device merge both rely on, so unlike recordCount/recordEject/recordUneject
    // themselves (DB-touching, not unit-tested here — see this class's own top-of-file doc) this
    // one is worth testing directly.

    private fun localRow(action: HistoryAction, beaconNumber: Int, timestampMillis: Long) = HistoryLineEntity(
        raceId = 1L,
        mode = HistoryMode.COUNT,
        action = action,
        splitNumber = null,
        lineNumber = timestampMillis,
        note = "beacon=$beaconNumber",
        timestampMillis = timestampMillis,
    )

    // action.toServerAction(), not action.name — a real row's action column holds the wire string
    // (e.g. "CountEjected"), never the enum's own .name ("COUNT_EJECTED"); mergedStatusByBeacon's
    // own regression test below (peerRowActionIsParsedAsItsRealWireStringNotTheEnumName) is the
    // direct test for a bug this exact distinction caused: HistoryAction.valueOf(row.action) used
    // to silently fail on every peer row, so no peer eject/uneject/seen ever reached this merge.
    private fun peerRow(action: HistoryAction, beaconNumber: Int, timestampMillis: Long) = PeerSeenRecordEntity(
        raceGroupId = "g",
        mode = HistoryMode.COUNT,
        originDeviceId = "peer-1",
        originDeviceName = "peer-one",
        lineNumber = timestampMillis,
        action = action.toServerAction(),
        beaconNumber = beaconNumber,
        // Mirrors mergeRecords' own note = record.note passthrough — a real peer row carries the
        // source device's own "beacon=<n>" note unchanged, same as localRow below.
        note = "beacon=$beaconNumber",
        timestampMillis = timestampMillis,
    )

    @Test
    fun peerRowActionIsParsedAsItsRealWireStringNotTheEnumName() {
        // The exact regression this closes: a real peer_seen_records row's action column holds
        // "CountEjected" (HistoryAction.toServerAction()'s wire spelling), never "COUNT_EJECTED"
        // (the enum's own .name). mergedStatusByBeacon used to parse it via
        // HistoryAction.valueOf(row.action), which throws on "CountEjected" and was swallowed by
        // runCatching{}.getOrNull() — so a peer's ejected beacon silently never showed as ejected
        // anywhere, confirmed live.
        val status = mergedStatusByBeacon(
            localRows = emptyList(),
            peerRows = listOf(
                PeerSeenRecordEntity(
                    raceGroupId = "g",
                    mode = HistoryMode.COUNT,
                    originDeviceId = "peer-1",
                    originDeviceName = "peer-one",
                    lineNumber = 1,
                    action = "CountEjected",
                    beaconNumber = 11,
                    timestampMillis = 100,
                ),
            ),
        )
        assertEquals(CountBeaconStatus.EJECTED, status[11])
    }

    @Test
    fun aBeaconEjectedOnlyByAPeerShowsEjectedWithNoLocalRowAtAll() {
        val status = mergedStatusByBeacon(
            localRows = emptyList(),
            peerRows = listOf(peerRow(HistoryAction.COUNT_EJECTED, beaconNumber = 5, timestampMillis = 100)),
        )
        assertEquals(CountBeaconStatus.EJECTED, status[5])
    }

    @Test
    fun aPeersLaterEjectOverridesThisDevicesOwnEarlierSeenRow() {
        val status = mergedStatusByBeacon(
            localRows = listOf(localRow(HistoryAction.COUNT_SEEN, beaconNumber = 7, timestampMillis = 100)),
            peerRows = listOf(peerRow(HistoryAction.COUNT_EJECTED, beaconNumber = 7, timestampMillis = 200)),
        )
        assertEquals(CountBeaconStatus.EJECTED, status[7])
    }

    @Test
    fun aPeersLaterUnejectOverridesThisDevicesOwnEarlierEject() {
        val status = mergedStatusByBeacon(
            localRows = listOf(localRow(HistoryAction.COUNT_EJECTED, beaconNumber = 9, timestampMillis = 100)),
            peerRows = listOf(peerRow(HistoryAction.COUNT_UNEJECTED, beaconNumber = 9, timestampMillis = 200)),
        )
        assertEquals(CountBeaconStatus.WAS_EJECTED, status[9])
    }

    @Test
    fun aLaterPeerRecountClearsAnEarlierLocalEjectEntirely() {
        val status = mergedStatusByBeacon(
            localRows = listOf(localRow(HistoryAction.COUNT_EJECTED, beaconNumber = 3, timestampMillis = 100)),
            peerRows = listOf(peerRow(HistoryAction.COUNT_SEEN, beaconNumber = 3, timestampMillis = 200)),
        )
        assertNull(status[3])
    }

    @Test
    fun unrelatedActionsAndMalformedPeerActionStringsAreIgnored() {
        val status = mergedStatusByBeacon(
            localRows = emptyList(),
            peerRows = listOf(
                peerRow(HistoryAction.COUNT_COMPLETE, beaconNumber = 1, timestampMillis = 100),
                PeerSeenRecordEntity(
                    raceGroupId = "g",
                    mode = HistoryMode.COUNT,
                    originDeviceId = "peer-1",
                    originDeviceName = "peer-one",
                    lineNumber = 1,
                    action = "NOT_A_REAL_ACTION",
                    beaconNumber = 2,
                    timestampMillis = 100,
                ),
            ),
        )
        assertEquals(emptyMap<Int, CountBeaconStatus>(), status)
    }

    // latestPeerCountEventRowByBeacon — the peer-row counterpart to latestCountEventRowByBeacon,
    // what CountModeViewModel.recomputeOutstanding falls back to for a peer-sourced row's own
    // sync state (TODO.md: a line synced anywhere must show as such everywhere).

    @Test
    fun latestPeerCountEventRowByBeaconPicksTheLatestByTimestampNotInsertionOrder() {
        val rows = latestPeerCountEventRowByBeacon(
            listOf(
                peerRow(HistoryAction.COUNT_SEEN, beaconNumber = 1, timestampMillis = 200),
                peerRow(HistoryAction.COUNT_EJECTED, beaconNumber = 1, timestampMillis = 100),
            ),
        )
        assertEquals(HistoryAction.COUNT_SEEN, rows[1]?.toHistoryAction())
    }

    @Test
    fun latestPeerCountEventRowByBeaconIgnoresUnrelatedActions() {
        val rows = latestPeerCountEventRowByBeacon(
            listOf(peerRow(HistoryAction.COUNT_COMPLETE, beaconNumber = 1, timestampMillis = 100)),
        )
        assertEquals(emptyMap<Int, PeerSeenRecordEntity>(), rows)
    }

    @Test
    fun latestPeerCountEventRowByBeaconCarriesSyncedAtMillisThrough() {
        val rows = latestPeerCountEventRowByBeacon(
            listOf(peerRow(HistoryAction.COUNT_EJECTED, beaconNumber = 1, timestampMillis = 100).copy(syncedAtMillis = 150)),
        )
        assertEquals(150L, rows[1]?.syncedAtMillis)
    }

    // unionSeenBeacons — TODO.md: un-ejecting "should not be re-instated from an earlier seen
    // history line from self or any device ... it must be re-seen at a later time to be
    // considered as seen." See its own doc for the exact field bug this closes.

    @Test
    fun aBeaconNeverEjectedStaysInTheUnionFromEitherSide() {
        assertEquals(
            setOf(1, 2),
            unionSeenBeacons(localSeenBeaconNumbers = setOf(1), peerSeenBeaconNumbers = setOf(2), notYetReseenBeacons = emptySet()),
        )
    }

    @Test
    fun aNotYetReseenBeaconIsExcludedEvenThoughItWasOnceSeenLocally() {
        assertEquals(
            emptySet<Int>(),
            unionSeenBeacons(
                localSeenBeaconNumbers = setOf(5),
                peerSeenBeaconNumbers = emptySet(),
                notYetReseenBeacons = setOf(5),
            ),
        )
    }

    @Test
    fun aNotYetReseenBeaconIsExcludedWhenOnlyAPeerEverSawIt() {
        assertEquals(
            emptySet<Int>(),
            unionSeenBeacons(
                localSeenBeaconNumbers = emptySet(),
                peerSeenBeaconNumbers = setOf(805),
                notYetReseenBeacons = setOf(805),
            ),
        )
    }

    @Test
    fun aBeaconNotInNotYetReseenStaysInTheUnion() {
        assertEquals(
            setOf(9),
            unionSeenBeacons(localSeenBeaconNumbers = setOf(9), peerSeenBeaconNumbers = emptySet(), notYetReseenBeacons = emptySet()),
        )
    }

    // shouldRecordDetection — commitDetection's own gate. Regression for bib 801 / beacon 1, never
    // re-counted after an un-eject because a stale local COUNT_SEEN row still sat in the local set.

    @Test
    fun aNeverSeenBeaconIsRecorded() {
        assertTrue(shouldRecordDetection(1, emptySet(), emptySet(), null))
    }

    @Test
    fun anAlreadyCountedBeaconIsNotRecordedAgain() {
        assertFalse(shouldRecordDetection(1, setOf(1), emptySet(), null))
    }

    @Test
    fun anEjectedBeaconStaysExcludedEvenWhenNotYetReseen() {
        assertFalse(shouldRecordDetection(1, emptySet(), setOf(1), CountBeaconStatus.EJECTED))
        assertFalse(shouldRecordDetection(1, setOf(1), setOf(1), CountBeaconStatus.EJECTED))
    }

    @Test
    fun aStaleLocalSeenRowDoesNotBlockRecountingAfterAPeerEjectAndUneject() {
        // mighty-bunting: its own COUNT_SEEN for beacon 1 predates the peer's eject, so the beacon is
        // in the local set AND in notYetReseen; un-ejected, its status is WAS_EJECTED.
        assertTrue(shouldRecordDetection(1, setOf(1, 2, 3, 4, 5), setOf(1), CountBeaconStatus.WAS_EJECTED))
    }

    @Test
    fun onceFreshlyReseenTheBeaconIsNotRecordedAgain() {
        // The fresh COUNT_SEEN is newer than the eject, so it has left notYetReseen.
        assertFalse(shouldRecordDetection(1, setOf(1, 2, 3, 4, 5), emptySet(), CountBeaconStatus.WAS_EJECTED))
    }

    // notYetReseenBeacons — the actual eject-vs-seen timestamp comparison unionSeenBeacons' own
    // exclusion set comes from. See its own doc for why this, not mergedStatusByBeacon's tri-state
    // status, is the right question: a later REDUNDANT uneject (no new eject behind it) must never
    // outrank an already-fresher seen.

    @Test
    fun aBeaconNeverEjectedIsNotInTheResult() {
        assertEquals(
            emptySet<Int>(),
            notYetReseenBeacons(
                localRows = listOf(localRow(HistoryAction.COUNT_SEEN, beaconNumber = 1, timestampMillis = 100)),
                peerRows = emptyList(),
            ),
        )
    }

    @Test
    fun aBeaconEjectedWithNoSeenSinceIsInTheResult() {
        assertEquals(
            setOf(5),
            notYetReseenBeacons(
                localRows = listOf(
                    localRow(HistoryAction.COUNT_SEEN, beaconNumber = 5, timestampMillis = 100),
                    localRow(HistoryAction.COUNT_EJECTED, beaconNumber = 5, timestampMillis = 200),
                ),
                peerRows = emptyList(),
            ),
        )
    }

    @Test
    fun aFreshSeenAfterTheEjectClearsItRegardlessOfALaterRedundantUneject() {
        // The exact regression this closes: a device re-detects the beacon after its last real
        // eject (local SEEN at 300, after the EJECT at 200) — it's genuinely re-seen. A different
        // phone then taps "un-eject" again at 400 (a peer COUNT_UNEJECTED with no eject of its own
        // behind it) purely because its own screen still showed it excluded — this must not put
        // the beacon back into "not yet re-seen", since nothing re-ejected it after the fresh seen.
        assertEquals(
            emptySet<Int>(),
            notYetReseenBeacons(
                localRows = listOf(
                    localRow(HistoryAction.COUNT_SEEN, beaconNumber = 1, timestampMillis = 100),
                    localRow(HistoryAction.COUNT_EJECTED, beaconNumber = 1, timestampMillis = 200),
                    localRow(HistoryAction.COUNT_SEEN, beaconNumber = 1, timestampMillis = 300),
                ),
                peerRows = listOf(peerRow(HistoryAction.COUNT_UNEJECTED, beaconNumber = 1, timestampMillis = 400)),
            ),
        )
    }

    @Test
    fun aGenuineReEjectAfterTheFreshSeenPutsItBackInTheResult() {
        assertEquals(
            setOf(1),
            notYetReseenBeacons(
                localRows = listOf(
                    localRow(HistoryAction.COUNT_SEEN, beaconNumber = 1, timestampMillis = 100),
                    localRow(HistoryAction.COUNT_EJECTED, beaconNumber = 1, timestampMillis = 200),
                    localRow(HistoryAction.COUNT_SEEN, beaconNumber = 1, timestampMillis = 300),
                ),
                peerRows = listOf(peerRow(HistoryAction.COUNT_EJECTED, beaconNumber = 1, timestampMillis = 400)),
            ),
        )
    }

    @Test
    fun ejectAndSeenAreCombinedAcrossLocalAndPeerRows() {
        // The eject is this device's own; the later re-seen was reported by a peer — still clears.
        assertEquals(
            emptySet<Int>(),
            notYetReseenBeacons(
                localRows = listOf(localRow(HistoryAction.COUNT_EJECTED, beaconNumber = 2, timestampMillis = 100)),
                peerRows = listOf(peerRow(HistoryAction.COUNT_SEEN, beaconNumber = 2, timestampMillis = 200)),
            ),
        )
    }

    // countStatusEventsFrom/lastCountStatusLineNumberFrom's own regression coverage — see their
    // own doc for the field bug this closes: Count Mode peer-sync reusing the general, unfiltered
    // relay-sync path was transferring (and letting its cursor advance past) routine Ping rows
    // that have nothing to do with the seen/ejected union these two functions exist to serve.

    private fun row(action: HistoryAction, lineNumber: Long, beaconNumber: Int? = null, syncedAtMillis: Long? = null) = HistoryLineEntity(
        raceId = 1L,
        mode = HistoryMode.COUNT,
        action = action,
        splitNumber = null,
        lineNumber = lineNumber,
        note = beaconNumber?.let { "beacon=$it" },
        timestampMillis = lineNumber,
        syncedAtMillis = syncedAtMillis,
    )

    // countedBeaconTally — the "m" of a COUNT_SEEN row's `seen=m of=n` note. Regression: m overshot n
    // because it counted COUNT_SEEN rows, not distinct currently-counted beacons.

    private fun seenRow(lineNumber: Long, beacon: Int, at: Long = lineNumber) =
        row(HistoryAction.COUNT_SEEN, lineNumber, beacon).copy(timestampMillis = at)

    private fun ejectRow(lineNumber: Long, beacon: Int, at: Long = lineNumber) =
        row(HistoryAction.COUNT_EJECTED, lineNumber, beacon).copy(timestampMillis = at)

    @Test
    fun theTallyCountsTheNewBeaconPlusEveryOtherCountedOne() {
        assertEquals(3, countedBeaconTally(listOf(seenRow(1, 1), seenRow(2, 2)), beaconNumber = 3))
    }

    @Test
    fun aBeaconWithSeveralSeenRowsIsCountedOnce() {
        // humble-ibis held two COUNT_SEEN rows for beacon 1 (lines 1705/1709).
        val rows = listOf(seenRow(1705, 1), seenRow(1709, 1), seenRow(1710, 2))
        assertEquals(3, countedBeaconTally(rows, beaconNumber = 3))
    }

    @Test
    fun anEjectedBeaconIsNotCountedUntilItIsReSeen() {
        val rows = listOf(seenRow(1, 1), seenRow(2, 2), ejectRow(3, 1))
        // Beacon 1 was ejected after its sighting: outstanding, so only beacon 2 (+ the new beacon 3).
        assertEquals(2, countedBeaconTally(rows, beaconNumber = 3))
        // Re-seeing beacon 1 itself brings it back: 1 (new) + 2 = 2.
        assertEquals(2, countedBeaconTally(rows, beaconNumber = 1))
    }

    @Test
    fun aReSeenBeaconAfterItsEjectIsCountedAgain() {
        val rows = listOf(seenRow(1, 1), ejectRow(2, 1), seenRow(3, 1), seenRow(4, 2))
        assertEquals(3, countedBeaconTally(rows, beaconNumber = 3))
    }

    @Test
    fun aPeersEjectOfABeaconThisDeviceHasStaleSightingsOfIsNotCounted() {
        // mighty-bunting: its own COUNT_SEEN for beacon 1 predates humble-ibis's eject, which this
        // device has no row for — only the caller's peer-aware set knows.
        val rows = listOf(seenRow(1, 1), seenRow(2, 2), seenRow(3, 3), seenRow(4, 4))
        assertEquals(4, countedBeaconTally(rows, beaconNumber = 5, notYetReseenElsewhere = setOf(1)))
    }

    @Test
    fun countedBeaconsDrivesTheDuplicateGuard() {
        val rows = listOf(seenRow(1, 1), seenRow(2, 2), ejectRow(3, 2))
        // Beacon 1 is counted (a second sighting must be refused); beacon 2 was ejected after its
        // sighting (a fresh one must be accepted); an unseen beacon is accepted.
        assertEquals(setOf(1), countedBeacons(rows))
        // ... and a peer's eject of beacon 1 makes a fresh sighting acceptable too.
        assertEquals(emptySet<Int>(), countedBeacons(listOf(seenRow(1, 1)), notYetReseenElsewhere = setOf(1)))
    }

    @Test
    fun theTallyNeverExceedsTheNumberOfDistinctBeaconsEvenAfterRepeatedEjectCycles() {
        val rows = listOf(
            seenRow(1, 1), seenRow(2, 2), seenRow(3, 3), seenRow(4, 4),
            ejectRow(5, 1), seenRow(6, 1), ejectRow(7, 1), seenRow(8, 1), seenRow(9, 1),
        )
        assertEquals(5, countedBeaconTally(rows, beaconNumber = 5))
    }

    // syncedSinceMillis — the peer-sync sync-state refresh (PeerHello.syncedSinceMillis).

    @Test
    fun countStatusEventsFromAlsoReturnsOlderRowsConfirmedSyncedAfterTheGivenTime() {
        val rows = listOf(
            row(HistoryAction.COUNT_SEEN, lineNumber = 1, beaconNumber = 1, syncedAtMillis = 100),
            row(HistoryAction.COUNT_UNEJECTED, lineNumber = 2, beaconNumber = 1, syncedAtMillis = 900),
            row(HistoryAction.COUNT_SEEN, lineNumber = 3, beaconNumber = 2),
            row(HistoryAction.COUNT_SEEN, lineNumber = 4, beaconNumber = 3),
        )
        // The peer already holds lines up to 3, and knows sync state up to t=500.
        val events = countStatusEventsFrom(rows, sinceLineNumber = 3, maxRecords = null, syncedSinceMillis = 500)
        // Line 2 (synced at 900, past the peer's 500) is a refresh; line 1 (100) is already known;
        // line 3 is unsynced and already held; line 4 is simply new.
        assertEquals(listOf(2L, 4L), events.map { it.lineNumber })
    }

    @Test
    fun countStatusEventsFromWithoutASyncedSinceBehavesExactlyAsBefore() {
        val rows = listOf(
            row(HistoryAction.COUNT_SEEN, lineNumber = 1, beaconNumber = 1, syncedAtMillis = 900),
            row(HistoryAction.COUNT_SEEN, lineNumber = 2, beaconNumber = 2),
        )
        assertEquals(listOf(2L), countStatusEventsFrom(rows, sinceLineNumber = 1, maxRecords = null).map { it.lineNumber })
    }

    @Test
    fun countStatusEventsFromWithASyncedSinceOfZeroReturnsEveryConfirmedRowOnce() {
        val rows = listOf(
            row(HistoryAction.COUNT_SEEN, lineNumber = 1, beaconNumber = 1, syncedAtMillis = 100),
            row(HistoryAction.COUNT_SEEN, lineNumber = 2, beaconNumber = 2),
        )
        assertEquals(listOf(1L), countStatusEventsFrom(rows, sinceLineNumber = 2, maxRecords = null, syncedSinceMillis = 0).map { it.lineNumber })
    }

    @Test
    fun countStatusEventsFromExcludesNonCountActionsEvenWhenInterspersed() {
        val rows = listOf(
            row(HistoryAction.COUNT_SEEN, lineNumber = 1, beaconNumber = 1),
            row(HistoryAction.PING, lineNumber = 2),
            row(HistoryAction.COUNT_EJECTED, lineNumber = 3, beaconNumber = 1),
            row(HistoryAction.PING, lineNumber = 4),
        )
        val events = countStatusEventsFrom(rows, sinceLineNumber = 0, maxRecords = null)
        assertEquals(listOf(1L, 3L), events.map { it.lineNumber })
    }

    @Test
    fun countStatusEventsFromRespectsSinceLineNumberAndMaxRecords() {
        val rows = (1..5L).map { row(HistoryAction.COUNT_SEEN, lineNumber = it, beaconNumber = it.toInt()) }
        val events = countStatusEventsFrom(rows, sinceLineNumber = 1, maxRecords = 2)
        assertEquals(listOf(2L, 3L), events.map { it.lineNumber })
    }

    @Test
    fun lastCountStatusLineNumberFromIgnoresAPingRowEvenWithAHigherLineNumberThanTheLatestRealEvent() {
        // The exact regression this closes: a plain MAX(lineNumber) over every action (what the
        // DAO-level cursor used to do before this feature existed) would report 99 here and
        // permanently hide line 5's own real COUNT_EJECTED row from a forward-only delta cursor.
        val rows = listOf(
            row(HistoryAction.COUNT_SEEN, lineNumber = 1, beaconNumber = 1),
            row(HistoryAction.COUNT_EJECTED, lineNumber = 5, beaconNumber = 1),
            row(HistoryAction.PING, lineNumber = 99),
        )
        assertEquals(5L, lastCountStatusLineNumberFrom(rows))
    }

    @Test
    fun lastCountStatusLineNumberFromIsZeroForNoCountRelevantRows() {
        assertEquals(0L, lastCountStatusLineNumberFrom(listOf(row(HistoryAction.PING, lineNumber = 10))))
    }

}
