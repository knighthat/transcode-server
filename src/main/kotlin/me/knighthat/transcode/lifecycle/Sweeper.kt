package me.knighthat.transcode.lifecycle

import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.job.Job
import me.knighthat.transcode.job.JobLifecycle
import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.storage.FileRole
import me.knighthat.transcode.storage.Storage
import me.knighthat.transcode.storage.StoredFile
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import org.springframework.stereotype.Component
import java.time.Clock
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Applies deadlines that no request has applied yet, and removes files that nothing needs any more. */
@Component
class Sweeper(
    private val jobs: JobRepository,
    private val lifecycle: JobLifecycle,
    private val storage: Storage,
    private val clock: Clock,
    private val properties: TranscodeProperties,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile
    private var executor: ScheduledExecutorService? = null

    override fun start() {
        val scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("sweeper").factory())
        scheduler.scheduleWithFixedDelay(
            { runCatching(::sweep).onFailure { log.error("Sweep failed", it) } },
            0, properties.sweepIntervalSeconds, TimeUnit.SECONDS,
        )
        executor = scheduler
    }

    override fun stop() {
        executor?.run {
            shutdown()
            awaitTermination(10, TimeUnit.SECONDS)
        }
        executor = null
    }

    override fun isRunning(): Boolean = executor != null

    fun sweep() {
        lifecycle.expireOverdueUploads()
        val now = clock.instant()
        // Reading a job applies its deadline: expired uploads past their grace period and finished jobs past
        // their download deadline are removed.
        jobs.pastDeadline(now, now.minusSeconds(properties.expiredGraceSeconds)).forEach(lifecycle::current)
        deleteOrphans()
    }

    private fun deleteOrphans() {
        // Files are listed before their rows are read. A file is only ever created for an existing row, so a
        // missing row cannot mean "not inserted yet".
        storage.storedFiles().forEach { file ->
            if (!isNeeded(file, jobs.find(file.jobId))) {
                log.atInfo().addKeyValue("jobId", file.jobId).log("Removing orphaned {}", file.path.fileName)
                storage.deleteRecursively(file.path)
            }
        }
    }

    companion object {
        fun isNeeded(file: StoredFile, job: Job?): Boolean {
            if (job == null) return false
            val status = job.status
            return when (file.role) {
                FileRole.PARTIAL_UPLOAD -> status in JobStatus.UPLOADABLE
                // Renamed just before the state changes, so an uploadable job may already have one. The split
                // stage deletes it; a remux reads it until the end.
                FileRole.UPLOAD -> status in JobStatus.UPLOADABLE || status == JobStatus.VERIFYING ||
                    status == JobStatus.QUEUED || status == JobStatus.SPLITTING ||
                    (status == JobStatus.MERGING && job.output.copiesVideo)
                FileRole.WORK_DIRECTORY -> status in JobStatus.PROCESSING
                // Renamed into place just before the job becomes FINISHED.
                FileRole.OUTPUT -> status == JobStatus.FINISHED || status == JobStatus.MERGING
                FileRole.TEMPORARY_OUTPUT -> status == JobStatus.MERGING
            }
        }
    }
}
