package mobile.racemaster.mule

import com.juul.kable.GattStatusException
import com.juul.kable.NotConnectedException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MuleSyncEngineTest {

    // pushResultMessage — TODO 250's fix: a genuinely successful automatic push must now
    // surface a status message too, not just failures (previously an operator watching Mule
    // Mode passively had no way to tell a successful background push had happened at all).

    @Test
    fun successfulAutomaticPushWithNewRecordsSetsAMessage() {
        assertEquals("Pushed 3 new records to the server", pushResultMessage(auto = true, result = Result.success(3)))
    }

    @Test
    fun successfulAutomaticPushWithNothingNewIsSuppressed() {
        // Avoids spamming a message every 10s auto-sync tick once a device is fully caught up.
        assertNull(pushResultMessage(auto = true, result = Result.success(0)))
    }

    @Test
    fun successfulManualPushAlwaysSetsAMessageEvenWithNothingNew() {
        // A manual "Force sync now" tap should always confirm something happened, unlike the
        // background loop.
        assertEquals("Pushed 0 new records to the server", pushResultMessage(auto = false, result = Result.success(0)))
    }

    @Test
    fun singularRecordCountUsesSingularWording() {
        assertEquals("Pushed 1 new record to the server", pushResultMessage(auto = false, result = Result.success(1)))
    }

    @Test
    fun automaticPushFailureAlwaysSetsAMessage() {
        assertEquals(
            "Push failed: boom",
            pushResultMessage(auto = true, result = Result.failure(RuntimeException("boom"))),
        )
    }

    @Test
    fun manualPushFailureAlwaysSetsAMessage() {
        assertEquals(
            "Push failed: boom",
            pushResultMessage(auto = false, result = Result.failure(RuntimeException("boom"))),
        )
    }

    // relevantRelayEntries — the one loop-prevention guard this device's own relay-pull loop
    // needs beyond the delta-cursor comparison itself (see pullAllVisibleDevices' own doc):
    // never treat my own data, handed back to me by a mule relaying it, as worth pulling.

    private fun relayEntry(originDeviceId: String, lastLineNumber: Long = 10L) = RelayManifestEntry(
        originDeviceId = originDeviceId,
        originDeviceName = "device-$originDeviceId",
        originRaceLabel = "race-$originDeviceId",
        lastLineNumber = lastLineNumber,
    )

    @Test
    fun myOwnOriginIsFilteredOutOfARelayManifest() {
        val entries = listOf(relayEntry("me"), relayEntry("someone-else"))

        val relevant = relevantRelayEntries(myDeviceId = "me", relayEntries = entries)

        assertEquals(listOf("someone-else"), relevant.map { it.originDeviceId })
    }

    @Test
    fun everyGenuinelyOtherOriginPassesThrough() {
        val entries = listOf(relayEntry("device-a"), relayEntry("device-b"))

        val relevant = relevantRelayEntries(myDeviceId = "me", relayEntries = entries)

        assertEquals(entries, relevant)
    }

    @Test
    fun anEmptyManifestStaysEmpty() {
        assertTrue(relevantRelayEntries(myDeviceId = "me", relayEntries = emptyList()).isEmpty())
    }

    // dedupRelayRows — a relay-only row must drop the instant its origin becomes directly
    // BLE-visible, so the same source never shows twice in the Mule Mode device list.

    private fun relayRow(originDeviceId: String) = DiscoveredDevice(
        deviceKey = "relay:$originDeviceId:race",
        advertisement = null,
        deviceId = originDeviceId,
        relayedViaDeviceName = "some-mule",
    )

    @Test
    fun aRelayRowIsDroppedOnceItsOriginIsDirectlyVisible() {
        val relayRows = mapOf("relay:phone-a:race" to relayRow("phone-a"))

        val deduped = dedupRelayRows(directDeviceIds = setOf("phone-a"), relayRows = relayRows)

        assertTrue(deduped.isEmpty())
    }

    @Test
    fun aRelayRowSurvivesWhenNoDirectEntryMatchesItsOrigin() {
        val relayRows = mapOf("relay:phone-a:race" to relayRow("phone-a"))

        val deduped = dedupRelayRows(directDeviceIds = setOf("phone-b"), relayRows = relayRows)

        assertEquals(relayRows, deduped)
    }

    @Test
    fun onlyTheMatchingRelayRowIsDroppedNotOthers() {
        val relayRows = mapOf(
            "relay:phone-a:race" to relayRow("phone-a"),
            "relay:phone-b:race" to relayRow("phone-b"),
        )

        val deduped = dedupRelayRows(directDeviceIds = setOf("phone-a"), relayRows = relayRows)

        assertEquals(setOf("phone-b"), deduped.values.map { it.deviceId }.toSet())
    }

    // previouslySeenDevices — MuleModeScreen's "Previously seen" list: the persisted roster
    // minus whatever's already showing up live, so the same device never shows twice.

    private fun known(deviceId: String, name: String = "device-$deviceId") = KnownDeviceEntity(deviceId, name, 0L)

    @Test
    fun aKnownDeviceNotCurrentlyLiveIsIncluded() {
        val result = previouslySeenDevices(known = listOf(known("phone-a")), liveDeviceIds = emptySet())

        assertEquals(listOf("phone-a"), result.map { it.deviceId })
    }

    @Test
    fun aKnownDeviceCurrentlyLiveIsExcluded() {
        val result = previouslySeenDevices(known = listOf(known("phone-a"), known("phone-b")), liveDeviceIds = setOf("phone-a"))

        assertEquals(listOf("phone-b"), result.map { it.deviceId })
    }

    @Test
    fun anEmptyRosterStaysEmpty() {
        assertTrue(previouslySeenDevices(known = emptyList(), liveDeviceIds = setOf("phone-a")).isEmpty())
    }

    // withLastPulledAtMillis — the per-device "Last pulled" feedback NearbyDevicesSection shows
    // against every live row, joined from PulledSourceSummary rather than tracked in
    // DiscoveredDevice itself.

    private fun summary(sourceDeviceId: String, sourceRaceLabel: String = "race-1", lastPulledAtMillis: Long = 1_000L) =
        PulledSourceSummary(sourceRaceLabel, sourceDeviceId, deviceName = "device-$sourceDeviceId", lastPulledAtMillis, lastLineNumber = 5L)

    @Test
    fun fillsInLastPulledAtMillisForAMatchingDeviceIdAndRaceLabel() {
        val devices = listOf(DiscoveredDevice(deviceKey = "phone-a", advertisement = null, deviceId = "phone-a", raceLabel = "race-1"))

        val result = withLastPulledAtMillis(devices, listOf(summary("phone-a", "race-1", lastPulledAtMillis = 5_000L)))

        assertEquals(5_000L, result.single().lastPulledAtMillis)
    }

    @Test
    fun leavesARowWithNoMatchingSummaryAtItsDefaultNull() {
        val devices = listOf(DiscoveredDevice(deviceKey = "phone-a", advertisement = null, deviceId = "phone-a", raceLabel = "race-1"))

        val result = withLastPulledAtMillis(devices, emptyList())

        assertNull(result.single().lastPulledAtMillis)
    }

    @Test
    fun aRaceLabelMismatchIsNotTreatedAsAMatch() {
        // The same physical device running two different race labels over time must not have
        // one race label's pull time bleed onto the other's row — see PulledSourceSummary's own
        // doc on why a source is grouped by (device, race label) together, never device alone.
        val devices = listOf(DiscoveredDevice(deviceKey = "phone-a", advertisement = null, deviceId = "phone-a", raceLabel = "race-2"))

        val result = withLastPulledAtMillis(devices, listOf(summary("phone-a", "race-1")))

        assertNull(result.single().lastPulledAtMillis)
    }

    @Test
    fun aSelfRowWithNoDeviceIdIsLeftUnchanged() {
        val selfDevice = DiscoveredDevice(deviceKey = "self", advertisement = null, deviceId = null, isSelf = true)

        val result = withLastPulledAtMillis(listOf(selfDevice), listOf(summary("phone-a")))

        assertNull(result.single().lastPulledAtMillis)
    }

    // confirmedLineAfterFirstSighting — what a first-sighting connect (DeviceInfo only, no pull) may
    // vouch for. The regression it fixes: vouching for the peer's whole log left records already
    // held by a freshly-seen peer unpulled until the 60s verify backstop.

    @Test
    fun `first sighting with records outstanding vouches only for the pull cursor`() {
        val confirmed = confirmedLineAfterFirstSighting(peerLastLine = 7242L, pulledUpTo = 7239L)
        assertEquals(7239L, confirmed)
        // ...so the very next tick, seeing the peer advertise its real newest line, connects to pull.
        val d = device(confirmedLineNumber = confirmed, lastRealReadAtMillis = 1_000L)
        assertTrue(shouldConnect(d, identity(7242L), nowMillis = 1_000L, verifyIntervalMillis = 60_000L, force = false))
    }

    @Test
    fun `first sighting with nothing outstanding keeps the peer's full line and stays quiet`() {
        val confirmed = confirmedLineAfterFirstSighting(peerLastLine = 7239L, pulledUpTo = 7239L)
        assertEquals(7239L, confirmed)
        val d = device(confirmedLineNumber = confirmed, lastRealReadAtMillis = 1_000L)
        assertFalse(shouldConnect(d, identity(7239L), nowMillis = 2_000L, verifyIntervalMillis = 60_000L, force = false))
    }

    @Test
    fun `first sighting of a peer whose log is behind the cursor keeps the peer's line`() {
        // A peer that was reset (its newest line is below what we last pulled) has nothing to fetch by
        // cursor; the existing race-reset handling owns that case, so this must not invent a pull.
        assertEquals(5L, confirmedLineAfterFirstSighting(peerLastLine = 5L, pulledUpTo = 9L))
    }

    // shouldConnect — the connect-gating decision that replaces "connect+DeviceInfo-read every
    // visible device every tick" with "only when there's actually a reason to." Every case here
    // must fail SAFE toward connecting (never silently miss real new data) — the only thing
    // it's allowed to skip is a real, expensive GATT round trip to a device it already has
    // strong reason to believe is unchanged.

    private fun device(
        deviceId: String? = "phone-a",
        confirmedLineNumber: Long? = 10L,
        lastRealReadAtMillis: Long = 0L,
    ) = DiscoveredDevice(
        deviceKey = deviceId ?: "raw-address",
        advertisement = null,
        deviceId = deviceId,
        confirmedLineNumber = confirmedLineNumber,
        lastRealReadAtMillis = lastRealReadAtMillis,
    )

    private fun identity(lastLineNumber: Long, name: String = "phone-a") =
        MuleGattProfile.AdvertisedIdentity(lastLineNumber, MuleGattProfile.shortDeviceId(name), name)

    // connectReason — what started a visit, logged with it.

    private fun reason(
        d: DiscoveredDevice,
        advertised: Long? = d.confirmedLineNumber,
        now: Long = 1_000L,
        force: Boolean = false,
        pendingConfirmation: Boolean = false,
        confirmationIntervalMillis: Long = 15_000L,
    ) = connectReason(
        d, advertised?.let { identity(it) }, now, verifyIntervalMillis = 60_000L, force = force,
        pendingConfirmation = pendingConfirmation, confirmationRelayIntervalMillis = confirmationIntervalMillis,
    )

    @Test
    fun `each way of being dialed names its reason`() {
        val d = device(confirmedLineNumber = 10L, lastRealReadAtMillis = 0L)
        assertEquals(ConnectReason.FORCED, reason(d, force = true))
        assertEquals(ConnectReason.UNRESOLVED, reason(device(deviceId = null)))
        assertEquals(ConnectReason.UNRESOLVED, reason(device(confirmedLineNumber = null)))
        assertEquals(ConnectReason.ADVERT_UNREADABLE, reason(d, advertised = null))
        assertEquals(ConnectReason.ADVERT_NEWER, reason(d, advertised = 11L))
        assertEquals(ConnectReason.BACKSTOP, reason(d, now = 60_000L))
        assertEquals(ConnectReason.CONFIRMATION_DUE, reason(d, now = 15_000L, pendingConfirmation = true))
    }

    @Test
    fun `a quiet peer is left alone until a deadline`() {
        val d = device(confirmedLineNumber = 10L, lastRealReadAtMillis = 0L)
        assertNull(reason(d, now = 59_999L))
        assertNull(reason(d, now = 14_999L, pendingConfirmation = true))
    }

    @Test
    fun `a kicked confirmation needs no interval`() {
        val d = device(confirmedLineNumber = 10L, lastRealReadAtMillis = 999L)
        assertNull(reason(d, now = 1_000L, pendingConfirmation = true))
        assertEquals(ConnectReason.CONFIRMATION_DUE, reason(d, now = 1_000L, pendingConfirmation = true, confirmationIntervalMillis = 0L))
    }

    @Test
    fun `shouldConnect is exactly whether there is a reason`() {
        val d = device(confirmedLineNumber = 10L, lastRealReadAtMillis = 0L)
        for (advertised in listOf(9L, 10L, 11L)) for (now in listOf(1_000L, 20_000L, 70_000L)) for (pending in listOf(false, true)) {
            assertEquals(
                reason(d, advertised, now, pendingConfirmation = pending) != null,
                shouldConnect(d, identity(advertised), now, 60_000L, force = false, pendingConfirmation = pending, confirmationRelayIntervalMillis = 15_000L),
            )
        }
    }

    @Test
    fun forceAlwaysConnectsRegardlessOfAnythingElse() {
        val unchanged = device(confirmedLineNumber = 10L, lastRealReadAtMillis = 1_000L)

        assertTrue(shouldConnect(unchanged, identity(10L), nowMillis = 1_000L, verifyIntervalMillis = 60_000L, force = true))
    }

    @Test
    fun aNeverResolvedDeviceAlwaysConnects() {
        val neverResolved = device(deviceId = null, confirmedLineNumber = null)

        assertTrue(shouldConnect(neverResolved, identity(0L), nowMillis = 0L, verifyIntervalMillis = 60_000L, force = false))
    }

    @Test
    fun aResolvedDeviceWithNoConfirmedLineNumberYetAlwaysConnects() {
        // Shouldn't normally happen (mergeDeviceInfo always stamps both together), but nothing
        // here should assume that pairing holds.
        val partiallyResolved = device(deviceId = "phone-a", confirmedLineNumber = null)

        assertTrue(shouldConnect(partiallyResolved, identity(0L), nowMillis = 0L, verifyIntervalMillis = 60_000L, force = false))
    }

    @Test
    fun anUndecodableAdvertisementAlwaysConnects() {
        // Missed scan window, or a peer running an older build that predates this payload
        // entirely — must fail safe by connecting, exactly like this device's pre-redesign
        // behavior.
        val resolved = device(confirmedLineNumber = 10L, lastRealReadAtMillis = 1_000L)

        assertTrue(shouldConnect(resolved, decoded = null, nowMillis = 1_000L, verifyIntervalMillis = 60_000L, force = false))
    }

    @Test
    fun anAdvancedAdvertisedCounterConnects() {
        val resolved = device(confirmedLineNumber = 10L, lastRealReadAtMillis = 1_000L)

        assertTrue(shouldConnect(resolved, identity(11L), nowMillis = 1_000L, verifyIntervalMillis = 60_000L, force = false))
    }

    @Test
    fun anUnchangedCounterWithinTheVerifyIntervalSkipsConnecting() {
        val resolved = device(confirmedLineNumber = 10L, lastRealReadAtMillis = 1_000L)

        assertTrue(!shouldConnect(resolved, identity(10L), nowMillis = 30_000L, verifyIntervalMillis = 60_000L, force = false))
    }

    @Test
    fun theVerifyIntervalElapsingConnectsEvenWithAnUnchangedCounter() {
        // The periodic backstop — also what eventually notices a relay-manifest change, which
        // the advertised counter alone never reflects.
        val resolved = device(confirmedLineNumber = 10L, lastRealReadAtMillis = 1_000L)

        assertTrue(shouldConnect(resolved, identity(10L), nowMillis = 61_001L, verifyIntervalMillis = 60_000L, force = false))
    }

    @Test
    fun aLowerAdvertisedCounterThanConfirmedStillSkipsWithinTheInterval() {
        // Shouldn't normally happen (lastLineNumber only grows), but a stale/rolled-back
        // advertisement must not force an unnecessary connect on its own.
        val resolved = device(confirmedLineNumber = 10L, lastRealReadAtMillis = 1_000L)

        assertTrue(!shouldConnect(resolved, identity(5L), nowMillis = 1_500L, verifyIntervalMillis = 60_000L, force = false))
    }

    @Test
    fun aPendingConfirmationWaitsOutTheShorterRelayIntervalRatherThanConnectingImmediately() {
        // Regression test: an earlier version treated pendingConfirmation as an unconditional
        // "always true", which in a multi-phone mesh (several phones each independently owing
        // a relay for the same source) meant a forced reconnect on literally every tick for as
        // long as any confirmation stayed unrelayed — confirmed in the field as things getting
        // worse, not better. It must still be gated on an interval, just a shorter one than
        // verifyIntervalMillis.
        val resolved = device(confirmedLineNumber = 10L, lastRealReadAtMillis = 1_000L)

        assertTrue(
            !shouldConnect(
                resolved, identity(10L), nowMillis = 5_000L, verifyIntervalMillis = 60_000L, force = false,
                pendingConfirmation = true, confirmationRelayIntervalMillis = 15_000L,
            ),
        )
    }

    @Test
    fun aPendingConfirmationConnectsOnceItsOwnShorterIntervalElapses() {
        val resolved = device(confirmedLineNumber = 10L, lastRealReadAtMillis = 1_000L)

        assertTrue(
            shouldConnect(
                resolved, identity(10L), nowMillis = 16_001L, verifyIntervalMillis = 60_000L, force = false,
                pendingConfirmation = true, confirmationRelayIntervalMillis = 15_000L,
            ),
        )
    }

    @Test
    fun aSubprocessReportedFailureIsDescribedByItsMessageNotItsClassName() {
        assertEquals("disconnected (address may be stale)", describeConnectFailure(IllegalStateException("Disconnect detected")))
        assertEquals("Bluetooth service restarting", describeConnectFailure(IllegalStateException("subprocess not bound")))
        assertEquals("timeout", describeConnectFailure(IllegalStateException("Timed out waiting for 10000 ms")))
        assertEquals("IllegalStateException", describeConnectFailure(IllegalStateException("something else")))
        assertEquals("IllegalStateException", describeConnectFailure(IllegalStateException()))
    }

    // describeConnectFailure — classifies a failed readDeviceInfo attempt into a short,
    // operator-facing label shown on the device's own Nearby-devices row (see
    // DiscoveredDevice.lastFailureReason), so a repeat field occurrence (TODO.md's "Sony phone
    // claims they are unreachable" report) is diagnosable from the phone itself.

    @Test
    fun aPhaseTaggedTimeoutNamesItsPhase() {
        val phaseCause = try {
            runBlocking { withTimeout(0) { } }
            error("expected a TimeoutCancellationException")
        } catch (e: TimeoutCancellationException) {
            e
        }

        assertEquals("timeout (connecting)", describeConnectFailure(MulePhaseTimeoutException("connecting", phaseCause)))
        assertEquals("timeout (reading)", describeConnectFailure(MulePhaseTimeoutException("reading", phaseCause)))
    }

    @Test
    fun aTimeoutIsDescribedAsTimeout() {
        val cause = try {
            runBlocking { withTimeout(0) { } }
            error("expected a TimeoutCancellationException")
        } catch (e: TimeoutCancellationException) {
            e
        }

        assertEquals("timeout", describeConnectFailure(cause))
    }

    @Test
    fun aGattStatusExceptionIncludesItsNumericStatusCode() {
        assertEquals("GATT error 133", describeConnectFailure(GattStatusException(status = 133)))
    }

    @Test
    fun aNotConnectedExceptionIsDescribedAsDisconnected() {
        assertEquals("disconnected", describeConnectFailure(NotConnectedException()))
    }

    @Test
    fun anUnrecognisedFailureFallsBackToItsClassName() {
        assertEquals("IllegalStateException", describeConnectFailure(IllegalStateException("boom")))
    }

    // withFailedVisit — a failed visit must be recorded against the entry as it is now, and must
    // never bring back an entry a concurrent resolve has already merged away.

    private fun entry(key: String, deviceId: String?, failures: Int = 0) = DiscoveredDevice(
        deviceKey = key, advertisement = null, deviceId = deviceId, consecutiveFailures = failures,
    )

    @Test
    fun aFailedVisitBumpsTheFailureCountOfTheStoredEntry() {
        val devices = mapOf("phone-a" to entry("phone-a", "phone-a", failures = 1))

        val result = withFailedVisit(devices, "phone-a", "timed out")

        assertEquals(2, result.getValue("phone-a").consecutiveFailures)
        assertEquals("timed out", result.getValue("phone-a").lastFailureReason)
    }

    @Test
    fun aFailedVisitToAnEntryThatIsGoneDoesNotBringItBack() {
        // The address key was merged into the phone's deviceId key while the visit was in flight.
        val devices = mapOf("phone-a" to entry("phone-a", "phone-a"))

        val result = withFailedVisit(devices, "7D:02:3F:0C:32:F3", "timed out")

        assertEquals(devices, result)
    }

    @Test
    fun theThirdConsecutiveFailureFlipsTheEntryToUnreachable() {
        val devices = mapOf("phone-a" to entry("phone-a", "phone-a", failures = 2))

        assertTrue(withFailedVisit(devices, "phone-a", null).getValue("phone-a").unreachable)
    }

    // isSupersededByResolved — an unresolved entry for a phone another entry already resolved is a
    // stale duplicate under a rotated address and must not be dialed.

    @Test
    fun anUnresolvedEntryForAnAlreadyResolvedPhoneIsSuperseded() {
        val devices = mapOf(
            "phone-a" to entry("phone-a", "phone-a"),
            "7D:02:3F:0C:32:F3" to entry("7D:02:3F:0C:32:F3", null),
        )

        assertTrue(isSupersededByResolved(devices, "7D:02:3F:0C:32:F3", MuleGattProfile.shortDeviceId("phone-a")))
    }

    @Test
    fun anUnresolvedEntryForADifferentPhoneIsNotSuperseded() {
        val devices = mapOf(
            "phone-a" to entry("phone-a", "phone-a"),
            "7D:02:3F:0C:32:F3" to entry("7D:02:3F:0C:32:F3", null),
        )

        assertFalse(isSupersededByResolved(devices, "7D:02:3F:0C:32:F3", MuleGattProfile.shortDeviceId("phone-b")))
    }

    @Test
    fun anEntryThatCannotBeIdentifiedIsNeverSuperseded() {
        val devices = mapOf(
            "phone-a" to entry("phone-a", "phone-a"),
            "7D:02:3F:0C:32:F3" to entry("7D:02:3F:0C:32:F3", null),
        )

        assertFalse(isSupersededByResolved(devices, "7D:02:3F:0C:32:F3", null))
    }

    @Test
    fun aResolvedEntryIsNeverSupersededByItself() {
        val devices = mapOf("phone-a" to entry("phone-a", "phone-a"))

        assertFalse(isSupersededByResolved(devices, "phone-a", MuleGattProfile.shortDeviceId("phone-a")))
    }

    @Test
    fun anEntryThatIsGoneIsNotSuperseded() {
        val devices = mapOf("phone-a" to entry("phone-a", "phone-a"))

        assertFalse(isSupersededByResolved(devices, "7D:02:3F:0C:32:F3", MuleGattProfile.shortDeviceId("phone-a")))
    }
}

class PullInPagesTest {
    /** A fake source holding lines 1..[last]; [pull] returns the earliest [maxRecords] lines after `since`. */
    private class Source(val last: Long) {
        var stored = 0L
        val requests = mutableListOf<Pair<Long, Int>>()
        suspend fun pull(since: Long, maxRecords: Int): Int {
            requests += since to maxRecords
            val got = minOf(maxRecords.toLong(), last - since).coerceAtLeast(0).toInt()
            stored = since + got
            return got
        }
    }

    @Test
    fun `a small backlog is one short page`() = kotlinx.coroutines.runBlocking {
        val source = Source(last = 40)
        val total = pullInPages(0, 40, { source.stored }, pageSize = 150) { s, m -> source.pull(s, m) }
        assertEquals(40, total)
        assertEquals(listOf(0L to 150), source.requests)
    }

    @Test
    fun `a large backlog is fetched page after page until caught up`() = kotlinx.coroutines.runBlocking {
        val source = Source(last = 1_149)
        val total = pullInPages(3_581 - 3_581, 1_149, { source.stored }, pageSize = 150) { s, m -> source.pull(s, m) }
        assertEquals(1_149, total)
        assertEquals(8, source.requests.size)
        assertTrue(source.requests.all { it.second == 150 })
        assertEquals(listOf(0L, 150L, 300L, 450L, 600L, 750L, 900L, 1_050L), source.requests.map { it.first })
    }

    @Test
    fun `an exact multiple of the page size ends when the source's last line is reached`() = kotlinx.coroutines.runBlocking {
        val source = Source(last = 300)
        val total = pullInPages(0, 300, { source.stored }, pageSize = 150) { s, m -> source.pull(s, m) }
        assertEquals(300, total)
        assertEquals(2, source.requests.size)
    }

    @Test
    fun `stops when a full page makes no progress, rather than looping`() = kotlinx.coroutines.runBlocking {
        var calls = 0
        val total = pullInPages(10, 1_000, { 10L }, pageSize = 150) { _, m -> calls++; m }
        assertEquals(150, total)
        assertEquals(1, calls)
    }

    @Test
    fun `stops after the per-visit page cap and leaves the rest for the next visit`() = kotlinx.coroutines.runBlocking {
        val source = Source(last = 1_000_000)
        val total = pullInPages(0, 1_000_000, { source.stored }, pageSize = 150, maxPages = 5) { s, m -> source.pull(s, m) }
        assertEquals(750, total)
        assertEquals(5, source.requests.size)
    }

    @Test
    fun `a failure on a later page propagates after the earlier pages were stored`() = kotlinx.coroutines.runBlocking {
        val source = Source(last = 1_000)
        var failure: Throwable? = null
        try {
            pullInPages(0, 1_000, { source.stored }, pageSize = 150) { s, m ->
                if (s >= 300) throw IllegalStateException("link dropped")
                source.pull(s, m)
            }
        } catch (e: IllegalStateException) {
            failure = e
        }
        assertEquals("link dropped", failure?.message)
        assertEquals(300L, source.stored)
    }

    // syncStage — red until everything is pulled, orange until everything pulled has gone upstream, then green.

    @Test
    fun aDeviceStageGoesRedThenOrangeThenGreen() {
        val device = DiscoveredDevice(deviceKey = "a", advertisement = null, deviceId = "a")
        assertEquals(DeviceSyncStage.BEHIND, device.copy(unsyncedCount = 3, unpushedCount = 9).syncStage)
        assertEquals(DeviceSyncStage.BEHIND, device.copy(unreachable = true).syncStage)
        assertEquals(DeviceSyncStage.PULLED, device.copy(unsyncedCount = 0, unpushedCount = 9).syncStage)
        assertEquals(DeviceSyncStage.PUSHED, device.copy(unsyncedCount = 0, unpushedCount = 0).syncStage)
    }

    @Test
    fun theUnpushedCountComesFromTheSourceSummary() {
        val devices = listOf(DiscoveredDevice(deviceKey = "phone-a", advertisement = null, deviceId = "phone-a", raceLabel = "race-1"))
        val result = withLastPulledAtMillis(devices, listOf(PulledSourceSummary("race-1", "phone-a", deviceName = "device-phone-a", lastPulledAtMillis = 1_000L, lastLineNumber = 5L, unpushedCount = 4)))
        assertEquals(4, result.single().unpushedCount)
    }
}
