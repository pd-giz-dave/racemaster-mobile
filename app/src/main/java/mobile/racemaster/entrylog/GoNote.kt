package mobile.racemaster.entrylog

/** The entry a [HistoryAction.GO] row is about: the line [rootLineNumber] (the entry's first row, which its edit echoes all refer to)
 *  of the phone [originDeviceId]'s own history. Phone-qualified because a phone can press GO for a paired phone's staged start. */
data class GoTarget(val originDeviceId: String, val rootLineNumber: Long)

/** The `note` of a GO row naming [target]. */
fun goNote(target: GoTarget): String = "go origin=${target.originDeviceId} line=${target.rootLineNumber}"

private val GO_NOTE = Regex("""^go origin=(\S+) line=(\d+)$""")

/** The entry a GO row's [note] names, or null for anything that is not one. */
fun parseGoNote(note: String?): GoTarget? =
    note?.let { GO_NOTE.matchEntire(it) }?.let { GoTarget(it.groupValues[1], it.groupValues[2].toLong()) }

/** Where a start at the Start location stands: recorded but its time not yet fixed ([STAGED]), or GO has been pressed for it
 *  ([GOED], by this phone or its pair). Shown on the row so the operator can see GO landed, on either phone. */
enum class GoState { STAGED, GOED }

/** What GO may re-stamp: a start, or one of the markers an operator picks to stage a mass start (Event). */
val GO_TARGET_ACTIONS = setOf(
    HistoryAction.START, HistoryAction.SENIORS, HistoryAction.JUNIORS, HistoryAction.MALE, HistoryAction.FEMALE,
)
