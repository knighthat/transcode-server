package me.knighthat.transcode.upload

import me.knighthat.transcode.api.ApiException
import me.knighthat.transcode.job.Database
import me.knighthat.transcode.job.Job
import me.knighthat.transcode.job.JobLifecycle
import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.media.Ffprobe
import me.knighthat.transcode.security.Purpose
import me.knighthat.transcode.security.SignedUrls
import me.knighthat.transcode.storage.Storage
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** All declared bytes have arrived; the file is waiting to be verified. */
data class UploadCompleted(val jobId: UUID)

@Service
class UploadService(
    private val db: Database,
    private val jobs: JobRepository,
    private val lifecycle: JobLifecycle,
    private val storage: Storage,
    private val signedUrls: SignedUrls,
    private val active: ActiveUploads,
    private val ffprobe: Ffprobe,
    private val events: ApplicationEventPublisher,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Checks the signed URL and the deadline, which every upload request has to pass. */
    fun authorize(id: UUID, expires: Long?, signature: String?): Job {
        val deadline = expires?.let { runCatching { Instant.ofEpochSecond(it) }.getOrNull() }
        if (deadline == null || signature == null || !signedUrls.isValid(id, deadline, Purpose.UPLOAD, signature)) {
            throw ApiException.forbidden("The upload URL signature is missing or invalid.")
        }
        if (!clock.instant().isBefore(deadline)) {
            // Apply the expiry now, so the partial file does not wait for the sweeper.
            lifecycle.current(id)
            throw expired(deadline)
        }
        val job = jobs.find(id) ?: throw ApiException.notFound("This upload no longer exists.")
        if (job.uploadExpiresAt != deadline) {
            throw ApiException.forbidden("The upload URL does not match this job.")
        }
        if (job.status == JobStatus.EXPIRED) throw expired(deadline)
        return job
    }

    /**
     * Appends [body] at [offset]. Returns the job afterwards: its status is VERIFYING once the last byte is
     * in. Whatever arrived before a dropped connection is kept, so that the client can resume.
     */
    fun append(id: UUID, expires: Long?, signature: String?, offset: Long, length: Long, body: InputStream): Job {
        // Checked once outside the transaction below, whose rollback would undo an expiry applied here.
        authorize(id, expires, signature)
        // Under the write lock, so that expiry cannot slip in between the check and the registration.
        val job = db.write {
            val job = authorize(id, expires, signature)
            if (job.status !in JobStatus.UPLOADABLE) {
                throw ApiException.conflict("The job is ${job.status}; it no longer accepts upload data.")
            }
            if (!active.tryStart(id)) throw ApiException.conflict("Another upload request for this job is in progress.")
            job
        }
        try {
            if (offset != job.receivedBytes) throw offsetMismatch(offset, job.receivedBytes)
            if (length > job.size - offset) throw tooLarge(job.size)
            val received = write(job, offset, body)
            if (received == job.size) complete(job)
        } finally {
            active.finish(id)
        }
        return jobs.find(id)!!
    }

    private fun write(job: Job, offset: Long, body: InputStream): Long {
        val path = storage.partialUpload(job.id)
        FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { file ->
            if (file.size() < offset) {
                // Bytes we had accounted for are gone (for instance after a power cut): resume from what exists.
                jobs.updateReceived(job.id, file.size())
                throw offsetMismatch(offset, file.size())
            }
            // Discard anything past the recorded offset, left over from a request that was cut off by a crash.
            file.truncate(offset)
            file.position(offset)

            val buffer = ByteArray(BUFFER_BYTES)
            var received = offset
            var checkpoint = offset
            while (true) {
                val read = try {
                    body.read(buffer)
                } catch (e: IOException) {
                    persist(job.id, file, received)
                    log.atInfo().addKeyValue("jobId", job.id).log("Upload interrupted after {} bytes", received)
                    throw ApiException.badRequest("The upload was interrupted; resume from the current offset.")
                }
                if (read < 0) break
                if (read > job.size - received) {
                    // Nothing of an oversized request is kept.
                    file.truncate(offset)
                    persist(job.id, file, offset)
                    throw tooLarge(job.size)
                }
                val chunk = ByteBuffer.wrap(buffer, 0, read)
                while (chunk.hasRemaining()) file.write(chunk)
                val first = received == 0L && read > 0
                received += read
                if (first || received - checkpoint >= CHECKPOINT_BYTES) {
                    persist(job.id, file, received)
                    checkpoint = received
                }
            }
            persist(job.id, file, received)
            return received
        }
    }

    /** Data reaches the disk before the database claims to have it. */
    private fun persist(id: UUID, file: FileChannel, received: Long) {
        file.force(false)
        jobs.updateReceived(id, received)
    }

    private fun complete(job: Job) {
        val upload = storage.upload(job.id)
        Files.move(storage.partialUpload(job.id), upload, StandardCopyOption.ATOMIC_MOVE)
        jobs.markUploaded(job.id, job.size, clock.instant())
        log.atInfo().addKeyValue("jobId", job.id).log("Upload complete")
        estimate(job.id)
        events.publishEvent(UploadCompleted(job.id))
    }

    /** A quick look at the file so that the completion response can carry an ETA. Failure only costs the ETA. */
    private fun estimate(id: UUID) {
        runCatching {
            val info = ffprobe.probe(storage.upload(id))
            val video = info.mainVideo ?: return
            val duration = info.durationMicros?.let { it / 1_000_000.0 }
            val frames = video.frameCount
                ?: video.averageFrameRate?.let { rate -> duration?.let { (it * rate.toDouble()).toLong() } }
            jobs.updateEstimate(id, frames, duration, video.width, video.height)
        }.onFailure { log.atDebug().addKeyValue("jobId", id).log("No estimate: {}", it.message) }
    }

    private fun expired(deadline: Instant) = ApiException.gone("The upload deadline $deadline has passed.")

    private fun offsetMismatch(offered: Long, expected: Long) = ApiException.conflict(
        "Upload-Offset $offered does not match the current offset $expected.",
        mapOf("Upload-Offset" to expected.toString()),
    )

    private fun tooLarge(size: Long) =
        ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "The upload would exceed the declared size of $size bytes.")

    private companion object {
        const val BUFFER_BYTES = 256 * 1024
        const val CHECKPOINT_BYTES = 64L * 1024 * 1024
    }
}
