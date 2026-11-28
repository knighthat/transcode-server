package me.knighthat.transcode

import me.knighthat.transcode.codec.CodecRegistry
import me.knighthat.transcode.codec.Container
import me.knighthat.transcode.codec.ContainerMatrix
import me.knighthat.transcode.media.ProcessRunner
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
            echo "Encoders:"
            echo " V..... = Video"
            echo " ------"
            echo " V....D libx264              libx264 H.264"
            echo " A....D aac                  AAC"
            echo " A....D libmp3lame           MP3"
            """.trimIndent() + "\n",
        )
        fake.toFile().setExecutable(true)

        val registry = CodecRegistry(testProperties(ffmpegPath = fake.toString()), ProcessRunner())

        assertEquals(emptySet<String>(), registry.video.keys)
        assertEquals(setOf("aac"), registry.audio.keys)
    }

    @Test
    fun `the real ffmpeg offers libx265 with its pixel formats`() {
        val registry = CodecRegistry(testProperties(), ProcessRunner())

        val encoder = registry.video.getValue("libx265")
        assertEquals(18..35, encoder.crfRange)
        assertTrue(encoder.pixelFormats.containsAll(listOf("yuv420p", "yuv420p10le")))
        assertEquals(setOf("aac", "libopus"), registry.audio.keys)
    }
}
