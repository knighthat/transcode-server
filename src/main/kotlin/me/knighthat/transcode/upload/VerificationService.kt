package me.knighthat.transcode.upload

import jakarta.annotation.PreDestroy
import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.job.ErrorCode
import me.knighthat.transcode.job.JobLifecycle
import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.storage.Storage
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Service
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A job passed verification and is waiting for its turn. */
data class JobQueued(val jobId: UUID)

/** Checks size and SHA-256 of complete uploads on a small executor of its own. */
@Service
class VerificationService(
    private val jobs: JobRepository,
    private val lifecycle: JobLifecycle,
    private val storage: Storage,
    private val events: ApplicationEventPublisher,
    properties: TranscodeProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val executor = Executors.newFixedThreadPool(
        properties.verifyConcurrency, Thread.ofPlatform().name("verify-", 1).daemon().factory(),
    )

    @EventListener
    fun onUploadCompleted(event: UploadCompleted) = submit(event.jobId)

    fun submit(id: UUID) {
        executor.execute {
            try {
                verify(id)
            } catch (e: InterruptedException) {
                // Shutting down; the job stays VERIFYING and is checked again after the restart.
            } catch (e: Exception) {
                log.atError().addKeyValue("jobId", id).setCause(e).log("Verification crashed")
                lifecycle.fail(id, ErrorCode.INTERNAL, "The upload could not be verified.", e.toString())
            }
        }
    }

    fun verify(id: UUID) {
        val job = jobs.find(id)?.takeIf { it.status == JobStatus.VERIFYING } ?: return
        val file = storage.upload(id)
        val size = Files.size(file)
        if (size != job.size) {
            lifecycle.fail(id, ErrorCode.SIZE_MISMATCH, "Received $size bytes, but ${job.size} were declared.")
            return
        }
        if (sha256(file) != job.sha256) {
            lifecycle.fail(id, ErrorCode.HASH_MISMATCH, "The SHA-256 of the upload differs from the declared one.")
            return
        }
        if (jobs.transition(id, JobStatus.VERIFYING, JobStatus.QUEUED)) {
            log.atInfo().addKeyValue("jobId", id).log("Upload verified")
            events.publishEvent(JobQueued(id))
        }
    }

    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileChannel.open(file, StandardOpenOption.READ).use { channel ->
            val buffer = ByteBuffer.allocateDirect(1024 * 1024)
            while (channel.read(buffer) >= 0) {
                digest.update(buffer.flip())
                buffer.clear()
                if (Thread.interrupted()) throw InterruptedException()
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    @PreDestroy
    fun shutdown() {
        executor.shutdownNow()
        executor.awaitTermination(5, TimeUnit.SECONDS)
    }
}
