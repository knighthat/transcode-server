package me.knighthat.transcode.media

import me.knighthat.transcode.config.TranscodeProperties
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Duration

data class Rational(val numerator: Long, val denominator: Long) {
    fun toDouble(): Double = numerator.toDouble() / denominator

    companion object {
        /** Parses ffprobe's `num/den`; zero or unknown rates give `null`. */
        fun parse(text: String?): Rational? {
            val parts = text?.split('/') ?: return null
            val numerator = parts.getOrNull(0)?.toLongOrNull() ?: return null
            val denominator = parts.getOrNull(1)?.toLongOrNull() ?: return null
            return if (numerator > 0 && denominator > 0) Rational(numerator, denominator) else null
        }
    }
}

data class StreamInfo(
    val index: Int,
    val type: String,
    val codec: String,
    val codecTag: String = "",
    val pixelFormat: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val averageFrameRate: Rational? = null,
    val frameCount: Long? = null,
    val timeBase: Rational? = null,
    val dispositions: Set<String> = emptySet(),
    val tags: Map<String, String> = emptyMap(),
    /** Display-matrix rotation in degrees, if the stream carries one. */
    val rotation: Int? = null,
) {
    val isAttachedPicture: Boolean get() = "attached_pic" in dispositions

    /** Tag lookup ignoring case: Matroska upper-cases keys that MP4 writes in lower case. */
    fun tag(name: String): String? = tags.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

data class Chapter(val startMicros: Long, val endMicros: Long, val tags: Map<String, String>)

data class MediaInfo(
    val startMicros: Long,
    val durationMicros: Long?,
    val streams: List<StreamInfo>,
    val chapters: List<Chapter>,
    val tags: Map<String, String>,
) {
    /** The main video stream: the first one that is not cover art. */
    val mainVideo: StreamInfo? get() = streams.firstOrNull { it.type == "video" && !it.isAttachedPicture }

    val audio: List<StreamInfo> get() = streams.filter { it.type == "audio" }
}

/** ffprobe could not read the file. */
class ProbeException(val timedOut: Boolean, val log: String) :
    RuntimeException(if (timedOut) "ffprobe timed out" else "ffprobe cannot read the file")

@Component
class Ffprobe(
    private val properties: TranscodeProperties,
    private val binaries: FfmpegBinaries,
    private val runner: ProcessRunner,
    private val mapper: ObjectMapper,
) {
    fun probe(file: Path, formats: List<String> = properties.inputFormats): MediaInfo {
        val json = StringBuilder()
        val options = listOf("-show_format", "-show_streams", "-show_chapters", "-of", "json")
        val result = run(file, options, formats) {
            check(json.length < MAX_JSON_CHARS) { "ffprobe output is implausibly large" }
            json.append(it).append('\n')
        }
        if (!result.succeeded) throw ProbeException(result.outcome == Outcome.TIMED_OUT, result.stderrTail)
        return parse(mapper.readTree(json.toString()))
    }

    /** Runs ffprobe on an untrusted file, restricted to local files and the allowed demuxers. */
    fun run(
        file: Path,
        options: List<String>,
        formats: List<String> = properties.inputFormats,
        timeout: Duration = Duration.ofSeconds(properties.ffprobeTimeoutSeconds),
        cancellation: Cancellation? = null,
        onLine: (String) -> Unit,
    ): ProcessResult = runner.run(
        command = listOf(
            binaries.ffprobe, "-v", "error", "-protocol_whitelist", "file",
            "-format_whitelist", formats.joinToString(","),
        ) + options + listOf("-i", file.toString()),
        hardTimeout = timeout,
        cancellation = cancellation,
        onStdout = onLine,
    )

    private fun parse(root: JsonNode): MediaInfo {
        val format = root.path("format")
        return MediaInfo(
            startMicros = micros(format.path("start_time").textOrNull()) ?: 0,
            durationMicros = micros(format.path("duration").textOrNull()),
            streams = root.path("streams").values().map(::stream),
            chapters = root.path("chapters").values().map {
                Chapter(
                    micros(it.path("start_time").textOrNull()) ?: 0,
                    micros(it.path("end_time").textOrNull()) ?: 0,
                    tags(it.path("tags")),
                )
            },
            tags = tags(format.path("tags")),
        )
    }

    private fun stream(node: JsonNode) = StreamInfo(
        index = node.path("index").asInt(0),
        type = node.path("codec_type").asString("unknown"),
        codec = node.path("codec_name").asString("unknown"),
        codecTag = node.path("codec_tag_string").asString(""),
        pixelFormat = node.path("pix_fmt").textOrNull(),
        width = node.path("width").asInt(0).takeIf { it > 0 },
        height = node.path("height").asInt(0).takeIf { it > 0 },
        averageFrameRate = Rational.parse(node.path("avg_frame_rate").textOrNull()),
        frameCount = node.path("nb_frames").textOrNull()?.toLongOrNull(),
        timeBase = Rational.parse(node.path("time_base").textOrNull()),
        dispositions = node.path("disposition").properties().filter { it.value.asInt(0) != 0 }.map { it.key }.toSet(),
        tags = tags(node.path("tags")),
        rotation = node.path("side_data_list").values().firstOrNull { it.has("rotation") }?.path("rotation")?.asInt(0),
    )

    private fun tags(node: JsonNode): Map<String, String> =
        node.properties().associate { it.key to it.value.asString("") }

    private fun JsonNode.textOrNull(): String? = asStringOpt().orElse(null)

    private fun micros(seconds: String?): Long? =
        seconds?.let { runCatching { BigDecimal(it).movePointRight(6).toLong() }.getOrNull() }

    private companion object {
        const val MAX_JSON_CHARS = 8 * 1024 * 1024
    }
}
