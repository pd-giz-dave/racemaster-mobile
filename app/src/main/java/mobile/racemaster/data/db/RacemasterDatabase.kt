package mobile.racemaster.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import mobile.racemaster.data.db.dao.HistoryLineDao
import mobile.racemaster.data.db.dao.KnownDeviceDao
import mobile.racemaster.data.db.dao.LineSyncDao
import mobile.racemaster.data.db.dao.PeerSeenRecordDao
import mobile.racemaster.data.db.dao.ProgressDao
import mobile.racemaster.data.db.dao.PulledRecordDao
import mobile.racemaster.data.db.dao.RaceDao
import mobile.racemaster.data.db.dao.TargetedProgressDao
import mobile.racemaster.data.db.entity.HistoryLineEntity
import mobile.racemaster.data.db.entity.KnownDeviceEntity
import mobile.racemaster.data.db.entity.LineSyncEntity
import mobile.racemaster.data.db.entity.PeerSeenRecordEntity
import mobile.racemaster.data.db.entity.ProgressEntity
import mobile.racemaster.data.db.entity.PulledRecordEntity
import mobile.racemaster.data.db.entity.RaceEntity
import mobile.racemaster.data.db.entity.TargetedProgressEntity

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
