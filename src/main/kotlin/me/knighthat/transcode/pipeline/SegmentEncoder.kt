package me.knighthat.transcode.pipeline

import me.knighthat.transcode.codec.VideoCodec
import me.knighthat.transcode.config.EncodingLayout
import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.job.ErrorCode
import me.knighthat.transcode.job.Eta
import me.knighthat.transcode.job.Job
import me.knighthat.transcode.job.Segment
import me.knighthat.transcode.job.SegmentRepository
import me.knighthat.transcode.job.ThroughputRepository
import me.knighthat.transcode.media.Cancellation
import me.knighthat.transcode.media.Ffmpeg
import me.knighthat.transcode.media.PacketCounter
import me.knighthat.transcode.storage.Storage
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration

/** Encodes one video segment, keeping every frame and its timestamp. */
@Component
class SegmentEncoder(
    private val ffmpeg: Ffmpeg,
    private val counter: PacketCounter,
    private val segments: SegmentRepository,
    private val throughput: ThroughputRepository,
    private val storage: Storage,
    private val properties: TranscodeProperties,
    private val layout: EncodingLayout,
) {
    fun encode(job: Job, state: PipelineState, segment: Segment, cancellation: Cancellation) {
        val directory = storage.workDirectory(job.id)
        val source = directory.resolve(segment.sourceName)
        val target = directory.resolve(segment.outputName)
        val temporary = directory.resolve("${segment.outputName}.tmp")

        var reported = 0L
        val started = System.nanoTime()
        val limit = timeLimit(segment.frames, Duration.ofSeconds(properties.ffmpegTimeoutSeconds))
        val command = arguments(job, state, segment, source, temporary)
        ffmpeg.run(command, cancellation = cancellation, hardTimeout = limit) { progress ->
            val now = System.nanoTime()
            if (now - reported >= PROGRESS_INTERVAL_NANOS) {
                reported = now
                segments.updateProgress(segment, progress.frame)
            }
        }
        val seconds = (System.nanoTime() - started) / 1e9

        val frames = counter.videoPackets(temporary, "mov", cancellation)
        if (frames != segment.frames) {
            throw PipelineFailure(
                ErrorCode.ENCODE_FAILED, "Segment ${segment.index} came out with $frames frames, not ${segment.frames}.",
            )
        }
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE)
        val fps = segment.frames / seconds
        segments.markDone(segment, fps, Files.size(target))
        Files.deleteIfExists(source)

        // The last few frames of a file say little about speed: start-up time dominates them.
        if (segment.frames >= MIN_FRAMES_FOR_THROUGHPUT) {
            val bucket = Eta.resolutionBucket(state.plan.width, state.plan.height)
            throughput.record(job.output.videoCodec, job.output.preset!!, bucket, fps)
        }
    }

    private fun arguments(job: Job, state: PipelineState, segment: Segment, source: Path, target: Path): List<String> {
        val threads = layout.threadsPerSegment
        val codec = VideoCodec.fromEncoder(job.output.videoCodec)
            ?: throw PipelineFailure(ErrorCode.INTERNAL, "${job.output.videoCodec} is not a known encoder.")
        val filters = buildList {
            if (segment.skipHead > 0 || segment.skipTail > 0) {
                add("select=gte(n\\,${segment.skipHead})*lt(n\\,${segment.skipHead + segment.frames})")
            }
            add("setpts=PTS-STARTPTS")
        }
        // -noautorotate: the stored picture stays as it is, and the merge re-applies the rotation.
        return listOf("-filter_threads", "1") +
            ffmpeg.input(source, listOf("nut"), listOf("-noautorotate", "-threads", "$threads")) +
            listOf("-map", "0:v:0", "-an", "-sn", "-dn", "-vf", filters.joinToString(",")) +
            codec.arguments(job.output.preset!!, job.output.crf!!, threads, state.frameRate) +
            listOf(
                "-pix_fmt", state.plan.pixelFormat!!,
                "-fps_mode", "passthrough", "-enc_time_base:v", "demux",
                "-map_metadata", "-1", "-f", "mp4", target.toString(),
            )
    }

    companion object {
        private const val PROGRESS_INTERVAL_NANOS = 1_000_000_000L
        private const val MIN_FRAMES_FOR_THROUGHPUT = 60
        private const val SECONDS_PER_FRAME_LIMIT = 20L

        /**
         * A segment is as long as the source's keyframes make it, possibly the whole file. So the configured
         * limit is only the minimum: a long segment gets as long as it needs at 0.05 frames per second.
         */
        fun timeLimit(frames: Int, configured: Duration): Duration =
            maxOf(configured, Duration.ofSeconds(frames * SECONDS_PER_FRAME_LIMIT))
    }
}
