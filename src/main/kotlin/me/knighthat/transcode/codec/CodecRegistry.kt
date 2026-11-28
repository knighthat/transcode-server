package me.knighthat.transcode.codec

import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.media.ProcessRunner
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.Duration

data class VideoEncoder(
    /** ffmpeg encoder name, which is also the name used in the API. */
    val encoder: String,
    /** ffprobe codec name of what it produces. */
    val outputCodec: String,
    val presets: List<String>,
    val crfRange: IntRange,
    val pixelFormats: Set<String>,
)

data class AudioEncoder(val encoder: String, val outputCodec: String)

/** The server-side allowlist intersected with the encoders the local ffmpeg actually has. */
@Component
class CodecRegistry(properties: TranscodeProperties, runner: ProcessRunner) {

    final val video: Map<String, VideoEncoder>
    final val audio: Map<String, AudioEncoder>

    init {
        val available = encoderNames(query(runner, properties, "-encoders"))
        video = videoEncoders(runner, properties, available)
        audio = listOf(AudioEncoder("aac", "aac"), AudioEncoder("libopus", "opus"))
            .filter { it.encoder in available }
            .associateBy { it.encoder }

        val log = LoggerFactory.getLogger(CodecRegistry::class.java)
        log.info("Codec registry: video={} audio={}", video.keys, audio.keys)
        if (video.isEmpty()) log.warn("ffmpeg has no allowed video encoder; only video copy will be accepted")
    }

    private fun videoEncoders(runner: ProcessRunner, properties: TranscodeProperties, available: Set<String>) =
        listOf("libx265")
            .filter { it in available }
            .associateWith { name ->
                VideoEncoder(
                    encoder = name,
                    outputCodec = "hevc",
                    presets = listOf("fast", "medium", "slow", "slower", "veryslow"),
                    crfRange = properties.x265CrfMin..properties.x265CrfMax,
                    pixelFormats = pixelFormats(query(runner, properties, "-h", "encoder=$name")),
                )
            }

    private fun query(runner: ProcessRunner, properties: TranscodeProperties, vararg args: String): List<String> {
        val lines = mutableListOf<String>()
        val result = runner.run(
            command = listOf(properties.ffmpegPath, "-nostdin", "-hide_banner") + args,
            hardTimeout = Duration.ofSeconds(properties.ffprobeTimeoutSeconds),
            onStdout = { lines.add(it) },
        )
        check(result.succeeded) { "Cannot run ${properties.ffmpegPath}: ${result.stderrTail}" }
        return lines
    }

    companion object {
        /** Parses `ffmpeg -encoders`: a legend, a dashed separator, then `<flags> <name> <description>`. */
        fun encoderNames(lines: List<String>): Set<String> =
            lines.dropWhile { !it.trim().startsWith("------") }
                .drop(1)
                .mapNotNull { it.trim().split(Regex("\\s+")).getOrNull(1) }
                .toSet()

        fun pixelFormats(helpLines: List<String>): Set<String> =
            helpLines.map { it.trim() }
                .firstOrNull { it.startsWith("Supported pixel formats:") }
                ?.substringAfter(':')?.trim()?.split(' ')?.toSet()
                ?: emptySet()
    }
}
