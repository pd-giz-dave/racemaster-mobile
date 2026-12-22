package mobile.racemaster.progress

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface TargetedProgressDao {
    // REPLACE on the unique targetDeviceId index (not just the primary key) — a fresher delta
    // for a target already being held simply supersedes the old row, see the entity's own doc.
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TargetedProgressEntity)

    @Query("SELECT * FROM targeted_progress WHERE targetDeviceId = :targetDeviceId")
    suspend fun getByTarget(targetDeviceId: String): TargetedProgressEntity?

    @Query("DELETE FROM targeted_progress WHERE targetDeviceId = :targetDeviceId")
    suspend fun deleteByTarget(targetDeviceId: String)

    // Legacy: rows cached for the `<author>~via~<holder>` pseudo-devices an earlier build created; nothing ever collects them.
    @Query("DELETE FROM targeted_progress WHERE targetDeviceId LIKE '%~via~%'")
    suspend fun deleteViaTargets()
}
