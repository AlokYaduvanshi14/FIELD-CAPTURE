package com.fieldcapture.app.sync

import com.fieldcapture.app.data.CaptureEntity
import com.fieldcapture.app.data.JobEntity
import com.fieldcapture.app.data.SessionEventEntity
import com.fieldcapture.app.data.WalkthroughEntity
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Wire format for the back office (backend/fieldcapture_backend/models.py: JobUpsert, CaptureMeta). */
@Serializable
data class DeviceInfoPayload(
    @SerialName("glasses_model") val glassesModel: String?,
    @SerialName("is_mock") val isMock: Boolean,
    @SerialName("dat_sdk_version") val datSdkVersion: String,
    @SerialName("phone_model") val phoneModel: String,
    @SerialName("os_version") val osVersion: String,
    @SerialName("app_version") val appVersion: String,
)

@Serializable
data class JournalEventPayload(val at: Long, val type: String, val detail: String? = null)

@Serializable
data class WalkthroughPayload(
    val id: String,
    @SerialName("started_at") val startedAt: Long,
    @SerialName("ended_at") val endedAt: Long?,
    val phase: String,
    val events: List<JournalEventPayload>,
)

@Serializable
data class JobPayload(
    @SerialName("job_id") val jobId: String,
    val title: String,
    @SerialName("created_at") val createdAt: Long,
    val device: DeviceInfoPayload,
    val walkthroughs: List<WalkthroughPayload>,
)

@Serializable
data class CaptureMetaPayload(
    val id: String,
    @SerialName("job_id") val jobId: String,
    @SerialName("walkthrough_id") val walkthroughId: String,
    val type: String,
    @SerialName("captured_at") val capturedAt: Long,
    @SerialName("command_at") val commandAt: Long?,
    val transcript: String?,
    @SerialName("asr_confidence") val asrConfidence: Float?,
    val room: String?,
    @SerialName("room_inferred") val roomInferred: Boolean,
    val surface: String?,
    @SerialName("note_text") val noteText: String?,
    @SerialName("image_sha256") val imageSha256: String?,
    @SerialName("image_width") val imageWidth: Int?,
    @SerialName("image_height") val imageHeight: Int?,
    @SerialName("image_source") val imageSource: String?,
    @SerialName("blur_score") val blurScore: Double?,
    @SerialName("mean_luma") val meanLuma: Double?,
    @SerialName("dark_fraction") val darkFraction: Double?,
    @SerialName("glare_fraction") val glareFraction: Double?,
    @SerialName("quality_verdict") val qualityVerdict: String?,
    @SerialName("quality_reasons") val qualityReasons: String?,
    @SerialName("retake_count") val retakeCount: Int,
    @SerialName("capture_attempts") val captureAttempts: Int,
    @SerialName("superseded_by") val supersededBy: String?,
)

fun CaptureEntity.toPayload() =
    CaptureMetaPayload(
        id, jobId, walkthroughId, type, capturedAt, commandAt, transcript, asrConfidence, room, roomInferred, surface,
        noteText, imageSha256, imageWidth, imageHeight, imageSource, blurScore, meanLuma, darkFraction, glareFraction,
        qualityVerdict, qualityReasons, retakeCount, captureAttempts, supersededBy,
    )

fun jobPayload(job: JobEntity, walkthroughs: List<Pair<WalkthroughEntity, List<SessionEventEntity>>>, device: DeviceInfoPayload) =
    JobPayload(
        jobId = job.id,
        title = job.title,
        createdAt = job.createdAt,
        device = device,
        walkthroughs =
            walkthroughs.map { (w, events) ->
              WalkthroughPayload(w.id, w.startedAt, w.endedAt, w.phase, events.map { JournalEventPayload(it.at, it.type, it.detail) })
            },
    )
