package me.knighthat.transcode

import me.knighthat.transcode.codec.CodecRegistry
import me.knighthat.transcode.codec.ThroughputBenchmark
import me.knighthat.transcode.config.EncodingLayout
import me.knighthat.transcode.job.ThroughputRepository
import me.knighthat.transcode.media.ProcessRunner
import me.knighthat.transcode.support.IntegrationTest
import me.knighthat.transcode.support.TestFfmpeg
import me.knighthat.transcode.support.testProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import java.nio.file.Files
import java.nio.file.Path

class BenchmarkTest : IntegrationTest() {

    @Autowired
    private lateinit var throughput: ThroughputRepository

    /** An ffmpeg that offers one encoder with one preset and logs every benchmark run. */
    private fun fakeFfmpeg(dir: Path, version: String): Path {
        val fake = dir.resolve("ffmpeg")
        Files.writeString(
            fake,
            """
            #!/bin/sh
            case "${'$'}*" in
              *-encoders*) echo " ------"; echo " V....D libx265 x" ;;
              *encoder=libx265*) echo "    Supported pixel formats: yuv420p" ;;
              -version) echo "ffmpeg version $version" ;;
              *"-f null"*) echo run >> '$dir/runs' ;;
              *testsrc2=size=128x128*"-preset medium"*) ;;
              *testsrc2=size=128x128*"-preset ultrafast"*) ;;
              *testsrc2=size=128x128*) exit 1 ;;
            esac
            """.trimIndent() + "\n",
        )
        fake.toFile().setExecutable(true)
        return fake
    }

    private fun benchmark(ffmpeg: Path) {
        val properties = testProperties().copy(benchmarkEnabled = true)
        val processes = ProcessRunner()
        val binaries = TestFfmpeg.binaries.copy(ffmpeg = ffmpeg.toString())
        ThroughputBenchmark(
            CodecRegistry(properties, binaries, processes), EncodingLayout(2, 1), throughput, processes, properties,
            binaries,
        ).start()
    }

    private fun runs(dir: Path) = Files.readAllLines(dir.resolve("runs")).size

    @Test
    fun `speed is measured once per setup and replaces what was known`(@TempDir dir: Path) {
        db.write { it.sql("DELETE FROM benchmark").update() }

        benchmark(fakeFfmpeg(dir, "1"))

        // Two presets, each run as often as segments run at once.
        assertEquals(4, runs(dir))
        val at720 = throughput.fps("libx265", "medium", "720p")!!
        assertEquals(at720 / 2.25, throughput.fps("libx265", "medium", "1080p")!!, at720 * 1e-9)
        assertEquals(null, throughput.fps("libx265", "fast", "720p"), "the seeded row is gone")

        throughput.record("libx265", "medium", "720p", 5.0)
        benchmark(fakeFfmpeg(dir, "1"))
        assertEquals(4, runs(dir))
        assertEquals(5.0, throughput.fps("libx265", "medium", "720p"))

        benchmark(fakeFfmpeg(dir, "2"))
        assertEquals(8, runs(dir))
        assertTrue(throughput.fps("libx265", "medium", "720p") != 5.0)
        assertNotNull(throughput.benchmarkFingerprint())
    }

    @Test
    fun `the capabilities endpoint lists what the scan found`() {
        val body = get("/v1/capabilities").json()

        assertEquals(listOf("mp4", "mkv"), body["containers"].values().map { it.asString() })
        val x265 = body["video"].values().first { it["codec"].asString() == "libx265" }
        assertEquals("hevc", x265["output_codec"].asString())
        assertEquals(18, x265["crf"]["min"].asInt())
        assertTrue(x265["presets"].values().any { it.asString() == "slow" })
        val vp9 = body["video"].values().first { it["codec"].asString() == "libvpx-vp9" }
        assertEquals(listOf("mkv"), vp9["containers"].values().map { it.asString() })
        assertEquals(setOf("aac", "libopus"), body["audio"].values().map { it["codec"].asString() }.toSet())
    }
}
