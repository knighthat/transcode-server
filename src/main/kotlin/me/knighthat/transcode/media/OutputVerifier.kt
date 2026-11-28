package me.knighthat.transcode.media

import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.job.ErrorCode
import me.knighthat.transcode.pipeline.PipelineFailure
import me.knighthat.transcode.pipeline.PipelineInterrupted
import org.springframework.stereotype.Component
import java.nio.file.Path
import kotlin.math.abs

/** Probes a finished file and compares it with the source. ffmpeg can lose things without reporting it. */
@Component
class OutputVerifier(
    private val ffprobe: Ffprobe,
    private val scanner: PacketScanner,
    private val properties: TranscodeProperties,
) {
    fun verify(output: Path, plan: Plan, expected: Expectation, cancellation: Cancellation? = null) {
        val (info, scan) = try {
            val info = ffprobe.probe(output, OUTPUT_FORMATS)
            val video = info.mainVideo ?: mismatch("The output has no video stream.")
            info to scanner.scan(output, info, video.index, OUTPUT_FORMATS, cancellation)
        } catch (e: ProbeException) {
            if (cancellation?.isCancelled == true) throw PipelineInterrupted()
            mismatch("The output cannot be read.", e.log)
        }

        checkStreams(info, plan)
        checkTiming(info, scan, expected)
        if (plan.keep) checkMetadata(info, plan)
    }

    private fun checkTiming(info: MediaInfo, scan: PacketScan, expected: Expectation) {
        val video = scan.video
        if (video.count != expected.videoFrames || video.untimed > 0) {
            mismatch("The output has ${video.count} video frames, the source has ${expected.videoFrames}.")
        }
        val span = video.micros(video.pts.max()) - video.micros(video.pts.min())
        val drift = abs(span - expected.videoSpanMicros)
        if (drift > properties.timestampToleranceMs * 1000) {
            mismatch("The last video frame is off by ${drift / 1000.0} ms.")
        }
        info.audio.zip(expected.audioDurationsMicros).forEachIndexed { position, (stream, duration) ->
            val actual = scan.extents[stream.index]?.durationMicros ?: 0
            if (abs(actual - duration) > properties.durationToleranceMs * 1000) {
                mismatch(
                    "Audio stream ${position + 1} lasts ${actual / 1e6} s in the output and ${duration / 1e6} s " +
                        "in the source.",
                )
            }
        }
    }

    private fun checkStreams(info: MediaInfo, plan: Plan) {
        val output = info.streams.filterNot { Planner.isChapterTrack(it, info) }
        fun planned(kind: StreamKind) = plan.streams.count { it.kind == kind }

        val audio = output.count { it.type == "audio" }
        if (audio != planned(StreamKind.AUDIO)) {
            mismatch("The output has $audio audio streams instead of ${planned(StreamKind.AUDIO)}.")
        }
        val expected = mapOf(
            "video" to 1 + planned(StreamKind.VIDEO),
            "cover art" to plan.covers.size,
            "subtitle" to planned(StreamKind.SUBTITLE),
            "attachment" to planned(StreamKind.ATTACHMENT),
            "data" to 0,
        )
        val actual = output.groupingBy { if (it.isAttachedPicture) "cover art" else it.type }.eachCount()
        expected.forEach { (type, count) ->
            val found = actual[type] ?: 0
            if (found != count) {
                val message = "The output has $found $type streams instead of $count."
                if (plan.keep) lost(message) else mismatch(message)
            }
        }
        if (!plan.keep && info.chapters.isNotEmpty()) mismatch("The output has chapters that should be gone.")
    }

    private fun checkMetadata(info: MediaInfo, plan: Plan) {
        if (info.chapters.size != plan.chapters.size) {
            lost("The output has ${info.chapters.size} chapters instead of ${plan.chapters.size}.")
        }
        plan.chapters.zip(info.chapters).forEach { (source, result) ->
            val title = source.tags.ignoringCase("title")
            if (title != null && result.tags.ignoringCase("title") != title) lost("A chapter title was lost.")
        }
        plan.globalTags.forEach { (key, value) ->
            if (!sameText(info.tags.ignoringCase(key), value)) {
                lost("The ${plan.container.wireName} container lost the tag \"$key\".")
            }
        }
        // Streams come out in the order they were mapped; cover art is checked by count only.
        val output = info.streams.filterNot { Planner.isChapterTrack(it, info) || it.isAttachedPicture }
        val planned = listOf(plan.videoTags) + plan.streams.map { it.tags }
        planned.zip(output).forEachIndexed { position, (tags, stream) ->
            val language = tags.ignoringCase("language")
            if (language != null && language != "und" && stream.tag("language") != language) {
                lost("The language of output stream $position was lost.")
            }
            val title = tags.ignoringCase("title")
            if (title != null && !sameText(stream.tag("title") ?: stream.tag("name"), title)) {
                lost("The title of output stream $position was lost.")
            }
        }
    }

    private fun sameText(actual: String?, expected: String): Boolean =
        actual != null && actual.replace("\r", "") == expected.replace("\r", "")

    private fun Map<String, String>.ignoringCase(key: String): String? =
        entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value

    private fun mismatch(message: String, log: String? = null): Nothing =
        throw PipelineFailure(ErrorCode.MERGE_VERIFICATION_FAILED, message, log)

    private fun lost(message: String): Nothing = throw PipelineFailure(ErrorCode.KEEP_STREAMS_UNSUPPORTED, message)

    private companion object {
        /** The demuxers of the containers this service writes, whatever INPUT_FORMATS allows for uploads. */
        val OUTPUT_FORMATS = listOf("mov", "matroska")
    }
}
