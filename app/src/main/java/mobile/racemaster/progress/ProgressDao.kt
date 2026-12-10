package mobile.racemaster.progress

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ProgressDao {
    // REPLACE, not IGNORE — the view is rebuilt from the logs on every change, so the newest build
    // always supersedes whatever this device held for that raceId.
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ProgressEntity)

    @Query("SELECT * FROM progress WHERE raceId = :raceId")
    suspend fun getByRaceId(raceId: Long): ProgressEntity?

    // Reactive counterpart to getByRaceId — backs ProgressRepository.observeIssuedBeacons, which
    // Count/Close Mode need so a progress.json pull landing after the screen opens isn't silently
    // missed (see that function's own doc).
    @Query("SELECT * FROM progress WHERE raceId = :raceId")
    fun observeByRaceId(raceId: Long): Flow<ProgressEntity?>

    // Ordered most-recently-stored-first, matching RaceDao.observeAll's own ordering for the
    // same list (Race History shows both, and a consistent newest-first order across every
    // section there is what makes the page read as one coherent list rather than three
    // independently-sorted ones).
    @Query("SELECT * FROM progress ORDER BY storedAtMillis DESC")
    fun observeAll(): Flow<List<ProgressEntity>>

    @Query("DELETE FROM progress WHERE raceId = :raceId")
    suspend fun deleteByRaceId(raceId: Long)

    // ---- the per-author logs behind the view (ProgressLogEntity) ----

    @Query("SELECT * FROM progress_log WHERE raceId = :raceId")
    suspend fun getLogs(raceId: Long): List<ProgressLogEntity>

    // REPLACE on (raceId, author): an author's log is rewritten whole each time it grows (it is
    // folded, so it stays about as small as the race's facts).
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLogs(entities: List<ProgressLogEntity>)

    @Query("DELETE FROM progress_log WHERE raceId = :raceId")
    suspend fun deleteLogs(raceId: Long)
}
