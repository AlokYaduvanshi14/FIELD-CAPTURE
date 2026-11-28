package com.fieldcapture.app.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/** A property visit. The job record (later phase) is built per job. */
@Entity(tableName = "jobs")
data class JobEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    val title: String,
)

/**
 * One walk-through (the job record's "session"). Persisted on every phase change so a killed
 * process can find unfinished walk-throughs on the next launch.
 */
@Entity(
    tableName = "walkthroughs",
    foreignKeys = [ForeignKey(entity = JobEntity::class, parentColumns = ["id"], childColumns = ["job_id"])],
    indices = [Index("job_id")],
)
data class WalkthroughEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "job_id") val jobId: String,
    @ColumnInfo(name = "started_at") val startedAt: Long,
    @ColumnInfo(name = "ended_at") val endedAt: Long?,
    /** WalkPhase name. Anything but STOPPED means unfinished. */
    val phase: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

/** Append-only session journal: pauses, drops, reconnects. Never updated or deleted. */
@Entity(
    tableName = "session_events",
    foreignKeys = [ForeignKey(entity = WalkthroughEntity::class, parentColumns = ["id"], childColumns = ["walkthrough_id"])],
    indices = [Index("walkthrough_id")],
)
data class SessionEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "walkthrough_id") val walkthroughId: String,
    val at: Long,
    val type: String,
    val detail: String?,
)

data class WalkthroughSummary(
    val id: String,
    @ColumnInfo(name = "job_id") val jobId: String,
    val title: String,
    @ColumnInfo(name = "started_at") val startedAt: Long,
    @ColumnInfo(name = "ended_at") val endedAt: Long?,
    val phase: String,
    @ColumnInfo(name = "disconnects") val disconnects: Int,
)

@Dao
interface SessionDao {
  @Insert suspend fun insertJob(job: JobEntity)

  @Insert suspend fun insertWalkthrough(walkthrough: WalkthroughEntity)

  @Transaction
  suspend fun createJobWithWalkthrough(job: JobEntity, walkthrough: WalkthroughEntity) {
    insertJob(job)
    insertWalkthrough(walkthrough)
  }

  @Query("UPDATE walkthroughs SET phase = :phase, updated_at = :at, ended_at = :endedAt WHERE id = :id")
  suspend fun updatePhase(id: String, phase: String, at: Long, endedAt: Long?)

  @Insert suspend fun insertEvent(event: SessionEventEntity)

  @Query("SELECT * FROM walkthroughs WHERE phase != 'STOPPED' ORDER BY started_at DESC LIMIT 1")
  suspend fun latestUnfinished(): WalkthroughEntity?

  @Query("SELECT * FROM session_events WHERE walkthrough_id = :walkthroughId ORDER BY id")
  suspend fun events(walkthroughId: String): List<SessionEventEntity>

  @Query("SELECT * FROM session_events WHERE walkthrough_id = :walkthroughId ORDER BY id DESC LIMIT :limit")
  fun recentEvents(walkthroughId: String, limit: Int): Flow<List<SessionEventEntity>>

  @Query(
      """
      SELECT w.id, w.job_id, j.title, w.started_at, w.ended_at, w.phase,
        (SELECT COUNT(*) FROM session_events e WHERE e.walkthrough_id = w.id AND e.type = 'DEVICE_LOST') AS disconnects
      FROM walkthroughs w JOIN jobs j ON j.id = w.job_id
      ORDER BY w.started_at DESC LIMIT :limit
      """
  )
  fun recentWalkthroughs(limit: Int): Flow<List<WalkthroughSummary>>
}

@Database(
    entities = [JobEntity::class, WalkthroughEntity::class, SessionEventEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class FieldCaptureDatabase : RoomDatabase() {
  abstract fun sessionDao(): SessionDao

  companion object {
    fun create(context: Context): FieldCaptureDatabase =
        Room.databaseBuilder(context, FieldCaptureDatabase::class.java, "fieldcapture.db").build()

    fun inMemory(context: Context): FieldCaptureDatabase =
        Room.inMemoryDatabaseBuilder(context, FieldCaptureDatabase::class.java).build()
  }
}
