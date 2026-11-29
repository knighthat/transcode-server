package me.knighthat.transcode.pipeline

import me.knighthat.transcode.codec.Container
import me.knighthat.transcode.codec.ContainerMatrix
import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.job.Database
import me.knighthat.transcode.job.ErrorCode
import me.knighthat.transcode.job.Job
import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.job.Segment
import me.knighthat.transcode.job.SegmentRepository
import me.knighthat.transcode.job.SegmentStatus
import me.knighthat.transcode.media.Cancellation
import me.knighthat.transcode.media.Ffmpeg
import me.knighthat.transcode.media.OutputArguments
import me.knighthat.transcode.media.PacketCounter
import me.knighthat.transcode.media.SegmentSpec
import me.knighthat.transcode.media.Segmentation
import me.knighthat.transcode.media.StreamKind
import me.knighthat.transcode.storage.Storage
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path

/**
 * SPLITTING: cuts the video into segments, puts every other stream into the aux file and then gives up the
 * upload. Always starts from nothing, so it can simply be run again after a crash.
 */
@Component
class SplitStage(
    private val preparation: Preparation,
    private val ffmpeg: Ffmpeg,
    private val counter: PacketCounter,
    private val db: Database,
    private val jobs: JobRepository,
    private val segments: SegmentRepository,
    private val states: PipelineStateStore,
    private val storage: Storage,
    private val properties: TranscodeProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun run(job: Job, cancellation: Cancellation) {
        val directory = storage.workDirectory(job.id)
        segments.deleteAll(job.id)
        storage.deleteRecursively(directory)
        Files.createDirectories(directory)

        val source = preparation.prepare(job, cancellation)
        val video = source.scan.video
        if (!video.key.first()) unsupported("The video stream does not start with a keyframe.")
        if (!Segmentation.discardsOnlyAtEnds(video)) {
            unsupported("The input hides frames in the middle of the video, which cannot be preserved.")
        }
        val pieces = Segmentation.split(video, properties.segmentSeconds * 1_000_000L)

        splitVideo(source, pieces, directory, cancellation)
        val aux = writeAux(source, directory, job.output.audioBitrateKbps, cancellation)
        val side = preparation.sideFiles(source, directory, cancellation)

        // Final already: the merge only copies these into the output.
        val sideBytes = (listOfNotNull(aux) + side.covers).sumOf { Files.size(it) }

        val state = PipelineState(
            plan = source.plan,
            expectation = source.expectation,
            sourceStartMicros = source.info.startMicros,
            frameRate = Segmentation.nominalFrameRate(video),
            auxName = aux?.fileName?.toString(),
            metadataName = side.metadata?.fileName?.toString(),
            coverNames = side.covers.map { it.fileName.toString() },
        )
        db.write {
            segments.replaceAll(
                job.id,
                pieces.mapIndexed { index, piece ->
                    Segment(
                        jobId = job.id,
                        index = index,
                        status = SegmentStatus.PENDING,
                        attempt = 0,
                        sourceName = SegmentFiles.source(index),
                        outputName = SegmentFiles.output(index),
                        startMicros = piece.startMicros,
                        durationSeconds = piece.durationMicros / 1e6,
                        frames = piece.frames,
                        skipHead = piece.skipHead,
                        skipTail = piece.skipTail,
                    )
                },
            )
            states.save(job.id, state)
            jobs.saveSideBytes(job.id, sideBytes)
            jobs.transition(job.id, JobStatus.SPLITTING, JobStatus.TRANSCODING)
        }
        log.info("Split into {} segment(s)", pieces.size)
        // Only after the commit: a crash before it repeats the split, which needs the upload.
        Files.deleteIfExists(source.file)
    }

    private fun splitVideo(
        source: PreparedSource,
        pieces: List<SegmentSpec>,
        directory: Path,
        cancellation: Cancellation,
    ) {
        val cuts = pieces.drop(1).map { it.firstPacket }
        // Without a cut the segment muxer needs a duration that is never reached.
        val points = if (cuts.isEmpty()) {
            listOf("-segment_time", "1000000000")
        } else {
            listOf("-segment_frames", cuts.joinToString(","))
        }
        ffmpeg.run(
            ffmpeg.input(source.file) + listOf(
                "-map", "0:${source.plan.videoIndex}", "-c", "copy", "-f", "segment", "-segment_format", "nut",
                "-reset_timestamps", "1",
            ) + points + directory.resolve(SegmentFiles.SOURCE_PATTERN).toString(),
            cancellation = cancellation,
        )
        pieces.forEachIndexed { index, piece ->
            val file = directory.resolve(SegmentFiles.source(index))
            val found = if (Files.exists(file)) counter.videoPackets(file, "nut", cancellation) else 0
            if (found != piece.packets) {
                unsupported(
                    "The video stream could not be cut cleanly: segment $index has $found packets, " +
                        "not ${piece.packets}.",
                )
            }
        }
    }

    /** Audio and kept streams, on a timeline that starts where the source starts. */
    private fun writeAux(source: PreparedSource, directory: Path, bitrate: Int, cancellation: Cancellation): Path? {
        val streams = source.plan.streams
        if (streams.isEmpty()) return null
        val target = directory.resolve(SegmentFiles.AUX)
        val arguments = buildList {
            addAll(listOf("-copyts", "-start_at_zero"))
            addAll(ffmpeg.input(source.file))
            streams.forEach { addAll(listOf("-map", "0:${it.sourceIndex}")) }
            addAll(listOf("-c", "copy"))
            streams.forEachIndexed { index, stream ->
                val codec = when (stream.kind) {
                    // What the final container wants may not fit in Matroska (mov_text), so convert in two steps.
                    StreamKind.SUBTITLE -> ContainerMatrix.subtitleTarget(Container.MKV, stream.sourceCodec) ?: "copy"
                    else -> stream.target
                }
                if (codec != "copy") {
                    addAll(listOf("-c:$index", codec))
                    addAll(OutputArguments.encoderOptions(index, codec, bitrate))
                }
            }
            addAll(listOf("-f", "matroska", target.toString()))
        }
        ffmpeg.run(arguments, cancellation = cancellation)
        return target
    }

    private fun unsupported(message: String): Nothing =
        throw PipelineFailure(ErrorCode.UNSUPPORTED_INPUT, message)
}
