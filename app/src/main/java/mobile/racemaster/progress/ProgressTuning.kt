package mobile.racemaster.progress

/** Tuning for how progress logs are paged between devices; see docs/progress-log.md. The web app's
 *  js/progress-delivery.js has the matching numbers for its own deliveries. */
internal object ProgressTuning {
    // Records in one page written to a phone over Bluetooth. A record is ~150 bytes, so a page is ~3 KB:
    // about 8 writes of MAX_SAFE_CHUNK_SIZE_BYTES, and the most a dropped link can cost. Matches the
    // web app's BLE_PAGE_RECORDS.
    const val BLE_PAGE_RECORDS = 20

    // Pages one visit to a peer sends (25 x 20 = 500 records, ~75 KB). Every page is acknowledged by
    // its own write response and the next starts from the vector the peer reported, so a dropped link
    // costs the page in flight and the next visit carries on; this only bounds how long one connection
    // is held. Nothing is lost beyond it - the rest follows on the next visit.
    const val MAX_PAGES_PER_VISIT = 25

    // Authors reported in DeviceInfo.progressVector. DeviceInfo must fit one read (MTU - 1 = 516 bytes,
    // see BleTuning.REQUESTED_MTU) and the worst case DeviceInfo (64-char names, every number at its
    // maximum) leaves room for three authors at the longest possible line numbers; MulePullClientTest
    // checks it. A race has one author per web-app instance that ever wrote its log (a second only after
    // a browser's storage was wiped), so three is plenty. Authors are reported in sorted order and the
    // rest left out, which is the order a sender pages them in: an unreported author is the LAST one
    // sent, so it can never hold up the authors reported before it. Left alone it WOULD be re-sent in
    // full on every visit (the sender sees the peer as holding none of it, and its assumed vector
    // advances page by page up to MAX_PAGES_PER_VISIT - seen on real phones with four authors), so a
    // sender remembers what each peer holds and trusts that for authors a capped report leaves out
    // (see peerVectorFrom).
    const val MAX_REPORTED_AUTHORS = 3

    // Rounds of "fetch a page, apply it, ask again" when pulling a race's progress from the server or
    // for an adoption: 40 x the server's 150-record page = 6000 records, well over a 200-runner,
    // 10-checkpoint race (~2500 after folding). Bounds a misbehaving server, not a real race.
    const val SERVER_FETCH_MAX_ROUNDS = 40
}
