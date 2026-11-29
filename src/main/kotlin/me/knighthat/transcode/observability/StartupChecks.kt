package me.knighthat.transcode.observability

import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.media.FfmpegBinaries
import me.knighthat.transcode.media.ProcessRunner
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/** Fails startup early for what would otherwise only fail inside a job, and warns about unsafe set-ups. */
@Component
class StartupChecks(properties: TranscodeProperties, binaries: FfmpegBinaries, runner: ProcessRunner) {
    init {
        val version = runner.run(
            listOf(binaries.ffprobe, "-version"),
            hardTimeout = Duration.ofSeconds(properties.ffprobeTimeoutSeconds),
        )
        check(version.succeeded) { "Cannot run ${binaries.ffprobe}: ${version.stderrTail}" }

        if (effectiveUserId() == 0) {
            LoggerFactory.getLogger(StartupChecks::class.java).warn(
                "Running as root. ffmpeg parses untrusted files: run the service as an unprivileged user.",
            )
        }
    }

    /** `null` where /proc is not available. */
    private fun effectiveUserId(): Int? = runCatching {
        Files.readAllLines(Path.of("/proc/self/status"))
            .first { it.startsWith("Uid:") }
            .split(Regex("\\s+"))[2].toInt()
    }.getOrNull()
}
