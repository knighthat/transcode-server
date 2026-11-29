package me.knighthat.transcode.job

import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

data class JobView(
    val job: Job,
    val queue: QueueView,
    val progress: Double?,
    val segments: SegmentSummary?,
    val expires: Instant?,
) {
    val estimatedSizeBytes: Long?
        get() = segments?.estimatedOutputBytes.takeIf { job.status == JobStatus.TRANSCODING }
}

@Service
class StatusService(
    private val lifecycle: JobLifecycle,
    private val queue: QueueService,
    private val segments: SegmentRepository,
) {
    fun view(id: UUID): JobView? {
        val job = lifecycle.current(id) ?: return null
        return view(job, queue.view(job))
    }

    /** The jobs in the queue, from its head on. No deadline applies to a job while it is in there. */
    fun queued(): List<JobView> = queue.list().map { (job, queueView) -> view(job, queueView) }

    private fun view(job: Job, queueView: QueueView): JobView {
        val summary = segments.summary(job.id)
        return JobView(job, queueView, progress(job, summary), summary, expires(job))
    }

    private fun progress(job: Job, summary: SegmentSummary?): Double? = when {
        job.status == JobStatus.FINISHED -> 1.0
        job.status !in JobStatus.PROCESSING -> null
        summary != null && summary.totalFrames > 0 -> summary.doneFrames.toDouble() / summary.totalFrames
        else -> job.progress
    }

    companion object {
        /** The single `expires` field: which deadline it shows depends on the status. */
        fun expires(job: Job): Instant? = when (job.status) {
            JobStatus.RESERVED, JobStatus.UPLOADING, JobStatus.EXPIRED -> job.uploadExpiresAt
            JobStatus.FINISHED -> job.downloadExpiresAt
            JobStatus.VERIFYING, JobStatus.QUEUED, JobStatus.SPLITTING, JobStatus.TRANSCODING, JobStatus.MERGING,
            JobStatus.FAILED, JobStatus.CANCELED,
            -> null
        }
    }
}
