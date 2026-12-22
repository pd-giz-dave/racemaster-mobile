# peersync

Fast same-mode peer sync: two phones recording the same mode for the same race (for example two Count
phones at the start pen) converge on shared state quickly while nearby. It is restricted to one
bidirectional pair at a time. Both phones must pick each other before syncing starts, and the pair
negotiates which one dials so there is a single BLE connection carrying both directions.

Deliberately its own engine, separate from `mule`'s: an earlier version built on Mule's scan machinery
interfered with it.

## Structure

| File | Role |
|---|---|
| `PeerSyncEngine.kt` | Discovery, pairing choice, the dialled exchange with a held partner link, and the pull loop. |
| `PeerPairing.kt` | The pairing decision on its own: recompute this phone's pick, and resolve the mutual-pick outcome. |
| `PeerSyncRepository.kt` | Merges a peer's records into this phone's cache. |
| `PeerRecordExchange.kt` | The one definition of what two paired phones send each other (`outbound`: own new rows, rows already sent whose sync state changed since the partner last heard, relayed third-party rows) and do with what arrives (`inbound`: merge for display, nothing more). Used by both ends of the link and by every mode. |
| `PeerCrowdCheck.kt` | `awaitCrowdCheck`: what a phone starting a mode learns about the phones already there (proceed, excluded, too crowded). Used by Count and Bibs Mode. |
| `PeerGroupDetector.kt` | "Is a same-race, same-mode, same-station peer nearby right now?" |
| `PeerSeenRecordEntity.kt` / `PeerSeenRecordDao.kt` | Cached rows seen from peers, per origin device. A row keeps the `refLineNumber` of the row it edits or undoes. |
| `PeerRowFold.kt` | `foldPeerRows`: folds each origin's rows the way local history is folded (edits replace, undos hide, only the current location), so a peer's retag or re-stamped start is one entry. |
| `PeerSyncTuning.kt` | Link reuse window, presence timeout, pull cadence and jitter, collision backoff. |

## Connections

Uses `mule` (scan, GATT profile and pull client), `ble`, `entrylog`, `settings`, `platformstatus`.
Used by `countmode` and `bibsmode`.

Tests: `PeerGroupDetectorTest`, `PeerSyncRepositoryTest`, `PeerRowFoldTest`, `PeerCrowdCheckTest`, `PeerSyncEngineSelectionTest`.
