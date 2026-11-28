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

  @Query("SELECT * FROM jobs WHERE id = :jobId")
  suspend fun job(jobId: String): JobEntity?

  @Query("SELECT * FROM walkthroughs WHERE job_id = :jobId ORDER BY started_at")
  suspend fun walkthroughsForJob(jobId: String): List<WalkthroughEntity>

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
    /** Photos taken for this capture by the automatic blur retry (1 = first shot was kept). */
    @ColumnInfo(name = "capture_attempts", defaultValue = "1") val captureAttempts: Int = 1,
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

/**
 * Offline upload queue. One row per thing the back office needs: the job (session, journal,
 * device info), each capture, and a final "finalize". Rows are created in the same moment the
 * local data is saved, retried with backoff until the server acknowledges them, and never
 * deleted, so the screen can always show what has and hasn't reached the back office.
 */
@Entity(tableName = "outbox", indices = [Index("job_id"), Index("state")])
data class OutboxEntity(
    /** "job:<id>", "capture:<id>", "finalize:<id>": natural keys, so enqueueing twice is harmless. */
    @PrimaryKey val id: String,
    val kind: String,
    @ColumnInfo(name = "ref_id") val refId: String,
    @ColumnInfo(name = "job_id") val jobId: String,
    /** PENDING, DONE, FAILED (permanent: the server rejected it; needs a human). */
    val state: String,
    val attempts: Int = 0,
    @ColumnInfo(name = "next_attempt_at") val nextAttemptAt: Long = 0,
    @ColumnInfo(name = "last_error") val lastError: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "done_at") val doneAt: Long? = null,
    /** Upload wall time for the stretch-goal latency numbers. */
    @ColumnInfo(name = "upload_ms") val uploadMs: Long? = null,
    @ColumnInfo(name = "bytes") val bytes: Long? = null,
)

data class SyncCounts(
    val pending: Int,
    val done: Int,
    val failed: Int,
)

@Dao
interface OutboxDao {
  @Insert(onConflict = androidx.room.OnConflictStrategy.IGNORE)
  suspend fun enqueue(item: OutboxEntity)

  /** Re-open a job item so updated journal/session data is sent again (server upserts). */
  @Query("UPDATE outbox SET state = 'PENDING', next_attempt_at = 0 WHERE id = :id AND state != 'PENDING'")
  suspend fun reopen(id: String)

  @Query("SELECT * FROM outbox WHERE state = 'PENDING' AND next_attempt_at <= :now ORDER BY CASE kind WHEN 'JOB' THEN 0 WHEN 'CAPTURE' THEN 1 ELSE 2 END, created_at LIMIT :limit")
  suspend fun due(now: Long, limit: Int): List<OutboxEntity>

  @Query("SELECT MIN(next_attempt_at) FROM outbox WHERE state = 'PENDING'")
  suspend fun nextDueAt(): Long?

  @Query("SELECT COUNT(*) FROM outbox WHERE job_id = :jobId AND kind = 'CAPTURE' AND state = 'PENDING'")
  suspend fun pendingCaptures(jobId: String): Int

  @Query("UPDATE outbox SET state = 'DONE', done_at = :at, last_error = NULL, attempts = attempts + 1, upload_ms = :uploadMs, bytes = :bytes WHERE id = :id")
  suspend fun markDone(id: String, at: Long, uploadMs: Long?, bytes: Long?)

  @Query("UPDATE outbox SET attempts = attempts + 1, next_attempt_at = :nextAt, last_error = :error WHERE id = :id")
  suspend fun markRetry(id: String, nextAt: Long, error: String)

  @Query("UPDATE outbox SET state = 'FAILED', attempts = attempts + 1, last_error = :error WHERE id = :id")
  suspend fun markFailed(id: String, error: String)

  @Query("SELECT SUM(state = 'PENDING') AS pending, SUM(state = 'DONE') AS done, SUM(state = 'FAILED') AS failed FROM outbox")
  fun counts(): Flow<SyncCounts?>

  @Query("SELECT * FROM outbox WHERE job_id = :jobId")
  fun forJob(jobId: String): Flow<List<OutboxEntity>>

  @Query("SELECT * FROM outbox ORDER BY created_at DESC LIMIT :limit")
  fun recent(limit: Int): Flow<List<OutboxEntity>>
}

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

  @Query("SELECT * FROM captures WHERE id = :id")
  suspend fun byId(id: String): CaptureEntity?

  @Query("SELECT * FROM captures WHERE job_id = :jobId ORDER BY captured_at")
  suspend fun forJob(jobId: String): List<CaptureEntity>

  @Query("SELECT * FROM captures ORDER BY captured_at DESC LIMIT :limit")
  fun recent(limit: Int): Flow<List<CaptureEntity>>

  @Query("SELECT * FROM voice_events ORDER BY at DESC LIMIT :limit")
  fun recentVoiceEvents(limit: Int): Flow<List<VoiceEventEntity>>
}

@Database(
    entities = [
      JobEntity::class,
      WalkthroughEntity::class,
      SessionEventEntity::class,
      CaptureEntity::class,
      VoiceEventEntity::class,
      OutboxEntity::class,
    ],
    version = 3,
    exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3)],
)
abstract class FieldCaptureDatabase : RoomDatabase() {
  abstract fun sessionDao(): SessionDao

  abstract fun captureDao(): CaptureDao

  abstract fun outboxDao(): OutboxDao

  companion object {
    fun create(context: Context): FieldCaptureDatabase =
        Room.databaseBuilder(context, FieldCaptureDatabase::class.java, "fieldcapture.db").build()

    fun inMemory(context: Context): FieldCaptureDatabase =
        Room.inMemoryDatabaseBuilder(context, FieldCaptureDatabase::class.java).build()
  }
}
