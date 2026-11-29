package me.knighthat.transcode

import me.knighthat.transcode.media.FfmpegBinaries
import me.knighthat.transcode.support.TestFfmpeg
import me.knighthat.transcode.support.TestMedia
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class FfmpegBinariesTest {

    @Test
    fun `the pinned programs run with their own libraries`() {
        listOf(TestFfmpeg.binaries.ffmpeg, TestFfmpeg.binaries.ffprobe).forEach { program ->
            assertTrue(" version n9.1" in TestMedia.run(listOf(program, "-version")).lineSequence().first())
            // A machine with its own ffmpeg of the same major version must not lend it any library.
            val libraries = ProcessBuilder(program).apply { environment()["LD_TRACE_LOADED_OBJECTS"] = "1" }
                .start().inputStream.bufferedReader().readLines()
                .filter { it.trim().startsWith("libav") || it.trim().startsWith("libsw") }
            assertTrue(libraries.size >= 5) { libraries.toString() }
            assertTrue(libraries.all { TestFfmpeg.home.toString() in it }) { libraries.joinToString("\n") }
        }
    }

    @Test
    fun `a home without runnable programs is refused`(@TempDir home: Path) {
        fun refusal() = assertThrows(IllegalStateException::class.java) { FfmpegBinaries.of(home) }.message!!

        assertTrue("bin/ffmpeg" in refusal())
        val bin = Files.createDirectories(home.resolve("bin"))
        Files.createFile(bin.resolve("ffmpeg")).toFile().setExecutable(true)
        Files.createFile(bin.resolve("ffprobe"))
        assertTrue("bin/ffprobe" in refusal())
    }
}
