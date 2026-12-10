package mobile.racemaster.mule

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import mobile.racemaster.progress.ProgressPage
import mobile.racemaster.progress.ProgressRecord
import mobile.racemaster.settings.AppMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MuleGattProfileTest {
    private val json = Json { ignoreUnknownKeys = true }

    // encodeAdvertisedIdentity/decodeAdvertisedIdentity — the scan-response payload
    // MuleSyncEngine's shouldConnect gate relies on to decide whether a real GATT connect is
    // even worth attempting. Must round-trip exactly for a normal name, must never throw (only
    // ever return null) for anything malformed, and must always stay inside the legacy 31-byte
    // scan-response budget even for a pathologically long name.

    @Test
    fun roundTripsAnOrdinaryNameAndCounter() {
        // "fox" is 3 bytes — exactly ADVERTISED_NAME_MAX_BYTES (3), and not a two-word hyphenated
        // name, so abbreviateDeviceName leaves it alone and it round-trips untruncated;
        // truncation itself is covered by the tests below.
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(
            lastLineNumber = 42L, deviceId = "device-a", deviceName = "fox",
        )

        val decoded = MuleGattProfile.decodeAdvertisedIdentity(encoded)

        assertEquals(
            MuleGattProfile.AdvertisedIdentity(42L, MuleGattProfile.shortDeviceId("device-a"), "fox"),
            decoded,
        )
    }

    // groupRaceId/locationCode — the convergence-group fingerprint (see AdvertisedIdentity's own
    // doc) that lets two phones recognize "same race, same station" without connecting.

    @Test
    fun roundTripsGroupRaceIdAndLocationCodeAlongsideEverythingElse() {
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(
            lastLineNumber = 7L, deviceId = "device-a", deviceName = "fox",
            raceLabel = "lmv-seniors-23-08-2026", location = "Finish",
        )

        val decoded = MuleGattProfile.decodeAdvertisedIdentity(encoded)

        assertEquals(
            MuleGattProfile.AdvertisedIdentity(
                7L, MuleGattProfile.shortDeviceId("device-a"), "fox", null,
                MuleGattProfile.groupRaceId("lmv-seniors-23-08-2026"), MuleGattProfile.locationCode("Finish"),
            ),
            decoded,
        )
    }

    @Test
    fun blankRaceLabelAndLocationEncodeAsZeroRatherThanARealHash() {
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(
            lastLineNumber = 0L, deviceId = "device-a", deviceName = "",
        )

        val decoded = MuleGattProfile.decodeAdvertisedIdentity(encoded)

        assertEquals(0, decoded!!.groupRaceId)
        assertEquals(0.toByte(), decoded.locationCode)
    }

    @Test
    fun groupRaceIdDiffersForDifferentRaceLabels() {
        assertTrue(MuleGattProfile.groupRaceId("race-a") != MuleGattProfile.groupRaceId("race-b"))
    }

    @Test
    fun twoPhonesAtTheSameStationOfTheSameRaceEncodeTheSameGroup() {
        val phoneOne = MuleGattProfile.decodeAdvertisedIdentity(
            MuleGattProfile.encodeAdvertisedIdentity(
                1L, "device-a", "one", AppMode.BIBS, raceLabel = "lmv-23-08-2026", location = "Start",
            ),
        )!!
        val phoneTwo = MuleGattProfile.decodeAdvertisedIdentity(
            MuleGattProfile.encodeAdvertisedIdentity(
                50L, "device-b", "two", AppMode.BIBS, raceLabel = "lmv-23-08-2026", location = "Start",
            ),
        )!!

        assertEquals(phoneOne.groupRaceId, phoneTwo.groupRaceId)
        assertEquals(phoneOne.locationCode, phoneTwo.locationCode)
    }

    @Test
    fun neverExceedsTheManufacturerDataByteBudgetEvenForAPathologicallyLongName() {
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(
            lastLineNumber = 999L,
            deviceId = "device-a",
            deviceName = "a".repeat(500),
        )

        // 4 bytes of manufacturer-data overhead (2-byte AD length+type header + 2-byte company
        // ID) are added by the platform, not by us — our own bytes must leave room for those
        // within the legacy 31-byte scan-response payload cap.
        assertTrue("encoded payload was ${encoded.size} bytes", encoded.size <= 31 - 4)
    }

    @Test
    fun truncatesOnACodepointBoundaryRatherThanSplittingAMultiByteCharacter() {
        // Each "e" here is a 3-byte UTF-8 codepoint (U+1F98D-adjacent BMP stand-in avoided —
        // use a real multi-byte char: "é" is 2 bytes in UTF-8).
        val longMultiByteName = "é".repeat(30)

        val encoded = MuleGattProfile.encodeAdvertisedIdentity(
            lastLineNumber = 1L, deviceId = "device-a", deviceName = longMultiByteName,
        )
        val decoded = MuleGattProfile.decodeAdvertisedIdentity(encoded)

        assertTrue(decoded != null)
        // Must decode as valid UTF-8 (would throw/produce replacement chars if a multi-byte
        // sequence had been split) and never exceed the byte budget.
        assertTrue(decoded!!.deviceName.encodeToByteArray().size <= MuleGattProfile.ADVERTISED_NAME_MAX_BYTES)
        assertTrue(decoded.deviceName.all { it == 'é' })
    }

    @Test
    fun decodeReturnsNullForNullBytes() {
        assertNull(MuleGattProfile.decodeAdvertisedIdentity(null))
    }

    @Test
    fun decodeReturnsNullForWrongMagic() {
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(1L, "device-a", "name")
        encoded[0] = 0x00

        assertNull(MuleGattProfile.decodeAdvertisedIdentity(encoded))
    }

    @Test
    fun decodeReturnsNullForAnUnrecognizedFutureFormatVersion() {
        // Simulates an old-build requester talking to a peer running a future wire format —
        // must degrade to "unknown," not throw or misinterpret the bytes.
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(1L, "device-a", "name")
        encoded[MuleGattProfile.ADVERTISING_MAGIC.size] = (MuleGattProfile.ADVERTISING_FORMAT_VERSION + 1).toByte()

        assertNull(MuleGattProfile.decodeAdvertisedIdentity(encoded))
    }

    @Test
    fun decodeReturnsNullForATruncatedArray() {
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(1L, "device-a", "name")

        assertNull(MuleGattProfile.decodeAdvertisedIdentity(encoded.copyOfRange(0, 3)))
        assertNull(MuleGattProfile.decodeAdvertisedIdentity(ByteArray(0)))
    }

    @Test
    fun decodeReturnsNullWhenDeclaredNameLengthExceedsWhatsActuallyThere() {
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(1L, "device-a", "name")
        // Corrupt the nameLen byte (right after
        // magic+version+mode+counter+shortDeviceId+groupRaceId+locationCode+pickHint) to claim
        // more bytes than actually follow.
        val nameLenIndex = MuleGattProfile.ADVERTISING_MAGIC.size + 1 + 1 + 4 +
            MuleGattProfile.SHORT_DEVICE_ID_BYTES + MuleGattProfile.GROUP_RACE_ID_BYTES + 1 +
            MuleGattProfile.PICK_HINT_BYTES
        encoded[nameLenIndex] = 100

        assertNull(MuleGattProfile.decodeAdvertisedIdentity(encoded))
    }

    @Test
    fun abbreviatesATwoWordHyphenatedNameInsteadOfPlainPrefixTruncation() {
        // first+last letter of the first word, plus first letter of the second — spreads the
        // 3-byte budget across both words rather than collapsing onto a shared prefix.
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(1L, "device-a", "mighty-bunting")

        val decoded = MuleGattProfile.decodeAdvertisedIdentity(encoded)

        assertEquals("myb", decoded!!.deviceName)
    }

    @Test
    fun abbreviationDistinguishesNamesAPlainPrefixWouldCollapseTogether() {
        val mightyBunting = MuleGattProfile.decodeAdvertisedIdentity(
            MuleGattProfile.encodeAdvertisedIdentity(1L, "device-a", "mighty-bunting"),
        )!!
        val mightyFalcon = MuleGattProfile.decodeAdvertisedIdentity(
            MuleGattProfile.encodeAdvertisedIdentity(1L, "device-b", "mighty-falcon"),
        )!!

        assertTrue(mightyBunting.deviceName != mightyFalcon.deviceName)
    }

    @Test
    fun abbreviationFallsBackToPlainTruncationForANameThatIsNotTwoHyphenatedWords() {
        // No hyphen at all — nothing for abbreviateDeviceName to split on, so the caller's own
        // byte-budget loop just truncates from the end as before.
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(1L, "device-a", "swiftly")

        val decoded = MuleGattProfile.decodeAdvertisedIdentity(encoded)

        assertEquals("swi", decoded!!.deviceName)
    }

    // pickHint — the broadcast stand-in for a GATT-read pick (see its own doc for why this
    // replaces startPairingDiscoveryLoop's old connect-based exchange).

    @Test
    fun pickHintDefaultsToZeroWhenNoPickIsGiven() {
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(1L, "device-a", "cat")

        val decoded = MuleGattProfile.decodeAdvertisedIdentity(encoded)

        assertEquals(0.toShort(), decoded!!.pickHint)
    }

    @Test
    fun pickHintRoundTripsATruncatedOwnPick() {
        val pickedId = MuleGattProfile.shortDeviceId("device-b")
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(
            1L, "device-a", "cat", ownPickedShortDeviceId = pickedId,
        )

        val decoded = MuleGattProfile.decodeAdvertisedIdentity(encoded)

        assertEquals(MuleGattProfile.pickHint(pickedId), decoded!!.pickHint)
    }

    @Test
    fun encodesAnEmptyNameFine() {
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(0L, "device-a", "")

        assertEquals(
            MuleGattProfile.AdvertisedIdentity(0L, MuleGattProfile.shortDeviceId("device-a"), ""),
            MuleGattProfile.decodeAdvertisedIdentity(encoded),
        )
    }

    // shortDeviceId — the fingerprint that lets MuleSyncEngine recognize the same phone across
    // a BLE address rotation without connecting first (see its own doc on the phone side).

    @Test
    fun shortDeviceIdIsDeterministicForTheSameDeviceId() {
        assertEquals(MuleGattProfile.shortDeviceId("device-a"), MuleGattProfile.shortDeviceId("device-a"))
    }

    @Test
    fun shortDeviceIdDiffersForDifferentDeviceIds() {
        assertTrue(MuleGattProfile.shortDeviceId("device-a") != MuleGattProfile.shortDeviceId("device-b"))
    }

    @Test
    fun roundTripsTheShortDeviceIdAlongsideEverythingElse() {
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(1L, "some-real-uuid-looking-id", "name")

        val decoded = MuleGattProfile.decodeAdvertisedIdentity(encoded)

        assertEquals(MuleGattProfile.shortDeviceId("some-real-uuid-looking-id"), decoded!!.shortDeviceId)
    }

    // mode — this device's own recording mode at advertise time, legacy/informational only (see
    // AdvertisedIdentity's own doc for why no picker filter relies on it anymore) — still must
    // round-trip exactly, since it sits at a fixed offset in the payload other fields are read
    // relative to.

    @Test
    fun roundTripsEachModeAlongsideNameAndCounter() {
        for (mode in AppMode.entries) {
            // "Cat" is 3 bytes — exactly ADVERTISED_NAME_MAX_BYTES, and not a two-word hyphenated
            // name, so this round-trips untruncated.
            val encoded = MuleGattProfile.encodeAdvertisedIdentity(7L, "device-a", "Cat", mode)
            val decoded = MuleGattProfile.decodeAdvertisedIdentity(encoded)

            assertEquals(
                MuleGattProfile.AdvertisedIdentity(7L, MuleGattProfile.shortDeviceId("device-a"), "Cat", mode),
                decoded,
            )
        }
    }

    @Test
    fun omittingModeEncodesAndDecodesAsNull() {
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(1L, "device-a", "cat")

        assertEquals(
            MuleGattProfile.AdvertisedIdentity(1L, MuleGattProfile.shortDeviceId("device-a"), "cat", null),
            MuleGattProfile.decodeAdvertisedIdentity(encoded),
        )
    }

    @Test
    fun decodeTreatsAnUnrecognizedModeByteAsNullRatherThanFailingTheWholePayload() {
        val encoded = MuleGattProfile.encodeAdvertisedIdentity(1L, "device-a", "cat", AppMode.TIME)
        // Corrupt the mode byte (right after magic+version) to a value no build has ever used —
        // simulates a newer build's mode reaching an older decoder. Must still decode
        // everything else fine, not reject the whole payload the way an unrecognized
        // ADVERTISING_FORMAT_VERSION does.
        val modeIndex = MuleGattProfile.ADVERTISING_MAGIC.size + 1
        encoded[modeIndex] = 99

        assertEquals(
            MuleGattProfile.AdvertisedIdentity(1L, MuleGattProfile.shortDeviceId("device-a"), "cat", null),
            MuleGattProfile.decodeAdvertisedIdentity(encoded),
        )
    }

    // ProgressPayload — one envelope of progress-log pages (docs/progress-log.md), carried over
    // BLE (PROGRESS_CHARACTERISTIC_UUID), the local WiFi server, and the targeted-relay inbox.

    @Test
    fun progressPayloadRoundTripsExactly() {
        val payload = ProgressPayload(
            pages = listOf(
                ProgressPage(
                    author = "aaaa0001", from = 0, upTo = 2,
                    records = listOf(
                        ProgressRecord(1, 1000, 0, set = mapOf("raceName" to JsonPrimitive("Test Race"), "course" to JsonPrimitive("Seniors"))),
                        ProgressRecord(2, 1001, 1, set = mapOf("name" to JsonPrimitive("Dave"), "beaconNumber" to JsonPrimitive(7)), clear = listOf("finishTime")),
                    ),
                ),
            ),
            more = true,
        )

        val decoded = json.decodeFromString<ProgressPayload>(json.encodeToString(payload))

        assertEquals(payload, decoded)
    }

    @Test
    fun aProgressPayloadFromTheWebAppDecodes() {
        val decoded = json.decodeFromString<ProgressPayload>(
            """{"pages":[{"author":"aaaa0001","from":0,"upTo":2,"records":[{"lineNumber":2,"stamp":1700000000001,"bib":5,"set":{"cp3":"10:42:17","beaconNumber":77}},{"lineNumber":2,"stamp":1700000000002,"bib":6,"remove":true}]}],"more":false}""",
        )

        val records = decoded.pages.single().records
        assertEquals(1700000000001L, records[0].stamp)
        assertEquals(77, records[0].set!!.getValue("beaconNumber").int)
        assertEquals(true, records[1].remove)
    }

    // The adoption fields a relay-forwarded payload from the web app carries so a logged-in mule
    // can write the server's adoption marker on its behalf (see
    // PeripheralSyncService.handleProgressPayload) — absent on every other payload.
    @Test
    fun progressPayloadCarriesAdoptionFields() {
        val decoded = json.decodeFromString<ProgressPayload>(
            """{"pages":[],"targetDeviceId":"d1","targetRaceLabel":"lmv-seniors","fromRaceLabel":"unknown-26-09-23","targetDeviceName":"brave-reef"}""",
        )

        assertEquals("unknown-26-09-23", decoded.fromRaceLabel)
        assertEquals("brave-reef", decoded.targetDeviceName)
        assertEquals("lmv-seniors", decoded.targetRaceLabel)
    }

    @Test
    fun progressPayloadDecodesMissingFieldsAsDefaults() {
        val decoded = json.decodeFromString<ProgressPayload>("{}")

        assertEquals(ProgressPayload(), decoded)
        assertTrue(decoded.pages.isEmpty())
        assertEquals(false, decoded.more)
    }

    // DeviceInfo.progressVector — must default to "" so an old-build requester (or an old-build
    // responder being read by a new-build requester) still decodes fine either way.

    @Test
    fun deviceInfoProgressVectorDefaultsToEmptyWhenMissingFromTheWire() {
        val decoded = json.decodeFromString<DeviceInfo>(
            """{"deviceId":"dev1","raceLabel":"race-a","lastLineNumber":0}""",
        )

        assertEquals("", decoded.progressVector)
    }

    @Test
    fun deviceInfoProgressVectorRoundTripsWhenPresent() {
        val info = DeviceInfo(
            deviceId = "dev1", raceLabel = "race-a", lastLineNumber = 0,
            progressVector = "aaaa0001.17,bbbb0002.3",
        )

        val decoded = json.decodeFromString<DeviceInfo>(json.encodeToString(info))

        assertEquals("aaaa0001.17,bbbb0002.3", decoded.progressVector)
    }

    @Test
    fun aRelayManifestEntryWithoutAVectorDecodesAsUnknownNotEmpty() {
        val entry = json.decodeFromString<RelayManifestEntry>(
            """{"originDeviceId":"d","originDeviceName":"n","originRaceLabel":"r","lastLineNumber":4}""",
        )

        assertNull(entry.progressVector)
    }
}
