package me.knighthat.transcode.pipeline

import me.knighthat.transcode.job.ErrorCode
import me.knighthat.transcode.job.Job
import me.knighthat.transcode.media.Cancellation
import me.knighthat.transcode.media.Expectation
import me.knighthat.transcode.media.Ffmpeg
import me.knighthat.transcode.media.Ffprobe
import me.knighthat.transcode.media.MediaInfo
import me.knighthat.transcode.media.MetadataFile
import me.knighthat.transcode.media.PacketScan
import me.knighthat.transcode.media.PacketScanner
import me.knighthat.transcode.media.Plan
import me.knighthat.transcode.media.Planner
import me.knighthat.transcode.media.ProbeException
import me.knighthat.transcode.storage.Storage
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path

class PreparedSource(
    val file: Path,
    val info: MediaInfo,
    val plan: Plan,
    val scan: PacketScan,
    val expectation: Expectation,
)

/** The files in a job's work directory that the final mux needs besides the media. */
class SideFiles(val metadata: Path?, val covers: List<Path>)

/** The first step of both pipelines: look at the upload, decide what to do and measure the source. */
@Component
class Preparation(
    private val ffprobe: Ffprobe,
    private val scanner: PacketScanner,
    private val planner: Planner,
    private val ffmpeg: Ffmpeg,
    private val storage: Storage,
) {
    fun prepare(job: Job, cancellation: Cancellation): PreparedSource {
        val file = storage.upload(job.id)
        if (!Files.isRegularFile(file)) {
            throw PipelineFailure(ErrorCode.INTERNAL, "The uploaded file is no longer available.")
        }
        try {
            val info = ffprobe.probe(file)
            val planned = planner.plan(info, job.output)
            val scan = scanner.scan(file, info, planned.videoIndex, cancellation = cancellation)
            if (cancellation.isCancelled) throw PipelineInterrupted()
            if (scan.video.count == 0 || scan.video.untimed > 0) {
                throw PipelineFailure(
                    ErrorCode.UNSUPPORTED_INPUT, "Not every video frame of the input has a timestamp.",
                )
            }
            val plan = planner.encodeTrimmed(planned, job.output, scan.hiddenMicros)
            return PreparedSource(file, info, plan, scan, Expectation.of(plan, scan))
        } catch (e: ProbeException) {
            if (cancellation.isCancelled) throw PipelineInterrupted()
            val code = if (e.timedOut) ErrorCode.TIMEOUT else ErrorCode.UNSUPPORTED_INPUT
            throw PipelineFailure(code, "The input could not be read as a media file.", e.log)
        }
    }

    /** Writes the metadata file and extracts cover images into [directory]. */
    fun sideFiles(source: PreparedSource, directory: Path, cancellation: Cancellation): SideFiles {
        val plan = source.plan
        if (!plan.keep) return SideFiles(null, emptyList())
        val metadata = directory.resolve("metadata.ffmeta")
        Files.writeString(metadata, MetadataFile.render(plan, source.info.startMicros))
        val covers = plan.covers.mapIndexed { index, cover ->
            val target = directory.resolve("cover$index.${cover.extension}")
            ffmpeg.run(
                ffmpeg.input(source.file) + listOf(
                    "-map", "0:${cover.sourceIndex}", "-c", "copy", "-frames:v", "1", "-f", "image2", "-update", "1",
                    target.toString(),
                ),
                cancellation = cancellation,
            )
            target
        }
        return SideFiles(metadata, covers)
    }
}
