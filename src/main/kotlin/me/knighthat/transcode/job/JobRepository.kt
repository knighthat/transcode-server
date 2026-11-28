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
                              audio_bitrate_kbps, other_streams, retention_seconds, upload_expires_at,
                              received_bytes, reserved_bytes)
            VALUES (:id, :status, :createdAt, :size, :sha256, :container, :videoCodec, :preset, :crf, :audioCodec,
                    :audioBitrate, :otherStreams, :retention, :uploadExpires, :received, :reserved)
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
        width = rs.nullableLong("width")?.toInt(),
        height = rs.nullableLong("height")?.toInt(),
        progress = rs.getDouble("progress").takeUnless { rs.wasNull() },
    )

    private fun ResultSet.nullableLong(column: String): Long? = getLong(column).takeUnless { wasNull() }
}
