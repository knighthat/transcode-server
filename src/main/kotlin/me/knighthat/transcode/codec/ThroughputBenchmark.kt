package me.knighthat.transcode.codec

import me.knighthat.transcode.config.EncodingLayout
import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.job.Throughput
import me.knighthat.transcode.job.ThroughputRepository
import me.knighthat.transcode.media.FfmpegBinaries
import me.knighthat.transcode.media.Outcome
import me.knighthat.transcode.media.ProcessRunner
import me.knighthat.transcode.media.Rational
import org.slf4j.LoggerFactory
import org.springframework.context.SmartLifecycle
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Measures how fast this server encodes, for ETA estimates. It runs before the web server starts, and only
 * when ffmpeg, the processors, the layout or the offered presets differ from those of the last benchmark.
 * Real jobs keep refining the values afterwards.
 */
@Component
class ThroughputBenchmark(
    private val registry: CodecRegistry,
    private val layout: EncodingLayout,
    private val throughput: ThroughputRepository,
    private val runner: ProcessRunner,
    private val properties: TranscodeProperties,
    private val binaries: FfmpegBinaries,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile
    private var started = false

    override fun start() {
        if (properties.benchmarkEnabled) benchmarkIfChanged()
        started = true
    }

    override fun stop() {
        started = false
    }

    override fun isRunning(): Boolean = started

    /** Before recovery and the web server, so that nothing else competes for the processors. */
    override fun getPhase(): Int = -1

    private fun benchmarkIfChanged() {
        val fingerprint = fingerprint()
        if (throughput.benchmarkFingerprint() == fingerprint) {
            log.info("Encoding speed was already measured on this setup")
            return
        }
        val presets = registry.video.values.flatMap { encoder -> encoder.presets.map { encoder to it } }
        log.info("Measuring encoding speed for {} presets; the service starts afterwards", presets.size)
        val began = System.nanoTime()
        val directory = Files.createTempDirectory("transcode-benchmark")
        try {
            val clip = clip(directory) ?: return
            val measurements = mutableListOf<Throughput>()
            for ((encoder, preset) in presets) {
                val fps = measure(encoder, preset, clip) ?: continue
                log.info("{} {}: {} fps per segment at 720p", encoder.encoder, preset, "%.2f".format(fps))
                measurements += atAllResolutions(encoder.encoder, preset, fps)
            }
            throughput.replaceAll(measurements, fingerprint)
            log.info("Benchmark took {} s", (System.nanoTime() - began) / 1_000_000_000)
        } catch (e: Interrupted) {
            log.info("Benchmark interrupted; it is repeated at the next start")
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    /** Noisy moving test material, stored uncompressed so that producing it costs the measured runs nothing. */
    private fun clip(directory: Path): Path? {
        val target = directory.resolve("clip.nut")
        val succeeded = ffmpeg(
            listOf(
                "-f", "lavfi", "-i", "testsrc2=size=${WIDTH}x$HEIGHT:rate=30", "-vf", "noise=alls=10:allf=t",
                "-frames:v", "$FRAMES", "-pix_fmt", "yuv420p", "-c:v", "rawvideo", "-f", "nut", target.toString(),
            ),
        )
        if (!succeeded) log.warn("Could not create the benchmark clip; no speed is measured")
        return target.takeIf { succeeded }
    }

    /** Frames per second of one segment while as many run as in a real job; `null` if that cannot be told. */
    private fun measure(encoder: VideoEncoder, preset: String, clip: Path): Double? {
        val codec = VideoCodec.fromEncoder(encoder.encoder)!!
        val threads = layout.threadsPerSegment
        val crf = DEFAULT_CRF.coerceIn(encoder.crfRange)
        val run = Callable {
            val began = System.nanoTime()
            val succeeded = ffmpeg(
                listOf("-filter_threads", "1", "-threads", "$threads", "-f", "nut", "-i", clip.toString()) +
                    codec.arguments(preset, crf, threads, Rational(30_000, 1000)) +
                    listOf("-f", "null", "-"),
            )
            if (succeeded) FRAMES / ((System.nanoTime() - began) / 1e9) else null
        }
        val speeds = Executors.newFixedThreadPool(layout.concurrentSegments).use { pool ->
            pool.invokeAll(List(layout.concurrentSegments) { run }).map { it.get() }
        }
        if (speeds.any { it == null }) {
            log.warn("No speed for {} {}: the test encode failed or took too long", encoder.encoder, preset)
            return null
        }
        return speeds.filterNotNull().average()
    }

    private fun ffmpeg(arguments: List<String>): Boolean {
        val result = runner.run(
            command = listOf(binaries.ffmpeg, "-nostdin", "-hide_banner", "-v", "error", "-y") + arguments,
            hardTimeout = Duration.ofSeconds(properties.benchmarkTimeoutSeconds),
        )
        if (result.outcome == Outcome.CANCELLED) throw Interrupted()
        return result.succeeded
    }

    private fun fingerprint(): String {
        val parts = mutableListOf("benchmark-1", processorName(), "${Runtime.getRuntime().availableProcessors()}")
        parts += layout.toString()
        parts += registry.video.values.map { "${it.encoder}=${it.presets}" }
        val result = runner.run(
            command = listOf(binaries.ffmpeg, "-version"),
            hardTimeout = Duration.ofSeconds(properties.ffprobeTimeoutSeconds),
            onStdout = { parts.add(it) },
        )
        check(result.succeeded) { "Cannot run ${binaries.ffmpeg}: ${result.stderrTail}" }
        val digest = MessageDigest.getInstance("SHA-256").digest(parts.joinToString("\n").toByteArray())
        return HexFormat.of().formatHex(digest)
    }

    /** Empty where /proc does not name the processor. */
    private fun processorName(): String = runCatching {
        Files.readAllLines(Path.of("/proc/cpuinfo")).first { it.startsWith("model name") }.substringAfter(':').trim()
    }.getOrDefault("")

    private class Interrupted : RuntimeException()

    companion object {
        private const val WIDTH = 1280
        private const val HEIGHT = 720
        private const val FRAMES = 60
        private const val DEFAULT_CRF = 28

        private val OTHER_RESOLUTIONS = mapOf(
            "1080p" to 1920 * 1080,
            "1440p" to 2560 * 1440,
            "2160p" to 3840 * 2160,
        )

        /** Only 720p is measured; larger pictures are assumed to take time in proportion to their pixels. */
        fun atAllResolutions(codec: String, preset: String, fps720: Double): List<Throughput> =
            listOf(Throughput(codec, preset, "720p", fps720)) + OTHER_RESOLUTIONS.map { (resolution, pixels) ->
                Throughput(codec, preset, resolution, fps720 * WIDTH * HEIGHT / pixels)
            }
    }
}
