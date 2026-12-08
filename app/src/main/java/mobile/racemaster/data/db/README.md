# data/db

The Room database. Kept in the `data.db` package on purpose: the exported schema directory
(`app/schemas/mobile.racemaster.data.db.RacemasterDatabase/`) is keyed by the class's full name.

## Structure

| File | Role |
|---|---|
| `RacemasterDatabase.kt` | The `@Database` (version 42) with all eight entities and DAOs, and the `ALL_MIGRATIONS` list. |
| `Converters.kt` | Type converters. |
| `SqliteLimits.kt` | The 999 bound-variable cap, so queries that expand an `IN (…)` list are batched below it. |

The entities and DAOs live with their features: `race`, `entrylog`, `mule`, `progress`, `peersync`.

## Migrations

A schema bump needs an explicit `Migration` added to `ALL_MIGRATIONS`. Debug builds fall back to
destructive migration; release builds fail loudly on a missing migration, and `MigrationCoverageTest`
checks that the current version has one.
