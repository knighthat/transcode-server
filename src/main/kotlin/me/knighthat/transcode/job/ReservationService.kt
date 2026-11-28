package me.knighthat.transcode.job

import me.knighthat.transcode.api.ApiException
import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.storage.DiskSpace
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.security.SecureRandom
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.math.ceil

data class ReservationRequest(
    val size: Long,
    val sha256: String,
    val output: OutputSpec,
    val retentionSeconds: Long,
)

@Service
class ReservationService(
    private val db: Database,
    private val jobs: JobRepository,
    private val lifecycle: JobLifecycle,
    private val disk: DiskSpace,
    private val clock: Clock,
    private val properties: TranscodeProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val random = SecureRandom()

    fun reserve(request: ReservationRequest): Job {
        // Overdue uploads give up their slot and their disk reservation before capacity is counted.
        lifecycle.expireOverdueUploads()
        return insertIfCapacity(request)
    }

    /** Capacity check and insert share one write transaction, so concurrent requests cannot overshoot. */
    private fun insertIfCapacity(request: ReservationRequest): Job = db.write {
        if (jobs.countByStatus(JobStatus.OCCUPYING) >= properties.maxQueueSize) {
            throw ApiException.unavailable(
                "The queue is full (${properties.maxQueueSize} jobs). Try again later.", RETRY_AFTER_SECONDS,
            )
        }
        val needed = ceil(request.size * properties.diskReserveFactor).toLong()
        if (disk.usableBytes() - jobs.reservedBytes() < needed) {
            throw ApiException.unavailable(
                "Not enough free disk space to accept a file of ${request.size} bytes. Try again later.",
                RETRY_AFTER_SECONDS,
            )
        }
        val now = clock.instant()
        val job = Job(
            id = newId(),
            status = JobStatus.RESERVED,
            createdAt = now,
            size = request.size,
            sha256 = request.sha256,
            output = request.output,
            retentionSeconds = request.retentionSeconds,
            uploadExpiresAt = now.truncatedTo(ChronoUnit.SECONDS).plusSeconds(properties.uploadWindowSeconds),
            receivedBytes = 0,
            reservedBytes = needed,
            uploadCompletedAt = null,
            downloadExpiresAt = null,
            errorCode = null,
            errorMessage = null,
            estimatedFrames = null,
            estimatedDurationSeconds = null,
            width = null,
            height = null,
            progress = null,
        )
        jobs.insert(job)
        log.atInfo().addKeyValue("jobId", job.id).log("Reserved a job for {} bytes", job.size)
        job
    }

    /** A random version 4 UUID drawn from [SecureRandom]. */
    private fun newId(): UUID {
        val bytes = ByteArray(16).also(random::nextBytes)
        bytes[6] = (bytes[6].toInt() and 0x0f or 0x40).toByte()
        bytes[8] = (bytes[8].toInt() and 0x3f or 0x80).toByte()
        val buffer = java.nio.ByteBuffer.wrap(bytes)
        return UUID(buffer.getLong(), buffer.getLong())
    }

    private companion object {
        const val RETRY_AFTER_SECONDS = 60L
    }
}
