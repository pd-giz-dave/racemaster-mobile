# progress

A race's "progress": who is expected (bib, name, category), their start, checkpoint and finish times, and
which beacon is paired to whom, plus the race header (name, date, course, timing method). It is how a
phone learns who is expected, so it doubles as the bib and course allocation as well as live progress.

It is stored as **per-author append-only logs** (one author per racemaster web-app instance), so it can
travel in small pages that resume after a dropped link and be produced with the server off-line. The
model, the merge rules and the wire shapes are in `docs/progress-log.md`; the phone only stores, folds,
reports its cursor and pages the logs on. A mule can also hold pages addressed to one specific device
to relay on, or to tell that device to adopt the race.

## Structure

| File | Role |
|---|---|
| `ProgressLog.kt` | The pure rules: wire types (`ProgressRecord`, `ProgressPage`), vectors, folding, merge, `foldView`, paging, validation, applying pages. Twin of the web app's `js/progress-log.js`. |
| `ProgressRepository.kt` | Applies pages from any transport, keeps the active race's logs in memory (`current`), the folded view in Room, and the relay inbox. |
| `ProgressLogEntity.kt` | One author's log for one local race (the source of truth). |
| `ProgressEntity.kt`, `ProgressDao.kt` | The readable view per local race (header + one entry per runner), and the DAO for both tables. |
| `TargetedProgressEntity.kt`, `TargetedProgressDao.kt` | Pages held for relay to one target device. |
| `ProgressTuning.kt` | Page size, pages per visit, authors reported, server fetch rounds. |

## Connections

Uses `race`, `mule` (wire envelope and `DeviceInfo`), `serversync`. Used by `mule` (receive, report the
cursor, page out, relay), `localserver`, `entrylog`, `bibsmode`, `countmode`, `closemode`, `racehistory`.

Tests: `ProgressLogTest` (including a log produced by the web app itself), `ProgressRepositoryTest`.
