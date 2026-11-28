package me.knighthat.transcode.pipeline

import me.knighthat.transcode.codec.Container
import me.knighthat.transcode.job.ErrorCode
import me.knighthat.transcode.job.Job
import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.media.Cancellation
import me.knighthat.transcode.media.Ffmpeg
import me.knighthat.transcode.media.MappedStream
import me.knighthat.transcode.media.OutputArguments
import me.knighthat.transcode.storage.Storage
import org.springframework.stereotype.Component
import java.nio.file.Files

/** `video.codec = copy`: one remux straight from the upload to the output. */
@Component
class CopyPipeline(
    private val preparation: Preparation,
    private val ffmpeg: Ffmpeg,
    private val completion: Completion,
    private val jobs: JobRepository,
    private val storage: Storage,
) {
    fun run(job: Job, cancellation: Cancellation) {
        val directory = storage.workDirectory(job.id)
        storage.deleteRecursively(directory)
        Files.createDirectories(directory)

        val source = preparation.prepare(job, cancellation)
        val plan = source.plan
        val side = preparation.sideFiles(source, directory, cancellation)

        val inputs = ffmpeg.input(source.file).toMutableList()
        var next = 1
        val metadataInput = side.metadata?.let {
            inputs += ffmpeg.input(it, listOf("ffmetadata"), listOf("-f", "ffmetadata"))
            next++
        }
        var firstCover: Int? = null
        if (plan.container == Container.MP4) {
            side.covers.forEach {
                inputs += ffmpeg.input(it, listOf("image2"), listOf("-f", "image2"))
                if (firstCover == null) firstCover = next
                next++
            }
        }

        val target = storage.temporaryOutput(job.id, plan.container)
        val arguments = OutputArguments.finalFile(
            plan = plan,
            videoSource = "0:${plan.videoIndex}",
            streams = plan.streams.map { MappedStream("0:${it.sourceIndex}", it.target) },
            metadataInput = metadataInput,
            firstCoverInput = firstCover,
            coverFiles = side.covers,
            audioBitrateKbps = job.output.audioBitrateKbps,
            target = target,
        )

        val duration = source.info.durationMicros
        var reported = 0L
        ffmpeg.run(inputs + arguments, failure = ::remuxFailure, cancellation = cancellation) { progress ->
            val now = System.nanoTime()
            if (duration != null && duration > 0 && now - reported >= PROGRESS_INTERVAL_NANOS) {
                reported = now
                jobs.updateProgress(job.id, (progress.outTimeMicros.toDouble() / duration).coerceIn(0.0, 1.0))
            }
        }
        completion.verifyAndFinish(job, plan, source.expectation, cancellation)
    }

    private fun remuxFailure(log: String): PipelineFailure =
        if ("not currently supported in container" in log || "Could not find tag for codec" in log) {
            PipelineFailure(ErrorCode.COPY_NOT_POSSIBLE, "A stream cannot be copied into this container.", log)
        } else {
            PipelineFailure(ErrorCode.ENCODE_FAILED, "ffmpeg could not remux the file.", log)
        }

    private companion object {
        const val PROGRESS_INTERVAL_NANOS = 1_000_000_000L
    }
}
