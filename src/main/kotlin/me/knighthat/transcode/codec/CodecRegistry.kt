package me.knighthat.transcode.codec

import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.media.FfmpegBinaries
import me.knighthat.transcode.media.OutputArguments
import me.knighthat.transcode.media.ProcessRunner
import me.knighthat.transcode.media.Rational
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.Executors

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

/**
 * What this server can encode, found out at every start. The server-side allowlist is intersected with the
 * encoders the local ffmpeg lists, and every encoder, preset, pixel format and CRF limit is then proven by a
 * tiny test encode: a listed encoder can still fail, for example when its library lacks a bit depth.
 */
@Component
class CodecRegistry(
    private val properties: TranscodeProperties,
    private val binaries: FfmpegBinaries,
    private val runner: ProcessRunner,
) {

    final val video: Map<String, VideoEncoder>
    final val audio: Map<String, AudioEncoder>

    private val log = LoggerFactory.getLogger(CodecRegistry::class.java)

    init {
        val started = System.nanoTime()
        val available = encoderNames(query("-encoders"))
        val directory = Files.createTempDirectory("transcode-scan")
        try {
            video = VideoCodec.entries
                .filter { it.encoder in available }
                .mapNotNull { scan(it, directory) }
                .associateBy { it.encoder }
            audio = listOf(AudioEncoder("aac", "aac"), AudioEncoder("libopus", "opus"))
                .filter { it.encoder in available && works(it, directory) }
                .associateBy { it.encoder }
        } finally {
            directory.toFile().deleteRecursively()
        }

        video.values.forEach {
            log.info(
                "Video encoder {}: presets={} crf={} pixel formats={}",
                it.encoder, it.presets, it.crfRange, it.pixelFormats,
            )
        }
        log.info(
            "Codec scan took {} ms: video={} audio={}",
            (System.nanoTime() - started) / 1_000_000, video.keys, audio.keys,
        )
        if (video.isEmpty()) log.warn("ffmpeg has no usable video encoder; only video copy will be accepted")
    }

    /** `null` when nothing usable is left of the encoder. */
    private fun scan(codec: VideoCodec, directory: Path): VideoEncoder? {
        val listed = pixelFormats(query("-h", "encoder=${codec.encoder}"))
        val crfRange = codec.crfRange(properties)
        // Any preset can serve to test a pixel format; a fast one keeps the scan short.
        val quick = if (codec.candidatePresets.contains("ultrafast")) "ultrafast" else codec.candidatePresets.last()
        val formats = passing(listed.toList()) { works(codec, quick, crfRange.first, it, directory) }
        if (formats.isEmpty()) return reject(codec, "no pixel format could be encoded")
        val format = if ("yuv420p" in formats) "yuv420p" else formats.first()

        val presets = passing(codec.candidatePresets) { works(codec, it, crfRange.first, format, directory) }
        if (presets.isEmpty()) return reject(codec, "no preset could be encoded")
        if (!works(codec, presets.last(), crfRange.last, format, directory)) {
            return reject(codec, "CRF ${crfRange.last} is not accepted")
        }
        return VideoEncoder(codec.encoder, codec.outputCodec, presets, crfRange, formats.toSet())
    }

    private fun reject(codec: VideoCodec, reason: String): VideoEncoder? {
        log.warn("{} is listed by ffmpeg but not offered: {}", codec.encoder, reason)
        return null
    }

    /** The candidates for which [test] succeeds, in their original order; tests run side by side. */
    private fun passing(candidates: List<String>, test: (String) -> Boolean): List<String> {
        val parallel = Runtime.getRuntime().availableProcessors().coerceIn(1, MAX_PARALLEL_TESTS)
        return Executors.newFixedThreadPool(parallel).use { pool ->
            val results = pool.invokeAll(candidates.map { candidate -> Callable { test(candidate) } })
            candidates.filterIndexed { index, _ -> results[index].get() }
        }
    }

    private fun works(codec: VideoCodec, preset: String, crf: Int, pixelFormat: String, directory: Path): Boolean =
        testEncode(
            directory,
            listOf("-f", "lavfi", "-i", "testsrc2=size=128x128:rate=25", "-frames:v", "2", "-pix_fmt", pixelFormat) +
                codec.arguments(preset, crf, 1, Rational(25_000, 1000)),
        )

    private fun works(encoder: AudioEncoder, directory: Path): Boolean {
        val worked = testEncode(
            directory,
            listOf("-f", "lavfi", "-i", "sine=duration=0.2", "-c:a", encoder.encoder) +
                OutputArguments.encoderOptions(0, encoder.encoder, properties.defaultAudioBitrateKbps),
        )
        if (!worked) log.warn("{} is listed by ffmpeg but not offered: it cannot encode", encoder.encoder)
        return worked
    }

    private fun testEncode(directory: Path, arguments: List<String>): Boolean {
        val target = Files.createTempFile(directory, "test", ".mp4")
        val result = runner.run(
            command = listOf(binaries.ffmpeg, "-nostdin", "-hide_banner", "-v", "error", "-y") + arguments +
                listOf("-f", "mp4", target.toString()),
            hardTimeout = Duration.ofSeconds(properties.ffprobeTimeoutSeconds),
        )
        if (!result.succeeded) log.debug("Test encode {} failed: {}", arguments, result.stderrTail)
        Files.deleteIfExists(target)
        return result.succeeded
    }

    private fun query(vararg args: String): List<String> {
        val lines = mutableListOf<String>()
        val result = runner.run(
            command = listOf(binaries.ffmpeg, "-nostdin", "-hide_banner") + args,
            hardTimeout = Duration.ofSeconds(properties.ffprobeTimeoutSeconds),
            onStdout = { lines.add(it) },
        )
        check(result.succeeded) { "Cannot run ${binaries.ffmpeg}: ${result.stderrTail}" }
        return lines
    }

    companion object {
        private const val MAX_PARALLEL_TESTS = 8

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
