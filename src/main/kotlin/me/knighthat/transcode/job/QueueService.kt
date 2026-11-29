package me.knighthat.transcode.job

import me.knighthat.transcode.config.EncodingLayout
import me.knighthat.transcode.config.TranscodeProperties
import org.springframework.stereotype.Service

data class QueueView(val position: Int?, val etaSeconds: Long?) {
    companion object {
        val NONE = QueueView(null, null)
    }
}

@Service
class QueueService(
    private val jobs: JobRepository,
    private val throughput: ThroughputRepository,
    private val segments: SegmentRepository,
    private val properties: TranscodeProperties,
    private val layout: EncodingLayout,
) {
    fun view(job: Job): QueueView {
        if (job.status !in JobStatus.PENDING_WORK) return QueueView.NONE
        val ahead = jobsAhead(jobs.pendingInOrder(), job.id) ?: return QueueView.NONE
        return QueueView(ahead.size, Eta.total((ahead + job).map(::remainingSeconds)))
    }

    /** Every pending job from the head of the queue on, all taken from one reading of it. */
    fun list(): List<Pair<Job, QueueView>> {
        // The sort is stable: the active job moves to the head, the others stay in upload-completion order.
        val ordered = jobs.pendingInOrder().sortedBy { it.status !in JobStatus.PROCESSING }
        val remaining = ordered.map(::remainingSeconds)
        return ordered.mapIndexed { position, job ->
            job to QueueView(position, Eta.total(remaining.take(position + 1)))
        }
    }

    private fun remainingSeconds(job: Job): Double? {
        // Encoding speeds say nothing about a remux, even one that has a preset because its video matched.
        if (job.output.copiesVideo) return null
        val preset = job.output.preset ?: return null
        val width = job.width ?: return null
        val height = job.height ?: return null
        val fps = throughput.fps(job.output.videoCodec, preset, Eta.resolutionBucket(width, height))

        // Once a job is split, the real frame counts replace the estimate.
        val split = segments.summary(job.id)
        if (split != null) {
            if (split.remainingSegments == 0) return 0.0
            val parallel = minOf(split.remainingSegments, layout.concurrentSegments)
            return Eta.encodeSeconds(split.remainingFrames, fps, parallel)
        }
        val frames = job.estimatedFrames ?: return null
        val parallel = Eta.expectedParallelism(
            job.estimatedDurationSeconds, properties.segmentSeconds, layout.concurrentSegments,
        )
        return Eta.encodeSeconds(frames, fps, parallel)
    }

    companion object {
        /**
         * The unfinished jobs ahead of [id] in [pending], which is in upload-completion order. The active job
         * is ahead of every waiting job, even of one whose upload completed earlier and is still verifying,
         * and nothing is ahead of the active job. `null` if [id] is not pending.
         */
        fun jobsAhead(pending: List<Job>, id: java.util.UUID): List<Job>? {
            val index = pending.indexOfFirst { it.id == id }
            if (index < 0) return null
            if (pending[index].status in JobStatus.PROCESSING) return emptyList()
            val active = pending.filter { it.status in JobStatus.PROCESSING }
            val earlier = pending.take(index).filter { it.status !in JobStatus.PROCESSING }
            return active + earlier
        }
    }
}
