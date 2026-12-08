package mobile.racemaster.entrylog








// Which family of history a HistoryLineEntity row belongs to — stamped once at insert by
// whichever thin repository writes it (TimeModeRepository always writes TIME, BibsModeRepository
// always writes BIBS). Needed as a separate column rather than deriving it from `action` alone
// because HistoryAction.UNDO (and START/STOP/RESET) are deliberately shared values across every
// family — a query scoped to "just this mode's rows" (including its own UNDO markers, excluding
// every other family's) must filter on `mode`, not `action`. CP used to be a 3rd value here,
// structured just like BIBS (its own current-segment/undo-stack/counters) — removed (TODO.md:
// "A rationalisation") once Bibs became location-aware and could record everything CP did
// itself.
enum class HistoryMode { TIME, BIBS, COUNT, CLOSE }

// Used only by Race History's own MODE_START boundary-marker row (see HistoryAction.MODE_START's
// own doc) to name which mode started, in place of a split number it never had.
fun HistoryMode.displayName(): String = when (this) {
    HistoryMode.TIME -> "Time"
    HistoryMode.BIBS -> "Bibs"
    HistoryMode.COUNT -> "Count"
    HistoryMode.CLOSE -> "Close"
}

// Every history line is now shown in one rationalized column format regardless of mode — a
// line no longer needs a mode-prefixed label (the old "B003"/"T012") to identify it, since
// which of a row's bib/time columns is populated already says which mode it belongs to. In
// its place: a fixed-width, zero-padded "L"/"S" column pair (permanent line number, and the
// line's own per-segment split number) so a list of lines lines up for scanning, plus a
// plain, unpadded "L"/"S" form for inline prose that points at another line ("dup of S1",
// "Undo L5", "Edited from L5") — a zero-padded reference would read oddly mid-sentence.

/** Column form — always 3+ digits, overflowing rather than truncating past 999 (e.g. "L1000"). */
fun formatLineColumn(lineNumber: Long): String = "L${lineNumber.toString().padStart(3, '0')}"

/** A collapsed run's own line-number column — see HistoryLineRow's own doc on collapsing
 *  consecutive Ping rows. */
fun formatLineRange(fromLineNumber: Long, toLineNumber: Long): String =
    "${formatLineColumn(fromLineNumber)} - ${formatLineColumn(toLineNumber)}"

/** Column form — always 3+ digits, overflowing rather than truncating past 999 (e.g. "S1000").
 *  Null (a RETIRE row, or a Stop/Reset marker — see HistoryLineEntity.splitNumber's own doc)
 *  shows as "S–", never a fake/reused number. */
fun formatSplitColumn(splitNumber: Int?): String = "S${splitNumber?.toString()?.padStart(3, '0') ?: "–"}"

/** Inline-prose form — a plain, unpadded number ("L5", not "L005"). */
fun formatLineRef(lineNumber: Long): String = "L$lineNumber"

/** Inline-prose form — a plain, unpadded number ("S1", not "S001"). Null (a RETIRE row, or a
 *  Stop/Reset marker) shows as "S–", never a fake/reused number. */
fun formatSplitRef(splitNumber: Int?): String = "S${splitNumber ?: "–"}"
