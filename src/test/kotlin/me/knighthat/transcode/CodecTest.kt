package me.knighthat.transcode

import me.knighthat.transcode.codec.CodecRegistry
import me.knighthat.transcode.codec.Container
import me.knighthat.transcode.codec.ContainerMatrix
import me.knighthat.transcode.config.EncodingLayout
import me.knighthat.transcode.media.ProcessRunner
import me.knighthat.transcode.support.TestFfmpeg
import me.knighthat.transcode.support.testProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class CodecTest {

    private fun registry(ffmpeg: String = TestFfmpeg.binaries.ffmpeg) = CodecRegistry(
        testProperties(), TestFfmpeg.binaries.copy(ffmpeg = ffmpeg), ProcessRunner(),
    )

    @Test
    fun `video matrix`() {
        listOf("h264", "hevc", "av1", "mpeg4").forEach { assertTrue(ContainerMatrix.acceptsVideo(Container.MP4, it)) }
        listOf("vp8", "vp9", "mpeg2video", "prores").forEach {
            assertFalse(ContainerMatrix.acceptsVideo(Container.MP4, it)) { it }
            assertTrue(ContainerMatrix.acceptsVideo(Container.MKV, it)) { it }
        }
    }

    @Test
    fun `audio matrix`() {
        listOf("aac", "ac3", "eac3", "mp3", "alac", "opus").forEach {
            assertTrue(ContainerMatrix.acceptsAudio(Container.MP4, it)) { it }
        }
        listOf("vorbis", "flac", "dts", "truehd", "pcm_s16le").forEach {
            assertFalse(ContainerMatrix.acceptsAudio(Container.MP4, it)) { it }
            assertTrue(ContainerMatrix.acceptsAudio(Container.MKV, it)) { it }
        }
    }

    @Test
    fun `subtitle matrix`() {
        listOf("subrip", "ass", "webvtt", "text").forEach {
            assertEquals("mov_text", ContainerMatrix.subtitleTarget(Container.MP4, it))
        }
        assertEquals("copy", ContainerMatrix.subtitleTarget(Container.MP4, "mov_text"))
        assertEquals("ass", ContainerMatrix.subtitleTarget(Container.MKV, "mov_text"))
        assertEquals("copy", ContainerMatrix.subtitleTarget(Container.MKV, "subrip"))
        listOf("hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle", "xsub").forEach {
            assertNull(ContainerMatrix.subtitleTarget(Container.MP4, it))
            assertEquals("copy", ContainerMatrix.subtitleTarget(Container.MKV, it))
        }
        assertNull(ContainerMatrix.subtitleTarget(Container.MKV, "eia_608"))
    }

    @Test
    fun `attachments and data streams`() {
        assertFalse(ContainerMatrix.acceptsAttachments(Container.MP4))
        assertTrue(ContainerMatrix.acceptsAttachments(Container.MKV))
        Container.entries.forEach { assertFalse(ContainerMatrix.acceptsData(it, "bin_data")) }
    }

    @Test
    fun `the registry is the allowlist intersected with what ffmpeg has`(@TempDir dir: Path) {
        val fake = dir.resolve("ffmpeg")
        Files.writeString(
            fake,
            """
            #!/bin/sh
            case "${'$'}*" in
              *-encoders*)
                echo "Encoders:"
                echo " V..... = Video"
                echo " ------"
                echo " V....D mpeg4                MPEG-4 part 2"
                echo " A....D aac                  AAC"
                echo " A....D libmp3lame           MP3"
                ;;
            esac
            """.trimIndent() + "\n",
        )
        fake.toFile().setExecutable(true)

        val registry = registry(fake.toString())

        assertEquals(emptySet<String>(), registry.video.keys)
        assertEquals(setOf("aac"), registry.audio.keys)
    }

    @Test
    fun `only what passes a test encode is offered`(@TempDir dir: Path) {
        val fake = dir.resolve("ffmpeg")
        // Lists three encoders; libopus cannot encode, and libx265 has neither 12 bit nor its slowest preset.
        Files.writeString(
            fake,
            """
            #!/bin/sh
            case "${'$'}*" in
              *-encoders*)
                echo " ------"
                echo " V....D libx265              libx265 H.265"
                echo " A....D aac                  AAC"
                echo " A....D libopus              libopus Opus"
                ;;
              *encoder=libx265*) echo "    Supported pixel formats: yuv420p yuv420p10le yuv420p12le" ;;
              *yuv420p12le*|*veryslow*|*"-c:a libopus"*) exit 1 ;;
            esac
            """.trimIndent() + "\n",
        )
        fake.toFile().setExecutable(true)

        val registry = registry(fake.toString())

        val encoder = registry.video.getValue("libx265")
        assertEquals(setOf("yuv420p", "yuv420p10le"), encoder.pixelFormats)
        assertEquals(
            listOf("ultrafast", "superfast", "veryfast", "faster", "fast", "medium", "slow", "slower"),
            encoder.presets,
        )
        assertEquals(setOf("aac"), registry.audio.keys)
    }

    @Test
    fun `the thread layout follows the processor count unless configured`() {
        assertEquals(EncodingLayout(4, 4), EncodingLayout.resolve(16, 0, 0))
        assertEquals(EncodingLayout(1, 2), EncodingLayout.resolve(2, 0, 0))
        assertEquals(EncodingLayout(1, 4), EncodingLayout.resolve(6, 0, 0))
        assertEquals(EncodingLayout(16, 4), EncodingLayout.resolve(64, 0, 0))
        assertEquals(EncodingLayout(2, 8), EncodingLayout.resolve(16, 2, 0))
        assertEquals(EncodingLayout(2, 8), EncodingLayout.resolve(16, 0, 8))
        assertEquals(EncodingLayout(3, 5), EncodingLayout.resolve(16, 3, 5))
        assertEquals(EncodingLayout(8, 1), EncodingLayout.resolve(4, 8, 0))
    }

    @Test
    fun `the real ffmpeg offers libx265 with its pixel formats`() {
        val registry = registry()

        val encoder = registry.video.getValue("libx265")
        assertEquals(18..35, encoder.crfRange)
        assertTrue(encoder.pixelFormats.containsAll(listOf("yuv420p", "yuv420p10le")))
        assertEquals(setOf("aac", "libopus"), registry.audio.keys)
    }
}
