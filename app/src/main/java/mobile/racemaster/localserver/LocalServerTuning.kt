package mobile.racemaster.localserver

/** Tuning values for the phone's WiFi server. See docs/tuning-constants.md. */
object LocalServerTuning {
    /** Most records in one reply to a web-app history pull. An unbounded reply to a laptop on a weak
     *  dongle link is one long transfer: if the connection drops, TCP does not resume it and the whole
     *  reply is sent again, which is how a big backlog could fail every time. Real records average
     *  ~156 bytes, so 150 is ~23 KB. Safe with the web app as written: each reply is the lowest lines
     *  past `since`, the web app advances its own `since` to the highest line it actually received (not
     *  to the phone's last line), so a backlog drains page by page with nothing skipped. A reply with
     *  more waiting says so (LocalSyncPullResponse.more), and the web app pulls the next page at once
     *  instead of waiting for its 5 s poll. */
    const val HISTORY_PAGE_RECORDS = 150
}
