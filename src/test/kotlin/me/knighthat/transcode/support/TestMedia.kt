package me.knighthat.transcode.support

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** Small clips generated with ffmpeg's `lavfi` sources, built once per test run. */
object TestMedia {
    val directory: Path = Files.createTempDirectory("transcode-media")
    private val cache = ConcurrentHashMap<String, Path>()

    /** Builds [name] by running ffmpeg with [args] followed by the output path. */
    fun build(name: String, vararg args: String): Path = cache.computeIfAbsent(name) {
        val target = directory.resolve(name)
        ffmpeg(*args, target.toString())
        target
    }

    fun ffmpeg(vararg args: String) = run(listOf("ffmpeg", "-nostdin", "-v", "error", "-y") + args)

    fun run(command: List<String>): String {
        val program = when (command.first()) {
            "ffmpeg" -> TestFfmpeg.binaries.ffmpeg
            "ffprobe" -> TestFfmpeg.binaries.ffprobe
            else -> command.first()
        }
        val process = ProcessBuilder(listOf(program) + command.drop(1)).redirectErrorStream(true).directory(directory.toFile()).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES) && process.exitValue() == 0) {
            "${command.joinToString(" ")}\n$output"
        }
        return output
    }

    /** Four seconds of 160x90 H.264 at 30 fps with AAC audio. */
    fun simple(): Path = build(
        "simple.mp4",
        "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=30:duration=4",
        "-f", "lavfi", "-i", "sine=frequency=440:duration=4",
        "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-g", "30", "-c:a", "aac",
    )
}
