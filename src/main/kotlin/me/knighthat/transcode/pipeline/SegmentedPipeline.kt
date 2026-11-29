package me.knighthat.transcode.pipeline

import me.knighthat.transcode.job.Job
import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.media.Cancellation
import org.springframework.stereotype.Component

/** Any `video.codec` but `copy`: SPLITTING, TRANSCODING and MERGING, starting wherever the job currently is. */
@Component
class SegmentedPipeline(
    private val split: SplitStage,
    private val transcode: TranscodeStage,
    private val merge: MergeStage,
    private val jobs: JobRepository,
) {
    fun run(job: Job, cancellation: Cancellation) {
        var current = job
        while (current.status in JobStatus.PROCESSING) {
            if (cancellation.isCancelled) throw PipelineInterrupted()
            when (current.status) {
                JobStatus.SPLITTING -> split.run(current, cancellation)
                JobStatus.TRANSCODING -> transcode.run(current, cancellation)
                else -> merge.run(current, cancellation)
            }
            current = jobs.find(current.id) ?: return
        }
    }
}
