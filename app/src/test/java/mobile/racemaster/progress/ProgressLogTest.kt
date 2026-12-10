package mobile.racemaster.progress

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mobile.racemaster.mule.ProgressPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun str(s: String) = JsonPrimitive(s)

private fun rec(line: Long, stamp: Long, bib: Int, vararg set: Pair<String, JsonPrimitive>, clear: List<String>? = null, remove: Boolean? = null) =
    ProgressRecord(line, stamp, bib, set = set.toMap().takeIf { it.isNotEmpty() }, clear = clear, remove = remove)

private const val A = "aaaa0001"
private const val B = "bbbb0002"

/** Kotlin twin of the web app's test/progress-log.test.js: the same rules, the same expectations. */
class ProgressLogTest {

    // ---- vectors ----

    @Test
    fun vectorsRoundTripAndAreSortedByAuthor() {
        val v = mapOf(B to 3L, A to 17L)
        assertEquals("aaaa0001.17,bbbb0002.3", encodeVector(v))
        assertEquals(v, parseVector("aaaa0001.17,bbbb0002.3"))
        assertEquals("", encodeVector(emptyMap()))
    }

    @Test
    fun aMalformedVectorPartIsSkippedNotFatal() {
        assertEquals(mapOf(A to 5L), parseVector("garbage,aaaa0001.5,zz.9,,bbbb0002."))
        assertEquals(emptyMap<String, Long>(), parseVector(null))
        assertEquals(emptyMap<String, Long>(), parseVector(""))
    }

    // ---- folding ----

    @Test
    fun recordsAfterCountsWhatAPeerLacksAndMatchesWhatPageSinceWouldSend() {
        val logs: ProgressLogs = mapOf(
            "aaaa0001" to (1L..30L).map { rec(it, it, it.toInt(), "name" to str("n$it")) },
            "bbbb0002" to (1L..7L).map { rec(it, 100 + it, 100 + it.toInt(), "name" to str("m$it")) },
        )
        val peer = mapOf("aaaa0001" to 12L)

        assertEquals(18 + 7, recordsAfter(logs, peer))
        assertEquals(37, recordsAfter(logs, emptyMap()))
        assertEquals(0, recordsAfter(logs, vectorOf(logs)))
        assertEquals(recordsAfter(logs, peer), pageSince(logs, peer, Int.MAX_VALUE).pages.sumOf { it.records.size })
    }

    @Test
    fun foldDropsRecordsWhollySupersededByALaterRecordOfTheSameAuthor() {
        val log = listOf(
            rec(1, 10, 1, "name" to str("Old")),
            rec(2, 11, 2, "name" to str("Two")),
            rec(3, 12, 1, "name" to str("New")),
        )
        assertEquals(listOf(2L, 3L), foldRecords(log).map { it.lineNumber })
    }

    @Test
    fun foldKeepsARecordThatStillHoldsOneLiveFact() {
        val log = listOf(
            rec(1, 10, 1, "name" to str("N"), "category" to str("C")),
            rec(2, 11, 1, "name" to str("N2")),
        )
        assertEquals(listOf(1L, 2L), foldRecords(log).map { it.lineNumber })
    }

    @Test
    fun foldNeverDropsTheHighestLineSoTheCursorSurvives() {
        val log = listOf(rec(1, 10, 1, "name" to str("a")), rec(9, 20, 1, "name" to str("b")))
        assertEquals(9L, foldRecords(log).last().lineNumber)
    }

    @Test
    fun aRemoveSupersedesEarlierFactsOfThatBib() {
        val log = listOf(rec(1, 10, 7, "name" to str("x")), rec(2, 11, 7, remove = true))
        assertEquals(listOf(2L), foldRecords(log).map { it.lineNumber })
    }

    // ---- merge ----

    @Test
    fun theHigherStampWinsPerField() {
        val logs = mapOf(
            A to listOf(rec(1, 100, 1, "name" to str("from A"))),
            B to listOf(rec(1, 200, 1, "name" to str("from B"))),
        )
        assertEquals("from B", effectiveFacts(logs).getValue(1).getValue("name").content)
    }

    @Test
    fun anEqualStampBreaksTheTieByAuthorSoEveryReplicaAgrees() {
        val logs = mapOf(
            A to listOf(rec(1, 100, 1, "name" to str("from A"))),
            B to listOf(rec(1, 100, 1, "name" to str("from B"))),
        )
        assertEquals("from B", effectiveFacts(logs).getValue(1).getValue("name").content)
    }

    @Test
    fun aWinningClearMeansNoValue() {
        val logs = mapOf(
            A to listOf(rec(1, 100, 1, "finishTime" to str("10:00:00"))),
            B to listOf(rec(1, 200, 1, "name" to str("n"), clear = listOf("finishTime"))),
        )
        val facts = effectiveFacts(logs).getValue(1)
        assertNull(facts["finishTime"])
        assertEquals("n", facts.getValue("name").content)
    }

    @Test
    fun aRemoveHidesLowerStampedFactsButNotLaterOnes() {
        val logs = mapOf(
            A to listOf(rec(1, 100, 5, "name" to str("old"))),
            B to listOf(rec(1, 200, 5, remove = true)),
        )
        assertNull(effectiveFacts(logs)[5])
        val reAdded = logs + (A to (logs.getValue(A) + rec(2, 300, 5, "name" to str("back"))))
        assertEquals("back", effectiveFacts(reAdded).getValue(5).getValue("name").content)
    }

    // ---- the folded view ----

    @Test
    fun foldViewBuildsHeaderAndEntriesWithCheckpointTimes() {
        val logs = mapOf(
            A to listOf(
                rec(1, 1000, PROGRESS_HEADER_BIB, "raceName" to str("Spring 5k"), "course" to str("Seniors"), "timingMethod" to str("Beacons")),
                rec(2, 1001, 3, "name" to str("Dave"), "cp1" to str("10:11:12"), "beaconNumber" to JsonPrimitive(77)),
            ),
        )
        val view = foldView(logs)
        assertEquals("Spring 5k", view.raceName)
        assertEquals("Seniors", view.course)
        assertEquals("Beacons", view.timingMethod)
        val entry = view.entries.single()
        assertEquals(3, entry.bibNumber)
        assertEquals(mapOf("1" to "10:11:12"), entry.cpTimes)
        assertEquals(77, entry.beaconNumber)
        assertNull(entry.beaconBatteryPercent)
        assertEquals("1970-01-01T00:00:01.001Z", view.generatedAt)
    }

    @Test
    fun foldViewOfNothingIsEmpty() {
        val view = foldView(emptyMap())
        assertTrue(view.entries.isEmpty())
        assertEquals("", view.generatedAt)
    }

    // ---- pages ----

    private val twentyFive = (1L..25L).map { rec(it, 1000 + it, it.toInt(), "name" to str("R$it")) }

    @Test
    fun pageSinceSendsOnlyWhatTheReceiverLacksAndSaysWhenMoreRemains() {
        val first = pageSince(mapOf(A to twentyFive), emptyMap(), 20)
        assertEquals(1, first.pages.size)
        assertEquals(0L, first.pages[0].from)
        assertEquals(20L, first.pages[0].upTo)
        assertTrue(first.more)
        val rest = pageSince(mapOf(A to twentyFive), mapOf(A to 20L), 20)
        assertEquals(5, rest.pages[0].records.size)
        assertEquals(false, rest.more)
        assertTrue(pageSince(mapOf(A to twentyFive), mapOf(A to 25L), 20).pages.isEmpty())
    }

    @Test
    fun pageSinceSpansAuthorsWithinTheRecordBudget() {
        val logs = mapOf(A to twentyFive.take(15), B to twentyFive.take(15))
        val page = pageSince(logs, emptyMap(), 20)
        assertEquals(listOf(A, B), page.pages.map { it.author })
        assertEquals(listOf(15, 5), page.pages.map { it.records.size })
        assertTrue(page.more)
    }

    @Test
    fun chunkEnvelopeSplitsIntoContiguousPagesAndKeepsAdoptionFieldsOnEvery() {
        val payload = ProgressPayload(
            pages = listOf(ProgressPage(A, 0, 25, twentyFive)),
            targetDeviceId = "dev", targetRaceLabel = "race",
        )
        val pieces = chunkEnvelope(payload, 10)
        assertEquals(listOf(10, 10, 5), pieces.map { p -> p.pages.sumOf { it.records.size } })
        assertEquals(listOf(0L, 10L, 20L), pieces.map { it.pages[0].from })
        assertEquals(listOf(true, true, false), pieces.map { it.more })
        assertTrue(pieces.all { it.targetDeviceId == "dev" && it.targetRaceLabel == "race" })
        // each piece applies right after the one before it, with no hole
        var logs: ProgressLogs = emptyMap()
        for (piece in pieces) {
            val out = applyPages(logs, piece.pages)
            assertEquals(0, out.rejected)
            logs = out.logs
        }
        assertEquals(25L, vectorOf(logs)[A])
    }

    @Test
    fun anAdoptionOnlyEnvelopeIsNotSplit() {
        val payload = ProgressPayload(targetDeviceId = "dev", targetRaceLabel = "race")
        assertEquals(listOf(payload), chunkEnvelope(payload, 10))
    }

    @Test
    fun mergePagesUnitesTouchingPagesAndDropsTheOneAHoleStrandsOfTheTwo() {
        val a = ProgressPage(A, 0, 10, twentyFive.subList(0, 10))
        val b = ProgressPage(A, 10, 20, twentyFive.subList(10, 20))
        val united = mergePages(listOf(a), listOf(b)).single()
        assertEquals(0L, united.from)
        assertEquals(20L, united.upTo)
        val far = ProgressPage(A, 22, 25, twentyFive.subList(22, 25))
        assertEquals(25L, mergePages(listOf(a), listOf(far)).single().upTo)
        assertEquals(setOf(A, B), mergePages(listOf(a), listOf(ProgressPage(B, 0, 1, listOf(rec(1, 5, 1, "name" to str("x")))))).map { it.author }.toSet())
    }

    // ---- validation and apply ----

    private fun page(vararg records: ProgressRecord, from: Long = 0, author: String = A) =
        ProgressPage(author, from, records.last().lineNumber, records.toList())

    @Test
    fun applyIsIdempotentAndSkipsWhatItAlreadyHolds() {
        val p = page(rec(1, 10, 1, "name" to str("a")), rec(2, 11, 2, "name" to str("b")))
        val once = applyPages(emptyMap(), listOf(p))
        assertEquals(2, once.applied)
        val twice = applyPages(once.logs, listOf(p))
        assertEquals(0, twice.applied)
        assertEquals(0, twice.rejected)
        assertEquals(once.logs, twice.logs)
    }

    @Test
    fun aPageThatWouldLeaveAHoleIsRejectedAndChangesNothing() {
        val held = applyPages(emptyMap(), listOf(page(rec(1, 10, 1, "name" to str("a"))))).logs
        val out = applyPages(held, listOf(page(rec(7, 20, 2, "name" to str("b")), from = 5)))
        assertEquals(1, out.rejected)
        assertEquals(held, out.logs)
    }

    @Test
    fun anOverlappingPageAppliesOnlyItsNewTail() {
        val held = applyPages(emptyMap(), listOf(page(rec(1, 10, 1, "name" to str("a")), rec(2, 11, 2, "name" to str("b"))))).logs
        val out = applyPages(held, listOf(page(rec(2, 11, 2, "name" to str("b")), rec(3, 12, 3, "name" to str("c")), from = 1)))
        assertEquals(1, out.applied)
        assertEquals(3L, vectorOf(out.logs)[A])
    }

    @Test
    fun invalidPagesAreRejectedWhole() {
        fun rejected(p: ProgressPage) = applyPages(emptyMap(), listOf(p)).rejected == 1
        assertTrue("bad author", rejected(page(rec(1, 10, 1, "name" to str("a")), author = "XYZ")))
        assertTrue("unknown field", rejected(page(rec(1, 10, 1, "shoeSize" to str("9")))))
        assertTrue("header field on a runner", rejected(page(rec(1, 10, 1, "raceName" to str("x")))))
        assertTrue("empty value", rejected(page(rec(1, 10, 1, "name" to str("")))))
        assertTrue("number where text belongs", rejected(page(rec(1, 10, 1, "name" to JsonPrimitive(5)))))
        assertTrue("text where a number belongs", rejected(page(rec(1, 10, 1, "beaconNumber" to str("7")))))
        assertTrue("over-long text", rejected(page(rec(1, 10, 1, "name" to str("x".repeat(201))))))
        assertTrue("removing the header", rejected(page(rec(1, 10, PROGRESS_HEADER_BIB, remove = true))))
        assertTrue("a record that does nothing", rejected(page(ProgressRecord(1, 10, 1))))
        assertTrue("upTo that is not the last line", rejected(ProgressPage(A, 0, 9, listOf(rec(1, 10, 1, "name" to str("a"))))))
        assertTrue("lines not ascending", rejected(ProgressPage(A, 0, 1, listOf(rec(2, 10, 1, "name" to str("a")), rec(1, 11, 1, "name" to str("b"))))))
        assertTrue("checkpoint number out of range", rejected(page(rec(1, 10, 1, "cp0" to str("10:00:00")))))
    }

    @Test
    fun aBadPageDoesNotStopTheGoodOnesAroundIt() {
        val good = page(rec(1, 10, 1, "name" to str("a")))
        val bad = page(rec(1, 10, 1, "shoeSize" to str("9")), author = B)
        val out = applyPages(emptyMap(), listOf(bad, good))
        assertEquals(1, out.rejected)
        assertEquals(1, out.applied)
    }

    // ---- wire shape ----

    @Test
    fun recordsKeepTheirNumberVersusTextDistinctionThroughJson() {
        val json = Json { ignoreUnknownKeys = true }
        val p = page(rec(1, 10, 1, "beaconNumber" to JsonPrimitive(77), "name" to str("7")))
        val text = json.encodeToString(ProgressPage.serializer(), p)
        assertTrue(text, text.contains("\"beaconNumber\":77"))
        assertTrue(text, text.contains("\"name\":\"7\""))
        assertEquals(p, json.decodeFromString(ProgressPage.serializer(), text))
    }

    @Test
    fun aNestedObjectWhereAValueBelongsFailsToDecodeRatherThanBeingStored() {
        val json = Json { ignoreUnknownKeys = true }
        val bad = """{"author":"aaaa0001","from":0,"upTo":1,"records":[{"lineNumber":1,"stamp":5,"bib":1,"set":{"name":{"x":1}}}]}"""
        val result = runCatching { json.decodeFromString(ProgressPage.serializer(), bad) }
        assertTrue(result.isFailure)
    }

    // ---- conformance with the web app's own module ----

    @Serializable
    private class Fixture(val vector: String, val pages: List<ProgressPage>, val view: JsonObject)

    // The fixture is produced by the web app's own js/progress-log.js (two authors: registrations,
    // checkpoint times, a beacon pairing, a rename, a removal). If the two implementations ever
    // disagree about a merge, this is where it shows. Regenerate it from the racemaster repo when
    // docs/progress-log.md changes.
    @Test
    fun aLogProducedByTheWebAppFoldsToTheViewTheWebAppComputed() {
        val json = Json { ignoreUnknownKeys = true }
        val fixture = json.decodeFromString<Fixture>(javaClass.getResourceAsStream("/progress-log-fixture.json")!!.bufferedReader().readText())
        val out = applyPages(emptyMap(), fixture.pages)
        assertEquals(0, out.rejected)
        assertEquals(fixture.vector, encodeVector(vectorOf(out.logs)))

        val view = foldView(out.logs)
        val expected = fixture.view
        assertEquals(expected.getValue("raceName").jsonPrimitive.content, view.raceName)
        assertEquals(expected.getValue("raceDate").jsonPrimitive.content, view.raceDate)
        assertEquals(expected.getValue("course").jsonPrimitive.content, view.course)
        assertEquals(expected.getValue("timingMethod").jsonPrimitive.content, view.timingMethod)
        val want: JsonArray = expected.getValue("entries").jsonArray
        assertEquals(want.size, view.entries.size)
        for ((i, e) in want.withIndex()) {
            val o = e.jsonObject
            val got = view.entries[i]
            assertEquals(o.getValue("bibNumber").jsonPrimitive.int, got.bibNumber)
            assertEquals(o.getValue("name").jsonPrimitive.content, got.name)
            assertEquals(o.getValue("category").jsonPrimitive.content, got.category)
            assertEquals(o.getValue("cpTimes").jsonObject.mapValues { it.value.jsonPrimitive.content }, got.cpTimes)
            assertEquals(o.getValue("beaconNumber").jsonPrimitive.int.takeIf { it > 0 }, got.beaconNumber)
            assertEquals(o.getValue("beaconClosedAt").jsonPrimitive.content, got.beaconClosedAt.orEmpty())
            assertEquals(o["beaconBatteryPercent"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonPrimitive?.int, got.beaconBatteryPercent)
        }
        // runner 30 was removed by the second author; runner 10 was renamed by it
        assertTrue(view.entries.none { it.bibNumber == 30 })
        assertEquals("Renamed Runner", view.entries.first { it.bibNumber == 10 }.name)
    }

    @Test
    fun advancedByMovesEachAuthorUpToItsPageAndNeverBack() {
        val vector = mapOf("aaaa0001" to 40L, "aaaa0002" to 5L)
        val pages = listOf(
            ProgressPage("aaaa0001", from = 0, upTo = 20, records = emptyList()),
            ProgressPage("aaaa0002", from = 5, upTo = 25, records = emptyList()),
            ProgressPage("aaaa0003", from = 0, upTo = 7, records = emptyList()),
        )

        assertEquals(mapOf("aaaa0001" to 40L, "aaaa0002" to 25L, "aaaa0003" to 7L), advancedBy(vector, pages))
        assertEquals(vector, advancedBy(vector, emptyList()))
    }

    @Test
    fun pagesNotYetHeldDropsOnlyPagesEndingAtOrBeforeTheCursor() {
        val a1 = ProgressPage("aaaa0001", from = 0, upTo = 20, records = emptyList())
        val a2 = ProgressPage("aaaa0001", from = 20, upTo = 40, records = emptyList())
        val b1 = ProgressPage("aaaa0002", from = 0, upTo = 10, records = emptyList())

        // holds aaaa0001 up to 20 (a1 is redundant, a2 is next) and nothing of aaaa0002
        assertEquals(listOf(a2, b1), pagesNotYetHeld(listOf(a1, a2, b1), mapOf("aaaa0001" to 20L)))
        // a cursor inside a page keeps the page whole
        assertEquals(listOf(a2), pagesNotYetHeld(listOf(a2), mapOf("aaaa0001" to 30L)))
        assertEquals(emptyList<ProgressPage>(), pagesNotYetHeld(listOf(a1, a2, b1), mapOf("aaaa0001" to 40L, "aaaa0002" to 10L)))
        assertEquals(listOf(a1, a2, b1), pagesNotYetHeld(listOf(a1, a2, b1), emptyMap()))
    }
}
