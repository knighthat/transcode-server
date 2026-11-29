package me.knighthat.transcode.upload

import jakarta.annotation.PreDestroy
import me.knighthat.transcode.codec.CodecRegistry
import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.job.Database
import me.knighthat.transcode.job.ErrorCode
import me.knighthat.transcode.job.Job
import me.knighthat.transcode.job.JobLifecycle
import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.media.Ffprobe
import me.knighthat.transcode.media.PacketScanner
import me.knighthat.transcode.media.ProbeException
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

/**
 * Checks size and SHA-256 of complete uploads on a small executor of its own, then decides whether the video
 * needs encoding at all.
 */
@Service
class VerificationService(
    private val db: Database,
    private val jobs: JobRepository,
    private val registry: CodecRegistry,
    private val ffprobe: Ffprobe,
    private val scanner: PacketScanner,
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
        val matches = videoMatches(job, file)
        // One transaction: the runner must never see the job queued before it knows how to process it.
        val queued = db.write {
            if (matches) jobs.markVideoMatches(id)
            jobs.transition(id, JobStatus.VERIFYING, JobStatus.QUEUED)
        }
        if (queued) {
            log.atInfo().addKeyValue("jobId", id).log("Upload verified")
            if (matches) log.atInfo().addKeyValue("jobId", id).log("Video is already in the requested codec")
            events.publishEvent(JobQueued(id))
        }
    }

    /** Whether the video can be copied because it already is what the requested encoder would produce. */
    private fun videoMatches(job: Job, file: Path): Boolean {
        if (job.output.force || job.output.copiesVideo) return false
        val wanted = registry.video[job.output.videoCodec]?.outputCodec ?: return false
        return try {
            val info = ffprobe.probe(file)
            val video = info.mainVideo?.takeIf { it.codec == wanted } ?: return false
            // Frames an edit list hides could show up in a copy; an encode leaves them out.
            scanner.scan(file, info, video.index).video.discard.none { it }
        } catch (e: ProbeException) {
            // The job is queued all the same: the pipeline probes again and reports what is wrong.
            false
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
