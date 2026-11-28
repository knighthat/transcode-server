package me.knighthat.transcode.pipeline

import me.knighthat.transcode.codec.Container
import me.knighthat.transcode.job.ErrorCode
import me.knighthat.transcode.job.Job
import me.knighthat.transcode.job.Segment
import me.knighthat.transcode.job.SegmentRepository
import me.knighthat.transcode.media.Cancellation
import me.knighthat.transcode.media.Ffmpeg
import me.knighthat.transcode.media.MappedStream
import me.knighthat.transcode.media.OutputArguments
import me.knighthat.transcode.media.StreamKind
import me.knighthat.transcode.storage.Storage
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path

/**
 * MERGING: joins the encoded segments, adds the aux streams without re-encoding and verifies the result. The
 * segments are only deleted once the job is FINISHED, so an interrupted merge can be repeated.
 */
@Component
class MergeStage(
    private val ffmpeg: Ffmpeg,
    private val segments: SegmentRepository,
    private val states: PipelineStateStore,
    private val completion: Completion,
    private val storage: Storage,
) {
    fun run(job: Job, cancellation: Cancellation) {
        val state = states.load(job.id)
        val plan = state.plan
        val directory = storage.workDirectory(job.id)
        val pieces = segments.list(job.id)

        val list = directory.resolve(SegmentFiles.CONCAT_LIST)
        Files.writeString(list, concatList(pieces))

        val arguments = buildList {
            // Timestamps are placed explicitly: video at its original offset, aux already relative to the start.
            add("-copyts")
            val offset = seconds(pieces.first().startMicros - state.sourceStartMicros)
            val videoOptions = buildList {
                addAll(listOf("-itsoffset", offset))
                plan.rotation?.let { addAll(listOf("-display_rotation:v:0", it.toString())) }
                addAll(listOf("-f", "concat"))
            }
            addAll(ffmpeg.input(list, listOf("concat", "mov"), videoOptions))
            var next = 1

            val auxInput = state.auxName?.let {
                addAll(ffmpeg.input(directory.resolve(it), listOf("matroska")))
                next++
            }
            val metadataInput = state.metadataName?.let {
                addAll(ffmpeg.input(directory.resolve(it), listOf("ffmetadata"), listOf("-f", "ffmetadata")))
                next++
            }
            val covers = state.coverNames.map(directory::resolve)
            var firstCover: Int? = null
            if (plan.container == Container.MP4) {
                covers.forEach {
                    addAll(ffmpeg.input(it, listOf("image2"), listOf("-f", "image2")))
                    if (firstCover == null) firstCover = next
                    next++
                }
            }

            val streams = plan.streams.mapIndexed { index, stream ->
                val toMovText = stream.kind == StreamKind.SUBTITLE && plan.container == Container.MP4
                MappedStream("$auxInput:$index", if (toMovText) "mov_text" else "copy")
            }
            addAll(
                OutputArguments.finalFile(
                    plan = plan,
                    videoSource = "0:v:0",
                    streams = streams,
                    metadataInput = metadataInput,
                    firstCoverInput = firstCover,
                    coverFiles = covers,
                    audioBitrateKbps = job.output.audioBitrateKbps,
                    target = storage.temporaryOutput(job.id, plan.container),
                ),
            )
        }
        ffmpeg.run(
            arguments,
            failure = { PipelineFailure(ErrorCode.ENCODE_FAILED, "The segments could not be merged.", it) },
            cancellation = cancellation,
        )
        completion.verifyAndFinish(job, plan, state.expectation, cancellation)
    }

    companion object {
        /**
         * An explicit duration per file, the distance to the next segment's first frame: durations derived
         * from the files themselves are not reliable for variable frame rates.
         */
        fun concatList(pieces: List<Segment>): String = buildString {
            appendLine("ffconcat version 1.0")
            pieces.forEachIndexed { index, piece ->
                appendLine("file '${piece.outputName}'")
                pieces.getOrNull(index + 1)?.let { appendLine("duration ${seconds(it.startMicros - piece.startMicros)}") }
            }
        }

        private fun seconds(micros: Long): String = BigDecimal.valueOf(micros, 6).toPlainString()
    }
}
