package me.knighthat.transcode.job

import me.knighthat.transcode.codec.Container
import java.time.Instant
import java.util.UUID

enum class JobStatus {
    RESERVED, UPLOADING, VERIFYING, QUEUED, SPLITTING, TRANSCODING, MERGING, FINISHED, FAILED, EXPIRED,

    /** Reserved for a future cancel endpoint; nothing sets it in v1. */
    CANCELED;

    companion object {
        /** States that accept upload bytes. */
        val UPLOADABLE = setOf(RESERVED, UPLOADING)

        /** The single active job is in one of these. */
        val PROCESSING = setOf(SPLITTING, TRANSCODING, MERGING)

        /** Upload is complete and the job is not done: these count for queue positions. */
        val PENDING_WORK = setOf(VERIFYING, QUEUED) + PROCESSING

        /** These occupy a slot of MAX_QUEUE_SIZE. */
        val OCCUPYING = UPLOADABLE + PENDING_WORK
    }
}

enum class ErrorCode {
    HASH_MISMATCH, SIZE_MISMATCH, UNSUPPORTED_INPUT, COPY_NOT_POSSIBLE, KEEP_STREAMS_UNSUPPORTED,
    ENCODE_FAILED, MERGE_VERIFICATION_FAILED, TIMEOUT, INTERNAL,
}

enum class OtherStreams(val wireName: String) {
    DROP("drop"), KEEP("keep");
}

/** What the client asked for, validated against the codec registry at reservation time. */
data class OutputSpec(
    val container: Container,
    val videoCodec: String,
    val preset: String?,
    val crf: Int?,
    val audioCodec: String,
    val audioBitrateKbps: Int,
    val otherStreams: OtherStreams,
    /** Encode even the streams that are already in the requested codec, instead of copying them. */
    val force: Boolean = false,
    /** Set at verification: the video is already in the requested codec and [force] is off. */
    val videoMatches: Boolean = false,
) {
    val copiesVideo: Boolean get() = videoCodec == "copy" || videoMatches
}

data class Job(
    val id: UUID,
    val status: JobStatus,
    val createdAt: Instant,
    val size: Long,
    val sha256: String,
    val output: OutputSpec,
    val retentionSeconds: Long,
    val uploadExpiresAt: Instant,
    val receivedBytes: Long,
    val reservedBytes: Long,
    val uploadCompletedAt: Instant?,
    val downloadExpiresAt: Instant?,
    val errorCode: ErrorCode?,
    val errorMessage: String?,
    /** Quick probe results, used only for ETA estimates. */
    val estimatedFrames: Long?,
    val estimatedDurationSeconds: Double?,
    val width: Int?,
    val height: Int?,
    /** Live progress of a single-process (remux) job, 0..1. */
    val progress: Double?,
)
