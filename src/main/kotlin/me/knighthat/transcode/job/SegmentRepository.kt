package me.knighthat.transcode.job

import org.springframework.stereotype.Repository
import java.util.UUID
import kotlin.math.roundToLong

/** Totals over the segments of one job. */
data class SegmentSummary(
    val done: Int,
    val total: Int,
    val doneFrames: Long,
    val totalFrames: Long,
    /** Frames and bytes of the finished segments whose size is known. */
    val sizedFrames: Long,
    val sizedBytes: Long,
    /** Size of everything but the video, see [JobRepository.saveSideBytes]. */
    val sideBytes: Long?,
) {
    val remainingSegments: Int get() = total - done
    val remainingFrames: Long get() = totalFrames - doneFrames

    /**
     * The likely size of the output: the video of the finished segments, scaled up to all frames, plus the
     * rest. `null` until a segment is finished.
     */
    val estimatedOutputBytes: Long?
        get() = if (sideBytes == null || sizedFrames == 0L) {
            null
        } else {
            sideBytes + (sizedBytes.toDouble() / sizedFrames * totalFrames).roundToLong()
        }
}

enum class SegmentStatus { PENDING, IN_PROGRESS, DONE, FAILED }

data class Segment(
    val jobId: UUID,
    val index: Int,
    val status: SegmentStatus,
    val attempt: Int,
    /** File names inside the job's work directory. */
    val sourceName: String,
    val outputName: String,
    /** Presentation time of the first shown frame, on the source's timeline. */
    val startMicros: Long,
    val durationSeconds: Double,
    /** Frames the encoded segment must contain. */
    val frames: Int,
    /** Decoded frames to leave out at the start and end (edit-list pre-roll and post-roll). */
    val skipHead: Int,
    val skipTail: Int,
)

@Repository
class SegmentRepository(private val db: Database) {

    fun replaceAll(jobId: UUID, segments: List<Segment>) = db.write { jdbc ->
        deleteAll(jobId)
        segments.forEach {
            jdbc.sql(
                """
                INSERT INTO segments (job_id, idx, status, attempt, src_path, out_path, start_us, duration, frames,
                                      skip_head, skip_tail)
                VALUES (:job, :idx, :status, :attempt, :src, :out, :start, :duration, :frames, :head, :tail)
                """,
            )
                .param("job", it.jobId.toString()).param("idx", it.index).param("status", it.status.name)
                .param("attempt", it.attempt).param("src", it.sourceName).param("out", it.outputName)
                .param("start", it.startMicros).param("duration", it.durationSeconds).param("frames", it.frames)
                .param("head", it.skipHead).param("tail", it.skipTail)
                .update()
        }
    }

    fun deleteAll(jobId: UUID) = db.write {
        it.sql("DELETE FROM segments WHERE job_id = ?").param(jobId.toString()).update()
    }

    fun list(jobId: UUID): List<Segment> =
        db.jdbc.sql("SELECT * FROM segments WHERE job_id = ? ORDER BY idx").param(jobId.toString())
            .query { rs, _ -> map(rs) }.list()

    /** Takes the next pending segment of a job, counting the attempt. */
    fun claim(jobId: UUID): Segment? = db.write {
        it.sql(
            """
            UPDATE segments SET status = 'IN_PROGRESS', attempt = attempt + 1, done_frames = 0
            WHERE job_id = :job AND idx = (
                SELECT idx FROM segments WHERE job_id = :job AND status = 'PENDING' ORDER BY idx LIMIT 1
            )
            RETURNING *
            """,
        ).param("job", jobId.toString()).query { rs, _ -> map(rs) }.optional().orElse(null)
    }

    fun updateProgress(segment: Segment, frames: Long) = db.write {
        it.sql("UPDATE segments SET done_frames = ? WHERE job_id = ? AND idx = ?")
            .params(frames, segment.jobId.toString(), segment.index).update()
    }

    fun markDone(segment: Segment, encodeFps: Double, outputBytes: Long) = db.write {
        it.sql(
            """
            UPDATE segments SET status = 'DONE', done_frames = frames, encode_fps = ?, output_bytes = ?
            WHERE job_id = ? AND idx = ?
            """,
        ).params(encodeFps, outputBytes, segment.jobId.toString(), segment.index).update()
    }

    /** Hands a segment back. An attempt that was cut short from outside does not count. */
    fun release(segment: Segment, status: SegmentStatus, countAttempt: Boolean) = db.write {
        it.sql(
            """
            UPDATE segments SET status = ?, done_frames = 0, attempt = attempt - ?
            WHERE job_id = ? AND idx = ? AND status = 'IN_PROGRESS'
            """,
        ).params(status.name, if (countAttempt) 0 else 1, segment.jobId.toString(), segment.index).update()
    }

    /** After a restart nothing is in progress, and a failure that did not fail its job gets another attempt. */
    fun resetUnfinished(): Int = db.write {
        it.sql("UPDATE segments SET status = 'PENDING', done_frames = 0 WHERE status IN ('IN_PROGRESS', 'FAILED')")
            .update()
    }

    fun redo(segment: Segment) = db.write {
        it.sql("UPDATE segments SET status = 'PENDING', done_frames = 0 WHERE job_id = ? AND idx = ?")
            .params(segment.jobId.toString(), segment.index).update()
    }

    private fun map(rs: java.sql.ResultSet) = Segment(
        jobId = UUID.fromString(rs.getString("job_id")),
        index = rs.getInt("idx"),
        status = SegmentStatus.valueOf(rs.getString("status")),
        attempt = rs.getInt("attempt"),
        sourceName = rs.getString("src_path"),
        outputName = rs.getString("out_path"),
        startMicros = rs.getLong("start_us"),
        durationSeconds = rs.getDouble("duration"),
        frames = rs.getInt("frames"),
        skipHead = rs.getInt("skip_head"),
        skipTail = rs.getInt("skip_tail"),
    )

    /** `null` when the job has not been split. */
    fun summary(jobId: UUID): SegmentSummary? =
        db.jdbc.sql(
            """
            SELECT COUNT(*) AS total,
                   COALESCE(SUM(status = 'DONE'), 0) AS done,
                   COALESCE(SUM(frames), 0) AS total_frames,
                   COALESCE(SUM(CASE WHEN status = 'DONE' THEN frames ELSE MIN(done_frames, frames) END), 0)
                       AS done_frames,
                   COALESCE(SUM(CASE WHEN status = 'DONE' AND output_bytes IS NOT NULL THEN frames END), 0)
                       AS sized_frames,
                   COALESCE(SUM(CASE WHEN status = 'DONE' THEN output_bytes END), 0) AS sized_bytes,
                   (SELECT side_bytes FROM jobs WHERE id = :job) AS side_bytes
            FROM segments WHERE job_id = :job
            """,
        )
            .param("job", jobId.toString())
            .query { rs, _ ->
                SegmentSummary(
                    done = rs.getInt("done"),
                    total = rs.getInt("total"),
                    doneFrames = rs.getLong("done_frames"),
                    totalFrames = rs.getLong("total_frames"),
                    sizedFrames = rs.getLong("sized_frames"),
                    sizedBytes = rs.getLong("sized_bytes"),
                    sideBytes = rs.getLong("side_bytes").takeUnless { rs.wasNull() },
                )
            }
            .single()
            .takeIf { it.total > 0 }
}
