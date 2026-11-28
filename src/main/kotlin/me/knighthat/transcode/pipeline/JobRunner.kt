package me.knighthat.transcode.pipeline

import me.knighthat.transcode.job.Database
import me.knighthat.transcode.job.ErrorCode
import me.knighthat.transcode.job.Job
import me.knighthat.transcode.job.JobLifecycle
import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.media.Cancellation
import me.knighthat.transcode.upload.JobQueued
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.context.SmartLifecycle
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Runs one job at a time: the one already active, otherwise the queued job whose upload completed first. */
@Component
class JobRunner(
    private val db: Database,
    private val jobs: JobRepository,
    private val lifecycle: JobLifecycle,
    private val copyPipeline: CopyPipeline,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)
    private val wakeUp = Semaphore(0)

    /** Held while a job is being claimed or processed. */
    private val working = ReentrantLock(true)

    @Volatile
    private var thread: Thread? = null

    @Volatile
    private var stopping = false

    @Volatile
    private var paused = false

    @Volatile
    private var cancellation = Cancellation()

    @EventListener
    fun onJobQueued(@Suppress("UNUSED_PARAMETER") event: JobQueued) = wakeUp.release()

    override fun start() {
        stopping = false
        thread = Thread.ofPlatform().name("job-runner").start(::loop)
    }

    override fun stop() {
        stopping = true
        cancellation.cancel()
        wakeUp.release()
        thread?.join(STOP_TIMEOUT_MILLIS)
        thread = null
    }

    override fun isRunning(): Boolean = thread != null

    /** Stops picking up work and returns once no job is being processed. */
    fun pause() {
        paused = true
        cancellation.cancel()
        working.withLock { }
    }

    fun resume() {
        paused = false
        wakeUp.release()
    }

    private fun loop() {
        while (!stopping) {
            val ran = try {
                working.withLock { !paused && !stopping && runNext() }
            } catch (e: Exception) {
                log.error("Job runner failed", e)
                false
            }
            if (!ran) {
                wakeUp.tryAcquire(IDLE_POLL_MILLIS, TimeUnit.MILLISECONDS)
                wakeUp.drainPermits()
            }
        }
    }

    private fun runNext(): Boolean {
        val job = claim() ?: return false
        cancellation = Cancellation()
        // A stop or pause that arrived before the new token existed must still apply to it.
        if (stopping || paused) cancellation.cancel()
        MDC.putCloseable("jobId", job.id.toString()).use { process(job) }
        return true
    }

    private fun claim(): Job? = db.write {
        val pending = jobs.pendingInOrder()
        pending.firstOrNull { it.status in JobStatus.PROCESSING }
            ?: pending.firstOrNull { it.status == JobStatus.QUEUED }?.let { next ->
                val first = if (next.output.copiesVideo) JobStatus.MERGING else JobStatus.SPLITTING
                jobs.transition(next.id, JobStatus.QUEUED, first)
                next.copy(status = first)
            }
    }

    private fun process(job: Job) {
        try {
            if (job.output.copiesVideo) {
                copyPipeline.run(job, cancellation)
            } else {
                throw PipelineFailure(ErrorCode.INTERNAL, "Video encoding is not implemented yet.")
            }
        } catch (e: PipelineInterrupted) {
            log.info("Processing interrupted; it resumes later")
        } catch (e: PipelineFailure) {
            lifecycle.fail(job.id, e.code, e.message, e.log)
        } catch (e: Exception) {
            if (cancellation.isCancelled) return
            log.error("Processing failed unexpectedly", e)
            lifecycle.fail(job.id, ErrorCode.INTERNAL, "The server failed to process the file.", e.stackTraceToString())
        }
    }

    private companion object {
        const val IDLE_POLL_MILLIS = 1_000L
        const val STOP_TIMEOUT_MILLIS = 15_000L
    }
}
