package me.knighthat.transcode.job

import me.knighthat.transcode.codec.Container
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/**
 * Plain SQL over the `jobs` table. Methods that modify data take part in the caller's
 * [Database.write] transaction when there is one, and open their own otherwise.
 */
@Repository
class JobRepository(private val db: Database) {

    private val jdbc: JdbcClient get() = db.jdbc

    fun find(id: UUID): Job? =
        jdbc.sql("SELECT * FROM jobs WHERE id = ?").param(id.toString()).query { rs, _ -> map(rs) }
            .optional().orElse(null)

    fun insert(job: Job) = db.write {
        it.sql(
            """
            INSERT INTO jobs (id, status, created_at, size, sha256, container, video_codec, preset, crf, audio_codec,
                              audio_bitrate_kbps, other_streams, force_encode, retention_seconds,
                              upload_expires_at, received_bytes, reserved_bytes)
            VALUES (:id, :status, :createdAt, :size, :sha256, :container, :videoCodec, :preset, :crf, :audioCodec,
                    :audioBitrate, :otherStreams, :force, :retention, :uploadExpires, :received, :reserved)
            """,
        )
            .param("id", job.id.toString())
            .param("status", job.status.name)
            .param("createdAt", job.createdAt.toEpochMilli())
            .param("size", job.size)
            .param("sha256", job.sha256)
            .param("container", job.output.container.wireName)
            .param("videoCodec", job.output.videoCodec)
            .param("preset", job.output.preset)
            .param("crf", job.output.crf)
            .param("audioCodec", job.output.audioCodec)
            .param("audioBitrate", job.output.audioBitrateKbps)
            .param("otherStreams", job.output.otherStreams.name)
            .param("force", job.output.force)
            .param("retention", job.retentionSeconds)
            .param("uploadExpires", job.uploadExpiresAt.epochSecond)
            .param("received", job.receivedBytes)
            .param("reserved", job.reservedBytes)
            .update()
    }

    fun countByStatus(statuses: Set<JobStatus>): Int =
        jdbc.sql("SELECT COUNT(*) FROM jobs WHERE status IN (:statuses)")
            .param("statuses", statuses.map { it.name })
            .query(Int::class.java).single()

    fun reservedBytes(): Long =
        jdbc.sql("SELECT COALESCE(SUM(reserved_bytes), 0) FROM jobs").query(Long::class.java).single()

    /** Jobs whose upload is complete and that are not done, in upload-completion order. */
    fun pendingInOrder(): List<Job> =
        jdbc.sql("SELECT * FROM jobs WHERE status IN (:statuses) ORDER BY upload_completed_at, rowid")
            .param("statuses", JobStatus.PENDING_WORK.map { it.name })
            .query { rs, _ -> map(rs) }
            .list()

    fun updateReceived(id: UUID, receivedBytes: Long) = db.write {
        // The first byte moves a reservation to UPLOADING.
        it.sql(
            """
            UPDATE jobs SET received_bytes = :received,
                            status = CASE WHEN status = 'RESERVED' AND :received > 0 THEN 'UPLOADING' ELSE status END
            WHERE id = :id AND status IN ('RESERVED', 'UPLOADING')
            """,
        ).param("received", receivedBytes).param("id", id.toString()).update()
    }

    fun markUploaded(id: UUID, size: Long, completedAt: Instant) = db.write {
        it.sql(
            """
            UPDATE jobs SET status = 'VERIFYING', received_bytes = :size, upload_completed_at = :completedAt
            WHERE id = :id AND status IN ('RESERVED', 'UPLOADING')
            """,
        ).param("size", size).param("completedAt", completedAt.toEpochMilli()).param("id", id.toString()).update()
    }

    fun updateEstimate(id: UUID, frames: Long?, durationSeconds: Double?, width: Int?, height: Int?) = db.write {
        it.sql(
            """
            UPDATE jobs SET estimated_frames = :frames, estimated_duration = :duration, width = :width,
                            height = :height
            WHERE id = :id
            """,
        )
            .param("frames", frames).param("duration", durationSeconds).param("width", width)
            .param("height", height).param("id", id.toString()).update()
    }

    /** Moves a job from [from] to [to]; `false` if it was not in [from]. */
    fun transition(id: UUID, from: JobStatus, to: JobStatus): Boolean = db.write {
        it.sql("UPDATE jobs SET status = :to WHERE id = :id AND status = :from")
            .param("to", to.name).param("from", from.name).param("id", id.toString()).update() == 1
    }

    fun markVideoMatches(id: UUID) = db.write {
        it.sql("UPDATE jobs SET video_matches = 1 WHERE id = ?").param(id.toString()).update()
    }

    /** `false` if the job is gone or already over. */
    fun markFailed(id: UUID, code: ErrorCode, message: String, errorLog: String?): Boolean = db.write {
        it.sql(
            """
            UPDATE jobs SET status = 'FAILED', error_code = :code, error_message = :message, error_log = :log,
                            reserved_bytes = 0, progress = NULL
            WHERE id = :id AND status IN (:occupying)
            """,
        )
            .param("code", code.name).param("message", message).param("log", errorLog)
            .param("occupying", JobStatus.OCCUPYING.map(JobStatus::name))
            .param("id", id.toString()).update() == 1
    }

    fun withStatus(statuses: Set<JobStatus>): List<Job> =
        jdbc.sql("SELECT * FROM jobs WHERE status IN (:statuses)")
            .param("statuses", statuses.map(JobStatus::name))
            .query { rs, _ -> map(rs) }.list()

    /** Expired uploads older than [expiredBefore] and finished jobs whose download window closed. */
    fun pastDeadline(now: Instant, expiredBefore: Instant): List<UUID> =
        jdbc.sql(
            """
            SELECT id FROM jobs
            WHERE (status = 'EXPIRED' AND upload_expires_at <= :expiredBefore)
               OR (status = 'FINISHED' AND download_expires_at <= :now)
            """,
        )
            .param("expiredBefore", expiredBefore.epochSecond).param("now", now.epochSecond)
            .query { rs, _ -> UUID.fromString(rs.getString("id")) }.list()

    fun overdueUploads(now: Instant): List<UUID> =
        jdbc.sql("SELECT id FROM jobs WHERE status IN (:statuses) AND upload_expires_at <= :now")
            .param("statuses", JobStatus.UPLOADABLE.map(JobStatus::name))
            .param("now", now.epochSecond)
            .query { rs, _ -> UUID.fromString(rs.getString("id")) }
            .list()

    fun markExpired(id: UUID, now: Instant): Boolean = db.write {
        it.sql(
            """
            UPDATE jobs SET status = 'EXPIRED', reserved_bytes = 0
            WHERE id = :id AND status IN (:statuses) AND upload_expires_at <= :now
            """,
        )
            .param("statuses", JobStatus.UPLOADABLE.map(JobStatus::name))
            .param("now", now.epochSecond).param("id", id.toString()).update() == 1
    }

    fun delete(id: UUID) = db.write {
        it.sql("DELETE FROM jobs WHERE id = ?").param(id.toString()).update()
    }

    /** Takes the queued job whose upload completed first and moves it into its first processing state. */
    fun claimNextQueued(): Job? = db.write {
        it.sql(
            """
            UPDATE jobs SET status = CASE WHEN video_codec = 'copy' OR video_matches = 1 THEN 'MERGING'
                                          ELSE 'SPLITTING' END
            WHERE id = (SELECT id FROM jobs WHERE status = 'QUEUED' ORDER BY upload_completed_at, rowid LIMIT 1)
            RETURNING *
            """,
        ).query { rs, _ -> map(rs) }.optional().orElse(null)
    }

    /** The job that is being processed, if any. */
    fun active(): Job? =
        jdbc.sql("SELECT * FROM jobs WHERE status IN (:statuses) ORDER BY upload_completed_at, rowid LIMIT 1")
            .param("statuses", JobStatus.PROCESSING.map(JobStatus::name))
            .query { rs, _ -> map(rs) }.optional().orElse(null)

    fun pipelineState(id: UUID): String? =
        jdbc.sql("SELECT plan FROM jobs WHERE id = ?").param(id.toString())
            .query { rs, _ -> rs.getString("plan") }.optional().orElse(null)

    fun savePipelineState(id: UUID, state: String) = db.write {
        it.sql("UPDATE jobs SET plan = ? WHERE id = ?").params(state, id.toString()).update()
    }

    /** What goes into the output beside the encoded video: audio, kept streams and cover art. */
    fun saveSideBytes(id: UUID, bytes: Long) = db.write {
        it.sql("UPDATE jobs SET side_bytes = ? WHERE id = ?").params(bytes, id.toString()).update()
    }

    fun updateProgress(id: UUID, progress: Double) = db.write {
        it.sql("UPDATE jobs SET progress = ? WHERE id = ?").params(progress, id.toString()).update()
    }

    fun markFinished(id: UUID, downloadExpiresAt: Instant) = db.write {
        it.sql(
            """
            UPDATE jobs SET status = 'FINISHED', download_expires_at = :deadline, reserved_bytes = 0, progress = 1
            WHERE id = :id AND status IN (:processing)
            """,
        )
            .param("deadline", downloadExpiresAt.epochSecond)
            .param("processing", JobStatus.PROCESSING.map(JobStatus::name))
            .param("id", id.toString()).update()
    }

    private fun map(rs: ResultSet): Job = Job(
        id = UUID.fromString(rs.getString("id")),
        status = JobStatus.valueOf(rs.getString("status")),
        createdAt = Instant.ofEpochMilli(rs.getLong("created_at")),
        size = rs.getLong("size"),
        sha256 = rs.getString("sha256"),
        output = OutputSpec(
            container = Container.fromWire(rs.getString("container"))!!,
            videoCodec = rs.getString("video_codec"),
            preset = rs.getString("preset"),
            crf = rs.nullableLong("crf")?.toInt(),
            audioCodec = rs.getString("audio_codec"),
            audioBitrateKbps = rs.getInt("audio_bitrate_kbps"),
            otherStreams = OtherStreams.valueOf(rs.getString("other_streams")),
            force = rs.getBoolean("force_encode"),
            videoMatches = rs.getBoolean("video_matches"),
        ),
        retentionSeconds = rs.getLong("retention_seconds"),
        uploadExpiresAt = Instant.ofEpochSecond(rs.getLong("upload_expires_at")),
        receivedBytes = rs.getLong("received_bytes"),
        reservedBytes = rs.getLong("reserved_bytes"),
        uploadCompletedAt = rs.nullableLong("upload_completed_at")?.let(Instant::ofEpochMilli),
        downloadExpiresAt = rs.nullableLong("download_expires_at")?.let(Instant::ofEpochSecond),
        errorCode = rs.getString("error_code")?.let(ErrorCode::valueOf),
        errorMessage = rs.getString("error_message"),
        estimatedFrames = rs.nullableLong("estimated_frames"),
        estimatedDurationSeconds = rs.getDouble("estimated_duration").takeUnless { rs.wasNull() },
        width = rs.nullableLong("width")?.toInt(),
        height = rs.nullableLong("height")?.toInt(),
        progress = rs.getDouble("progress").takeUnless { rs.wasNull() },
    )

    private fun ResultSet.nullableLong(column: String): Long? = getLong(column).takeUnless { wasNull() }
}
