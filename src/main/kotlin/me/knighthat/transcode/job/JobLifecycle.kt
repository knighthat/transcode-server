package me.knighthat.transcode.job

import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.storage.Storage
import me.knighthat.transcode.upload.ActiveUploads
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Clock
import java.util.UUID

/** The ways a job ends: it fails, its upload expires, or its download window closes. */
@Service
class JobLifecycle(
    private val db: Database,
    private val jobs: JobRepository,
    private val storage: Storage,
    private val activeUploads: ActiveUploads,
    private val clock: Clock,
    private val properties: TranscodeProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Marks an unfinished job FAILED and removes its files. [errorLog] is kept for operators only. */
    fun fail(id: UUID, code: ErrorCode, message: String, errorLog: String? = null) {
        if (!jobs.markFailed(id, code, message, errorLog)) return
        log.atWarn().addKeyValue("jobId", id).addKeyValue("errorCode", code).log("Job failed: {}", message)
        storage.deleteAll(id)
    }

    /**
     * Applies whatever deadline has passed and returns the job as it is now, or `null` if there is no such
     * job (any more). Every read goes through here, so expiry does not depend on the sweeper's timing.
     */
    fun current(id: UUID): Job? {
        var job = jobs.find(id) ?: return null
        val now = clock.instant()
        if (job.status in JobStatus.UPLOADABLE && !now.isBefore(job.uploadExpiresAt)) {
            expireUpload(id)
            job = jobs.find(id) ?: return null
        }
        val over = when (job.status) {
            JobStatus.EXPIRED -> isPastGrace(job)
            JobStatus.FINISHED -> !now.isBefore(job.downloadExpiresAt!!)
            else -> false
        }
        if (!over) return job
        purge(id)
        return null
    }

    /** Expires an overdue upload and deletes its partial file, unless a request is still writing to it. */
    fun expireUpload(id: UUID) {
        // The write lock makes the check atomic with the start of an upload request.
        val expired = db.write { id !in activeUploads && jobs.markExpired(id, clock.instant()) }
        if (expired) {
            log.atInfo().addKeyValue("jobId", id).log("Upload expired")
            storage.deleteAll(id)
        }
    }

    fun expireOverdueUploads() = jobs.overdueUploads(clock.instant()).forEach(::expireUpload)

    /** Removes a job completely; afterwards requests for it answer 404. */
    fun purge(id: UUID) {
        // Files first: if this is interrupted, the row still points at what is left and is purged again.
        storage.deleteAll(id)
        jobs.delete(id)
        log.atInfo().addKeyValue("jobId", id).log("Job removed")
    }

    private fun isPastGrace(job: Job): Boolean =
        !clock.instant().isBefore(job.uploadExpiresAt.plusSeconds(properties.expiredGraceSeconds))
}
