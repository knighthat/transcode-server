package me.knighthat.transcode.job

import org.springframework.stereotype.Repository
import java.util.UUID

/** Totals over the segments of one job. */
data class SegmentSummary(val done: Int, val total: Int, val doneFrames: Long, val totalFrames: Long) {
    val remainingSegments: Int get() = total - done
    val remainingFrames: Long get() = totalFrames - doneFrames
}

@Repository
class SegmentRepository(private val db: Database) {

    /** `null` when the job has not been split. */
    fun summary(jobId: UUID): SegmentSummary? =
        db.jdbc.sql(
            """
            SELECT COUNT(*) AS total,
                   COALESCE(SUM(status = 'DONE'), 0) AS done,
                   COALESCE(SUM(frames), 0) AS total_frames,
                   COALESCE(SUM(CASE WHEN status = 'DONE' THEN frames ELSE MIN(done_frames, frames) END), 0)
                       AS done_frames
            FROM segments WHERE job_id = ?
            """,
        )
            .param(jobId.toString())
            .query { rs, _ ->
                SegmentSummary(rs.getInt("done"), rs.getInt("total"), rs.getLong("done_frames"), rs.getLong("total_frames"))
            }
            .single()
            .takeIf { it.total > 0 }
}
