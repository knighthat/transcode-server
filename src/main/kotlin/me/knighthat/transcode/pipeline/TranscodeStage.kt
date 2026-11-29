package me.knighthat.transcode.pipeline

import me.knighthat.transcode.config.EncodingLayout
import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.job.ErrorCode
import me.knighthat.transcode.job.Job
import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.job.SegmentRepository
import me.knighthat.transcode.job.SegmentStatus
import me.knighthat.transcode.media.Cancellation
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.stereotype.Component
import java.util.concurrent.atomic.AtomicReference

/** TRANSCODING: as many workers as [EncodingLayout] allows encode the pending segments of the active job. */
@Component
class TranscodeStage(
    private val encoder: SegmentEncoder,
    private val segments: SegmentRepository,
    private val states: PipelineStateStore,
    private val jobs: JobRepository,
    private val properties: TranscodeProperties,
    private val layout: EncodingLayout,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun run(job: Job, cancellation: Cancellation) {
        val state = states.load(job.id)
        // Cancelled by the caller, or by the first worker whose segment is beyond saving.
        val abort = Cancellation(cancellation)
        val failure = AtomicReference<PipelineFailure>()
        val context = MDC.getCopyOfContextMap()

        val workers = (1..layout.concurrentSegments).map { number ->
            Thread.ofVirtual().name("segment-worker-$number").start {
                context?.let(MDC::setContextMap)
                work(job, state, abort, failure)
            }
        }
        workers.forEach { it.join() }

        failure.get()?.let { throw it }
        if (cancellation.isCancelled) throw PipelineInterrupted()
        val unfinished = segments.list(job.id).count { it.status != SegmentStatus.DONE }
        check(unfinished == 0) { "$unfinished segment(s) are not done although no worker is left" }
        jobs.transition(job.id, JobStatus.TRANSCODING, JobStatus.MERGING)
    }

    private fun work(job: Job, state: PipelineState, abort: Cancellation, failure: AtomicReference<PipelineFailure>) {
        while (!abort.isCancelled) {
            val segment = segments.claim(job.id) ?: return
            try {
                encoder.encode(job, state, segment, abort)
                log.info("Segment {} done (attempt {})", segment.index, segment.attempt)
            } catch (e: PipelineInterrupted) {
                segments.release(segment, SegmentStatus.PENDING, countAttempt = false)
                return
            } catch (e: Exception) {
                if (abort.isCancelled) {
                    segments.release(segment, SegmentStatus.PENDING, countAttempt = false)
                    return
                }
                val problem = e as? PipelineFailure
                    ?: PipelineFailure(ErrorCode.INTERNAL, "A segment could not be processed.", e.stackTraceToString())
                val exhausted = segment.attempt >= properties.segmentMaxAttempts
                log.warn(
                    "Segment {} failed (attempt {} of {}): {} {}", segment.index, segment.attempt,
                    properties.segmentMaxAttempts, problem.message, problem.log.orEmpty(),
                )
                segments.release(
                    segment, if (exhausted) SegmentStatus.FAILED else SegmentStatus.PENDING, countAttempt = true,
                )
                if (exhausted) {
                    failure.compareAndSet(null, problem)
                    abort.cancel()
                }
            }
        }
    }
}
