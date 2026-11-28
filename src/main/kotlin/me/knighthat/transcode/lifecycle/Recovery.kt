package me.knighthat.transcode.lifecycle

import me.knighthat.transcode.job.ErrorCode
import me.knighthat.transcode.job.Job
import me.knighthat.transcode.job.JobLifecycle
import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.job.SegmentRepository
import me.knighthat.transcode.job.SegmentStatus
import me.knighthat.transcode.storage.Storage
import me.knighthat.transcode.upload.VerificationService
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.time.Clock

/**
 * Brings the state left by a crash or restart back to something the normal code paths can continue from. It
 * runs before the web server and the job runner start. SPLITTING and MERGING need nothing here: both stages
 * start from scratch whenever they run.
 */
@Component
class Recovery(
    private val jobs: JobRepository,
    private val segments: SegmentRepository,
    private val storage: Storage,
    private val verification: VerificationService,
    private val lifecycle: JobLifecycle,
    private val clock: Clock,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile
    private var started = false

    override fun start() {
        recover()
        started = true
    }

    override fun stop() {
        started = false
    }

    override fun isRunning(): Boolean = started

    /** Before everything else that has a lifecycle, the web server included. */
    override fun getPhase(): Int = 0

    fun recover() {
        val reset = segments.resetUnfinished()
        if (reset > 0) log.info("Returned {} interrupted segment(s) to the queue", reset)
        storage.deleteTemporaryFiles()

        jobs.withStatus(JobStatus.UPLOADABLE).forEach(::finishPromotion)
        jobs.withStatus(setOf(JobStatus.TRANSCODING)).forEach(::checkSegments)
        jobs.withStatus(setOf(JobStatus.VERIFYING)).forEach { verification.submit(it.id) }
    }

    /** The upload file was renamed, but the process died before the database heard of it. */
    private fun finishPromotion(job: Job) {
        val upload = storage.upload(job.id)
        if (Files.exists(upload) && !Files.exists(storage.partialUpload(job.id))) {
            jobs.markUploaded(job.id, job.size, clock.instant())
        }
    }

    private fun checkSegments(job: Job) {
        val directory = storage.workDirectory(job.id)
        for (segment in segments.list(job.id)) {
            val hasOutput = Files.exists(directory.resolve(segment.outputName))
            if (segment.status == SegmentStatus.DONE && hasOutput) continue
            if (!Files.exists(directory.resolve(segment.sourceName))) {
                lifecycle.fail(job.id, ErrorCode.INTERNAL, "Intermediate files were lost.")
                return
            }
            if (segment.status == SegmentStatus.DONE) segments.redo(segment)
        }
    }
}
