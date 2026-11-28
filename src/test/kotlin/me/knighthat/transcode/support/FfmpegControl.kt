package me.knighthat.transcode.support

import java.nio.file.Files
import java.nio.file.Path

/**
 * A wrapper around the real ffmpeg that tests can steer. It recognises the three stages of the segmented
 * pipeline by their arguments and can hold one, make it fail, or make it hang without output.
 */
object FfmpegControl {
    enum class Stage { SPLIT, ENCODE, MERGE }

    private val directory: Path = Files.createTempDirectory("ffmpeg-control")

    val executable: Path = directory.resolve("ffmpeg-wrapper").also { script ->
        Files.writeString(
            script,
            """
            #!/bin/sh
            control='$directory'
            stage=
            case "${'$'}*" in
              *"-f segment "*) stage=SPLIT ;;
              *"-c:v libx265"*) stage=ENCODE ;;
              *"-f concat"*) stage=MERGE ;;
            esac
            if [ -n "${'$'}stage" ]; then
              echo "${'$'}*" >> "${'$'}control/log-${'$'}stage"
              while [ -f "${'$'}control/hold-${'$'}stage" ]; do /usr/bin/sleep 0.05; done
              # Each token file is consumed by exactly one invocation.
              for token in "${'$'}control/fail-${'$'}stage-"*; do
                /usr/bin/rm "${'$'}token" 2>/dev/null && { echo "injected failure" >&2; exit 1; }
              done
              for token in "${'$'}control/hang-${'$'}stage-"*; do
                /usr/bin/rm "${'$'}token" 2>/dev/null && exec /usr/bin/sleep 600
              done
            fi
            exec ffmpeg "${'$'}@"
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)
    }

    fun reset() {
        Files.list(directory).use { files -> files.filter { it != executable }.forEach(Files::delete) }
    }

    fun hold(stage: Stage) {
        Files.createFile(directory.resolve("hold-$stage"))
    }

    fun release(stage: Stage) {
        Files.deleteIfExists(directory.resolve("hold-$stage"))
    }

    /** The next [times] invocations of [stage] exit with an error. */
    fun fail(stage: Stage, times: Int) = repeat(times) { Files.createFile(directory.resolve("fail-$stage-$it")) }

    /** The next [times] invocations of [stage] produce no output until they are killed. */
    fun hang(stage: Stage, times: Int) = repeat(times) { Files.createFile(directory.resolve("hang-$stage-$it")) }

    /** The argument lines of every invocation of [stage] since the last [reset]. */
    fun invocations(stage: Stage): List<String> {
        val log = directory.resolve("log-$stage")
        return if (Files.exists(log)) Files.readAllLines(log) else emptyList()
    }
}
