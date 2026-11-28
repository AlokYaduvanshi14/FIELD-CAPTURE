package com.fieldcapture.app.data

import android.content.Context
import androidx.room.AutoMigration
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

/**
 * One capture: a nameplate or damage photo, or a voice note. [id] is generated on the phone and
 * is the idempotency key for upload, so a capture retried ten times is still one capture.
 * The JPEG is written to app storage before this row is inserted; the row never points at a file
 * that might not exist.
 */
@Entity(
    tableName = "captures",
    foreignKeys = [ForeignKey(entity = WalkthroughEntity::class, parentColumns = ["id"], childColumns = ["walkthrough_id"])],
    indices = [Index("walkthrough_id")],
)
data class CaptureEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "walkthrough_id") val walkthroughId: String,
    @ColumnInfo(name = "job_id") val jobId: String,
    /** CaptureKind name: NAMEPLATE, DAMAGE, NOTE. */
    val type: String,
    @ColumnInfo(name = "captured_at") val capturedAt: Long,
    /** What the recognizer heard, verbatim. */
    val transcript: String?,
    @ColumnInfo(name = "asr_confidence") val asrConfidence: Float?,
    val room: String?,
    @ColumnInfo(name = "room_inferred") val roomInferred: Boolean,
    val surface: String?,
    @ColumnInfo(name = "note_text") val noteText: String?,
    @ColumnInfo(name = "image_path") val imagePath: String?,
    @ColumnInfo(name = "image_sha256") val imageSha256: String?,
    @ColumnInfo(name = "image_width") val imageWidth: Int?,
    @ColumnInfo(name = "image_height") val imageHeight: Int?,
    @ColumnInfo(name = "image_source") val imageSource: String?,
    // On-device quality check (filled in from Phase 5).
    @ColumnInfo(name = "blur_score") val blurScore: Double? = null,
    @ColumnInfo(name = "mean_luma") val meanLuma: Double? = null,
    @ColumnInfo(name = "dark_fraction") val darkFraction: Double? = null,
    @ColumnInfo(name = "glare_fraction") val glareFraction: Double? = null,
    @ColumnInfo(name = "quality_verdict") val qualityVerdict: String? = null,
    @ColumnInfo(name = "quality_reasons") val qualityReasons: String? = null,
    @ColumnInfo(name = "retake_count") val retakeCount: Int = 0,
    /** Set when a retake replaces this capture. Superseded captures are kept as evidence. */
    @ColumnInfo(name = "superseded_by") val supersededBy: String? = null,
    /** When the voice command arrived; with [capturedAt] gives command-to-saved latency. */
    @ColumnInfo(name = "command_at") val commandAt: Long?,
)

/**
 * Every recognised command (not every utterance: conversation that doesn't parse is counted, not
 * stored). Used to measure how often the recognizer gets commands right in real conditions.
 */
@Entity(tableName = "voice_events", indices = [Index("walkthrough_id")])
data class VoiceEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "walkthrough_id") val walkthroughId: String?,
    val at: Long,
    val transcript: String,
    /** Other recognizer hypotheses, newline-separated. */
    val alternatives: String,
    val confidence: Float?,
    /** Which alternative parsed (0 = top). */
    @ColumnInfo(name = "alternative_index") val alternativeIndex: Int,
    val command: String,
    /** What the app did: action name or the spoken refusal. */
    val outcome: String,
    val source: String,
)

@Dao
interface CaptureDao {
  @Insert suspend fun insert(capture: CaptureEntity)

  @Query("UPDATE captures SET superseded_by = :newId WHERE id = :oldId")
  suspend fun markSuperseded(oldId: String, newId: String)

  @Query("SELECT * FROM captures WHERE walkthrough_id = :walkthroughId ORDER BY captured_at DESC")
  fun forWalkthrough(walkthroughId: String): Flow<List<CaptureEntity>>

  @Query("SELECT * FROM captures WHERE walkthrough_id = :walkthroughId AND type != 'NOTE' AND superseded_by IS NULL ORDER BY captured_at DESC LIMIT 1")
  suspend fun lastPhoto(walkthroughId: String): CaptureEntity?

  @Query("SELECT room FROM captures WHERE walkthrough_id = :walkthroughId AND room IS NOT NULL ORDER BY captured_at DESC LIMIT 1")
  suspend fun lastRoom(walkthroughId: String): String?

  @Insert suspend fun insertVoiceEvent(event: VoiceEventEntity)
}

@Database(
    entities = [
      JobEntity::class,
      WalkthroughEntity::class,
      SessionEventEntity::class,
      CaptureEntity::class,
      VoiceEventEntity::class,
    ],
    version = 2,
    exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2)],
)
abstract class FieldCaptureDatabase : RoomDatabase() {
  abstract fun sessionDao(): SessionDao

  abstract fun captureDao(): CaptureDao

  companion object {
    fun create(context: Context): FieldCaptureDatabase =
        Room.databaseBuilder(context, FieldCaptureDatabase::class.java, "fieldcapture.db").build()

    fun inMemory(context: Context): FieldCaptureDatabase =
        Room.inMemoryDatabaseBuilder(context, FieldCaptureDatabase::class.java).build()
  }
}
