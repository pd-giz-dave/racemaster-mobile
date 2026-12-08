package mobile.racemaster.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import mobile.racemaster.entrylog.HistoryLineDao
import mobile.racemaster.entrylog.HistoryLineEntity
import mobile.racemaster.entrylog.LineSyncDao
import mobile.racemaster.entrylog.LineSyncEntity
import mobile.racemaster.mule.KnownDeviceDao
import mobile.racemaster.mule.KnownDeviceEntity
import mobile.racemaster.mule.PulledRecordDao
import mobile.racemaster.mule.PulledRecordEntity
import mobile.racemaster.peersync.PeerSeenRecordDao
import mobile.racemaster.peersync.PeerSeenRecordEntity
import mobile.racemaster.progress.ProgressDao
import mobile.racemaster.progress.ProgressEntity
import mobile.racemaster.progress.TargetedProgressDao
import mobile.racemaster.progress.TargetedProgressEntity
import mobile.racemaster.race.RaceDao
import mobile.racemaster.race.RaceEntity

@Database(
    entities = [
        RaceEntity::class,
        HistoryLineEntity::class,
        PulledRecordEntity::class,
        LineSyncEntity::class,
        KnownDeviceEntity::class,
        ProgressEntity::class,
        TargetedProgressEntity::class,
        PeerSeenRecordEntity::class,
    ],
    // Bumped to carry PeerSeenRecordEntity.syncedAtMillis (see its own doc) — unlike the last
    // several bumps, an explicit Migration (MIGRATION_41_42 below) is registered for this one
    // rather than leaning on AppContainer's fallbackToDestructiveMigration, since this version is
    // routinely reached by phones mid-field-test with hours of live race data already on them; a
    // plain ADD COLUMN costs nothing and avoids wiping it.
    version = 42,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class RacemasterDatabase : RoomDatabase() {
    abstract fun raceDao(): RaceDao
    abstract fun historyLineDao(): HistoryLineDao
    abstract fun pulledRecordDao(): PulledRecordDao
    abstract fun lineSyncDao(): LineSyncDao
    abstract fun knownDeviceDao(): KnownDeviceDao
    abstract fun progressDao(): ProgressDao
    abstract fun targetedProgressDao(): TargetedProgressDao
    abstract fun peerSeenRecordDao(): PeerSeenRecordDao
}

/** See [RacemasterDatabase]'s own version-bump doc. Registered in [mobile.racemaster.di.AppContainer]. */
val MIGRATION_41_42 = object : Migration(41, 42) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE peer_seen_records ADD COLUMN syncedAtMillis INTEGER")
    }
}

/** Every explicit Migration, in one list: [mobile.racemaster.di.AppContainer] registers all of them,
 *  and MigrationCoverageTest checks the latest exported schema version has one ending at it.
 *
 *  Release builds do NOT fall back to wiping the database when a migration is missing — they fail to
 *  open it, loudly, rather than silently erasing a race's records (debug builds still wipe, which
 *  is what makes a throwaway schema bump cheap on a test phone). So a version bump that is going
 *  to reach a release build needs its Migration added here first. */
val ALL_MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_41_42)
