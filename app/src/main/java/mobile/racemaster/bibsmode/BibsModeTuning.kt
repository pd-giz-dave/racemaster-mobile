package mobile.racemaster.bibsmode

internal object BibsModeTuning {
    // How long after a beacon's last advertisement it still counts as "here" at the Start line. Close Mode needs 20 s because
    // it shares a duty-cycled scan; the Start screen asks for full-duty scanning while beacon timing is on, so gaps are short
    // and a runner who has really walked off should drop out of the list and stop satisfying the check fairly soon.
    const val START_BEACON_STALE_AFTER_MILLIS = 15_000L
}
