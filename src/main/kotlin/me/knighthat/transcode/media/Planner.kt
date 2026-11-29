package me.knighthat.transcode.media

import me.knighthat.transcode.codec.CodecRegistry
import me.knighthat.transcode.codec.Container
import me.knighthat.transcode.codec.ContainerMatrix
import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.job.ErrorCode
import me.knighthat.transcode.job.OtherStreams
import me.knighthat.transcode.job.OutputSpec
import me.knighthat.transcode.pipeline.PipelineFailure
import org.springframework.stereotype.Component

/** Decides, stream by stream, what happens to the input. Never drops anything that was asked to be kept. */
@Component
class Planner(private val registry: CodecRegistry, private val properties: TranscodeProperties) {

    fun plan(info: MediaInfo, output: OutputSpec): Plan {
        val video = info.mainVideo ?: unsupported("The input has no video stream.")
        val width = video.width ?: unsupported("The video stream has no known resolution.")
        val height = video.height ?: unsupported("The video stream has no known resolution.")
        val container = output.container
        val keep = output.otherStreams == OtherStreams.KEEP

        var pixelFormat: String? = null
        val outputCodec = if (output.copiesVideo) {
            if (!ContainerMatrix.acceptsVideo(container, video.codec)) {
                copyImpossible("${video.codec} video cannot be copied into ${container.wireName}.")
            }
            video.codec
        } else {
            val encoder = registry.video[output.videoCodec] ?: unsupported("${output.videoCodec} is not available.")
            pixelFormat = encoderPixelFormat(video.pixelFormat, encoder.pixelFormats)
                ?: unsupported("The pixel format ${video.pixelFormat} cannot be preserved by ${encoder.encoder}.")
            encoder.outputCodec
        }

        val streams = info.audio.map { audio(it, output) }.toMutableList()
        val covers = mutableListOf<CoverArt>()
        if (keep) {
            for (stream in info.streams) {
                if (stream.index == video.index || stream.type == "audio") continue
                if (stream.isAttachedPicture) {
                    covers += cover(stream, container)
                } else if (!isChapterTrack(stream, info)) {
                    streams += other(stream, container)
                }
            }
        }

        return Plan(
            container = container,
            keep = keep,
            videoIndex = video.index,
            sourceVideoCodec = video.codec,
            outputVideoCodec = outputCodec,
            copyVideo = output.copiesVideo,
            pixelFormat = pixelFormat,
            width = width,
            height = height,
            rotation = video.rotation,
            videoTags = if (keep) MetadataFile.streamTags(video) else emptyMap(),
            streams = streams,
            covers = covers,
            globalTags = if (keep) MetadataFile.globalTags(info.tags) else emptyMap(),
            chapters = if (keep) info.chapters else emptyList(),
        )
    }

    /**
     * Gives up copying a matching audio stream of which an edit list hides more than the verifier tolerates: a
     * copy can lose the edit list and make that part audible. The encoder priming that ordinary files hide is
     * far shorter. A copy that the client asked for stays a copy.
     */
    fun encodeTrimmed(plan: Plan, output: OutputSpec, hiddenMicros: Map<Int, Long>): Plan {
        if (output.audioCodec == "copy") return plan
        val encoder = registry.audio.getValue(output.audioCodec).encoder
        return plan.copy(
            streams = plan.streams.map {
                val trimmed = (hiddenMicros[it.sourceIndex] ?: 0) > properties.durationToleranceMs * 1000
                if (it.kind == StreamKind.AUDIO && trimmed) it.copy(target = encoder) else it
            },
        )
    }

    private fun audio(stream: StreamInfo, output: OutputSpec): PlannedStream {
        val target = if (output.audioCodec == "copy") {
            if (!ContainerMatrix.acceptsAudio(output.container, stream.codec)) {
                copyImpossible("${stream.codec} audio cannot be copied into ${output.container.wireName}.")
            }
            "copy"
        } else {
            val encoder = registry.audio[output.audioCodec]
                ?: unsupported("${output.audioCodec} is not available.")
            // Decided per stream: one track may already match while another does not.
            if (!output.force && stream.codec == encoder.outputCodec) "copy" else encoder.encoder
        }
        val tags = if (output.otherStreams == OtherStreams.KEEP) MetadataFile.streamTags(stream) else emptyMap()
        return PlannedStream(stream.index, StreamKind.AUDIO, stream.codec, target, tags)
    }

    private fun other(stream: StreamInfo, container: Container): PlannedStream {
        val what = "Stream #${stream.index} (${stream.type}, ${stream.codec})"
        fun planned(kind: StreamKind, target: String) =
            PlannedStream(stream.index, kind, stream.codec, target, MetadataFile.streamTags(stream))
        fun refuse(): Nothing = keepImpossible("$what cannot be kept in ${container.wireName}.")

        return when (stream.type) {
            "subtitle" -> planned(
                StreamKind.SUBTITLE, ContainerMatrix.subtitleTarget(container, stream.codec) ?: refuse(),
            )
            "video" -> if (ContainerMatrix.acceptsVideo(container, stream.codec)) {
                planned(StreamKind.VIDEO, "copy")
            } else {
                refuse()
            }
            "attachment" -> if (ContainerMatrix.acceptsAttachments(container)) {
                planned(StreamKind.ATTACHMENT, "copy")
            } else {
                refuse()
            }
            else -> refuse()
        }
    }

    private fun cover(stream: StreamInfo, container: Container): CoverArt {
        val extension = when (stream.codec) {
            "png" -> "png"
            "mjpeg" -> "jpg"
            else -> null
        }
        if (extension == null || !ContainerMatrix.acceptsCoverArt(container)) {
            keepImpossible("Cover art (${stream.codec}) cannot be kept in ${container.wireName}.")
        }
        return CoverArt(stream.index, extension)
    }

    private fun unsupported(message: String): Nothing = throw PipelineFailure(ErrorCode.UNSUPPORTED_INPUT, message)

    private fun copyImpossible(message: String): Nothing =
        throw PipelineFailure(ErrorCode.COPY_NOT_POSSIBLE, message)

    private fun keepImpossible(message: String): Nothing =
        throw PipelineFailure(ErrorCode.KEEP_STREAMS_UNSUPPORTED, message)

    companion object {
        /** Semi-planar layouts that hold the same samples as a planar one the encoder accepts. */
        private val SAME_SAMPLES = mapOf(
            "nv12" to "yuv420p",
            "nv21" to "yuv420p",
            "nv16" to "yuv422p",
            "p010le" to "yuv420p10le",
            "p210le" to "yuv422p10le",
            "p012le" to "yuv420p12le",
        )

        /** The format to encode in without losing bit depth or chroma resolution, or `null`. */
        fun encoderPixelFormat(source: String?, supported: Set<String>): String? {
            if (source == null) return null
            return source.takeIf { it in supported } ?: SAME_SAMPLES[source]?.takeIf { it in supported }
        }

        /** MP4 stores chapter titles in a text track, which ffprobe lists as a data stream of its own. */
        fun isChapterTrack(stream: StreamInfo, info: MediaInfo): Boolean =
            stream.type == "data" && stream.codec == "bin_data" && stream.codecTag == "text" &&
                info.chapters.isNotEmpty()
    }
}
