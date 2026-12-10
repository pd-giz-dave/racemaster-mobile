package mobile.racemaster.progress

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import mobile.racemaster.mule.ProgressEntry
import mobile.racemaster.mule.ProgressPayload
import java.time.Instant

// Per-author append-only progress logs: merge, delta paging and the folded view. Pure (no Android,
// no I/O) and the Kotlin twin of the racemaster web app's js/progress-log.js — the two must agree
// record for record, so a change to either is a change to docs/progress-log.md first. The model,
// the wire shapes and the reasons are in that document; this file is the executable form of it on
// the phone.

/** One entry of an author's log. [set]/[clear] are facts about [bib]; [remove] hides the bib.
 *  Values in [set] are JSON strings, except `beaconNumber`/`beaconBatteryPercent`, which are
 *  numbers — kept as [JsonPrimitive] so what arrives is exactly what is re-sent to the next phone. */
@Serializable
data class ProgressRecord(
    val lineNumber: Long,
    val stamp: Long,
    val bib: Int,
    val set: Map<String, JsonPrimitive>? = null,
    val clear: List<String>? = null,
    val remove: Boolean? = null,
)

/** Records of one author, `(from, upTo]` — a receiver holding at least `from` of that author's log
 *  can apply it without a hole. Line numbers inside may skip (folded away records). */
@Serializable
data class ProgressPage(
    val author: String,
    val from: Long,
    val upTo: Long,
    val records: List<ProgressRecord>,
)

/** Every author's log, each ascending by lineNumber and already folded. */
typealias ProgressLogs = Map<String, List<ProgressRecord>>

/** `{author: highest line held}`. */
typealias ProgressVector = Map<String, Long>

const val PROGRESS_HEADER_BIB = 0

private val HEADER_FIELDS = setOf("raceName", "raceDate", "course", "timingMethod")
private val ENTRY_FIELDS = setOf(
    "name", "category", "startTime", "finishTime",
    "beaconNumber", "beaconClosedAt", "beaconBatteryPercent", "beaconCountedAt",
)
private val NUMERIC_FIELDS = setOf("beaconNumber", "beaconBatteryPercent")
private val CP_FIELD = Regex("^cp[1-9]\\d{0,2}$")
private val AUTHOR_ID = Regex("^[0-9a-f]{8}$")
private val VECTOR_PART = Regex("^([0-9a-f]+)\\.(\\d+)$")
private const val MAX_TEXT = 200

// ---- vectors ----------------------------------------------------------------------------------

fun vectorOf(logs: ProgressLogs): ProgressVector =
    logs.mapNotNull { (author, records) -> records.lastOrNull()?.lineNumber?.takeIf { it > 0 }?.let { author to it } }.toMap()

/** `a1b2c3d4.17,e5f6a7b8.3`, authors in sorted order. */
fun encodeVector(vector: ProgressVector): String =
    vector.keys.sorted().joinToString(",") { "$it.${vector.getValue(it)}" }

/** Forgiving: a malformed part is skipped — a bad cursor only means "send me more than I needed". */
fun parseVector(text: String?): ProgressVector {
    val out = LinkedHashMap<String, Long>()
    for (part in text.orEmpty().split(',')) {
        val m = VECTOR_PART.matchEntire(part.trim()) ?: continue
        out[m.groupValues[1]] = m.groupValues[2].toLongOrNull() ?: continue
    }
    return out
}

// ---- folding ----------------------------------------------------------------------------------

private fun factKeys(r: ProgressRecord): List<String> = r.set.orEmpty().keys.toList() + r.clear.orEmpty()

/** Drops every record whose facts are ALL superseded by a later record of the same author (the same
 *  field set again, or the bib removed afterwards). Safe because stamps only rise within one author.
 *  The highest line is never dropped, so the cursor survives folding. */
fun foldRecords(records: List<ProgressRecord>): List<ProgressRecord> {
    val seen = HashSet<String>()
    val removedBibs = HashSet<Int>()
    val kept = ArrayList<ProgressRecord>()
    for (i in records.indices.reversed()) {
        val r = records[i]
        var useful = false
        if (r.remove == true) {
            if (seen.add("${r.bib}:*")) useful = true
            removedBibs.add(r.bib)
        } else if (r.bib !in removedBibs) {
            for (f in factKeys(r)) if (seen.add("${r.bib}:$f")) useful = true
        }
        if (useful) kept.add(r)
    }
    kept.reverse()
    return kept
}

// ---- merged facts and the folded view ---------------------------------------------------------

private class Stamped(val stamp: Long, val author: String)

private fun compareFacts(aStamp: Long, aAuthor: String, bStamp: Long, bAuthor: String): Int =
    if (aStamp != bStamp) aStamp.compareTo(bStamp) else aAuthor.compareTo(bAuthor)

private class Fact(val value: JsonPrimitive?, val stamp: Long, val author: String)

/** Every winning fact across all authors: bib -> field -> value. Cleared and hidden (removed) facts
 *  are absent. Per (bib, field) the highest (stamp, author) wins; a `remove` hides every lower fact
 *  of its bib. */
fun effectiveFacts(logs: ProgressLogs): Map<Int, Map<String, JsonPrimitive>> {
    val removal = HashMap<Int, Stamped>()
    for ((author, records) in logs) {
        for (r in records) {
            if (r.remove != true) continue
            val held = removal[r.bib]
            if (held == null || compareFacts(r.stamp, author, held.stamp, held.author) > 0) removal[r.bib] = Stamped(r.stamp, author)
        }
    }
    val best = HashMap<Int, HashMap<String, Fact>>()
    for ((author, records) in logs) {
        for (r in records) {
            if (r.remove == true) continue
            val gate = removal[r.bib]
            fun offer(field: String, value: JsonPrimitive?) {
                if (gate != null && compareFacts(r.stamp, author, gate.stamp, gate.author) <= 0) return
                val fields = best.getOrPut(r.bib) { HashMap() }
                val held = fields[field]
                if (held == null || compareFacts(r.stamp, author, held.stamp, held.author) > 0) fields[field] = Fact(value, r.stamp, author)
            }
            for ((f, v) in r.set.orEmpty()) offer(f, v)
            for (f in r.clear.orEmpty()) offer(f, null)
        }
    }
    val out = HashMap<Int, Map<String, JsonPrimitive>>()
    for ((bib, fields) in best) {
        val visible = HashMap<String, JsonPrimitive>()
        for ((f, fact) in fields) fact.value?.let { visible[f] = it }
        if (visible.isNotEmpty()) out[bib] = visible
    }
    return out
}

/** What the rest of the app reads: the race header plus one [ProgressEntry] per registered runner. */
data class FoldedProgress(
    val raceName: String,
    val raceDate: String,
    val course: String,
    val timingMethod: String,
    /** ISO time of the newest fact; blank when there is none. */
    val generatedAt: String,
    val entries: List<ProgressEntry>,
)

private fun JsonPrimitive.text(): String = content
private fun JsonPrimitive.int(): Int? = doubleOrNull?.toInt()

fun foldView(logs: ProgressLogs): FoldedProgress {
    val facts = effectiveFacts(logs)
    val header = facts[PROGRESS_HEADER_BIB].orEmpty()
    val entries = facts.filterKeys { it != PROGRESS_HEADER_BIB }.map { (bib, fields) ->
        val cpTimes = LinkedHashMap<String, String>()
        for ((f, v) in fields) if (f.length > 2 && f.startsWith("cp") && f.substring(2).all { it.isDigit() }) cpTimes[f.substring(2)] = v.text()
        ProgressEntry(
            bibNumber = bib,
            name = fields["name"]?.text().orEmpty(),
            category = fields["category"]?.text().orEmpty(),
            startTime = fields["startTime"]?.text().orEmpty(),
            finishTime = fields["finishTime"]?.text().orEmpty(),
            cpTimes = cpTimes,
            beaconNumber = fields["beaconNumber"]?.int(),
            beaconClosedAt = fields["beaconClosedAt"]?.text(),
            beaconBatteryPercent = fields["beaconBatteryPercent"]?.int(),
            beaconCountedAt = fields["beaconCountedAt"]?.text(),
        )
    }.sortedBy { it.bibNumber }
    val newest = logs.values.maxOfOrNull { records -> records.maxOfOrNull { it.stamp } ?: 0L } ?: 0L
    return FoldedProgress(
        raceName = header["raceName"]?.text().orEmpty(),
        raceDate = header["raceDate"]?.text().orEmpty(),
        course = header["course"]?.text().orEmpty(),
        timingMethod = header["timingMethod"]?.text().orEmpty(),
        generatedAt = if (newest > 0) Instant.ofEpochMilli(newest).toString() else "",
        entries = entries,
    )
}

// ---- pages ------------------------------------------------------------------------------------

/** [pages] to send a receiver reporting a vector; [more] says records remain beyond them. */
data class PageSet(val pages: List<ProgressPage>, val more: Boolean)

/** Where a receiver that reported [vector] stands once it has applied [pages]: each author moves up to
 *  the page's `upTo`, never back. Used to move a remembered peer vector along after a hand-off, so the
 *  next sender is not told the peer still lacks what was just written to it. */
fun advancedBy(vector: ProgressVector, pages: List<ProgressPage>): ProgressVector {
    val next = vector.toMutableMap()
    for (page in pages) next[page.author] = maxOf(next[page.author] ?: 0L, page.upTo)
    return next
}

/** [pages] without those a receiver reporting [vector] already holds: a page that ends at or before its
 *  author's cursor adds nothing. A page that straddles the cursor stays whole (the receiver keeps the
 *  records it lacks). Used before relaying held progress, which was queued from a vector that may have
 *  been out of date (the web app sent everything because this Mule had just restarted and remembered
 *  nothing of the peer). */
fun pagesNotYetHeld(pages: List<ProgressPage>, vector: ProgressVector): List<ProgressPage> =
    pages.filter { it.upTo > (vector[it.author] ?: 0L) }

/** How many records a receiver reporting [vector] still lacks: what [pageSince] would send in total,
 *  for a "sent N of M" line. */
fun recordsAfter(logs: ProgressLogs, vector: ProgressVector): Int =
    logs.entries.sumOf { (author, records) ->
        val from = vector[author] ?: 0L
        records.count { it.lineNumber > from }
    }

/** What to send a receiver that reports [vector]: pages in author order, whole records only, at
 *  most [maxRecords] in total. */
fun pageSince(logs: ProgressLogs, vector: ProgressVector, maxRecords: Int): PageSet {
    val pages = ArrayList<ProgressPage>()
    var room = maxRecords
    var more = false
    for (author in logs.keys.sorted()) {
        val from = vector[author] ?: 0L
        val pending = logs.getValue(author).filter { it.lineNumber > from }
        if (pending.isEmpty()) continue
        if (room <= 0) { more = true; continue }
        val taken = pending.take(room)
        room -= taken.size
        if (taken.size < pending.size) more = true
        pages.add(ProgressPage(author, from, taken.last().lineNumber, taken))
    }
    return PageSet(pages, more)
}

/** Splits an envelope's pages into envelopes of at most [maxRecords] records each, every one
 *  carrying the same adoption/target fields — a relay holds whole logs but a Bluetooth write
 *  carries one small page at a time. An envelope with no pages (the adoption signal alone) is
 *  returned as it is. */
fun chunkEnvelope(payload: ProgressPayload, maxRecords: Int): List<ProgressPayload> {
    if (payload.pages.isEmpty()) return listOf(payload)
    val out = ArrayList<ProgressPayload>()
    var current = ArrayList<ProgressPage>()
    var room = maxRecords
    for (page in payload.pages) {
        var start = 0
        while (start < page.records.size) {
            val take = page.records.subList(start, minOf(page.records.size, start + room))
            val from = if (start == 0) page.from else page.records[start - 1].lineNumber
            current.add(ProgressPage(page.author, from, take.last().lineNumber, take.toList()))
            start += take.size
            room -= take.size
            if (room == 0) {
                out.add(payload.copy(pages = current, more = true))
                current = ArrayList()
                room = maxRecords
            }
        }
    }
    if (current.isNotEmpty()) out.add(payload.copy(pages = current, more = false))
    if (out.isNotEmpty()) out[out.lastIndex] = out.last().copy(more = false)
    return out
}

/** Merges two page lists for the same receiver, per author. Pages that touch or overlap are united
 *  (folded, `from` the lower, `upTo` the higher); pages that would leave a hole between them keep
 *  only the one reaching further — the other could not be applied after it anyway. */
fun mergePages(existing: List<ProgressPage>, incoming: List<ProgressPage>): List<ProgressPage> {
    val byAuthor = LinkedHashMap<String, ProgressPage>()
    for (page in existing) byAuthor[page.author] = page
    for (page in incoming) {
        val held = byAuthor[page.author]
        byAuthor[page.author] = when {
            held == null -> page
            page.from <= held.upTo && held.from <= page.upTo -> {
                val byLine = java.util.TreeMap<Long, ProgressRecord>()
                for (r in held.records) byLine[r.lineNumber] = r
                for (r in page.records) byLine[r.lineNumber] = r
                val united = foldRecords(byLine.values.toList())
                ProgressPage(page.author, minOf(held.from, page.from), united.last().lineNumber, united)
            }
            page.upTo > held.upTo -> page
            else -> held
        }
    }
    return byAuthor.values.toList()
}

// ---- validation -------------------------------------------------------------------------------

private fun validField(bib: Int, field: String): Boolean =
    if (bib == PROGRESS_HEADER_BIB) field in HEADER_FIELDS else field in ENTRY_FIELDS || CP_FIELD.matches(field)

private fun validValue(field: String, value: JsonPrimitive): Boolean =
    if (field in NUMERIC_FIELDS) !value.isString && value.doubleOrNull?.isFinite() == true
    else value.isString && value.content.isNotEmpty() && value.content.length <= MAX_TEXT

private fun validRecord(r: ProgressRecord, from: Long): Boolean {
    if (r.lineNumber <= from || r.stamp <= 0 || r.bib < 0) return false
    if (r.remove == true) return r.bib != PROGRESS_HEADER_BIB && r.set == null && r.clear == null
    val sets = r.set.orEmpty()
    val clears = r.clear.orEmpty()
    if (sets.isEmpty() && clears.isEmpty()) return false
    return sets.all { (f, v) -> validField(r.bib, f) && validValue(f, v) } && clears.all { validField(r.bib, it) }
}

/** The clean copy of a page from outside (the network, a phone), or null if any part of it is wrong.
 *  All-or-nothing on purpose: dropping one bad record from the middle would let the cursor move
 *  past it and the hole would never be filled. */
fun sanitisePage(page: ProgressPage): ProgressPage? {
    if (!AUTHOR_ID.matches(page.author) || page.from < 0 || page.records.isEmpty()) return null
    var previous = page.from
    val records = ArrayList<ProgressRecord>(page.records.size)
    for (r in page.records) {
        if (!validRecord(r, page.from) || r.lineNumber <= previous) return null
        previous = r.lineNumber
        records.add(
            ProgressRecord(
                lineNumber = r.lineNumber, stamp = r.stamp, bib = r.bib,
                set = r.set?.takeIf { it.isNotEmpty() && r.remove != true },
                clear = r.clear?.takeIf { it.isNotEmpty() && r.remove != true },
                remove = if (r.remove == true) true else null,
            ),
        )
    }
    if (page.upTo != previous) return null
    return ProgressPage(page.author, page.from, page.upTo, records)
}

/** The logs after applying [pages], and what happened. [changedAuthors] are the ones whose stored
 *  log actually grew. */
data class ApplyOutcome(val logs: ProgressLogs, val applied: Int, val rejected: Int, val changedAuthors: Set<String>)

/** Applies pages from a sender. A page that fails validation, or whose `from` is beyond what we hold
 *  for that author (it would leave a hole), is rejected — our unchanged cursor makes the sender start
 *  again from there. Idempotent: records at or below the cursor are skipped. */
fun applyPages(logs: ProgressLogs, pages: List<ProgressPage>): ApplyOutcome {
    val next = LinkedHashMap(logs)
    var applied = 0
    var rejected = 0
    val changed = HashSet<String>()
    for (raw in pages) {
        val page = sanitisePage(raw)
        if (page == null) { rejected++; continue }
        val held = next[page.author].orEmpty()
        val cursor = held.lastOrNull()?.lineNumber ?: 0L
        if (page.from > cursor) { rejected++; continue }
        val fresh = page.records.filter { it.lineNumber > cursor }
        if (fresh.isEmpty()) continue
        next[page.author] = foldRecords(held + fresh)
        applied += fresh.size
        changed.add(page.author)
    }
    return ApplyOutcome(next, applied, rejected, changed)
}
