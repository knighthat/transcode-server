package me.knighthat.transcode.media

import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.job.ErrorCode
import me.knighthat.transcode.pipeline.PipelineFailure
import me.knighthat.transcode.pipeline.PipelineInterrupted
import org.springframework.stereotype.Component
import java.nio.file.Path
import java.time.Duration

/** One `-progress` report. */
data class Progress(val frame: Long, val outTimeMicros: Long)

/** Runs ffmpeg for a job: common safety options, progress parsing, timeouts and failure mapping. */
@Component
class Ffmpeg(
    private val properties: TranscodeProperties,
    private val binaries: FfmpegBinaries,
    private val runner: ProcessRunner,
) {

    /** An input restricted to local files and the given demuxers. */
    fun input(file: Path, formats: List<String> = properties.inputFormats, options: List<String> = emptyList()) =
        listOf("-protocol_whitelist", "file", "-format_whitelist", formats.joinToString(",")) + options +
            listOf("-i", file.toString())

    fun run(
        arguments: List<String>,
        /** What a non-zero exit means; receives ffmpeg's stderr. */
        failure: (String) -> PipelineFailure = {
            PipelineFailure(ErrorCode.ENCODE_FAILED, "ffmpeg could not process the file.", it)
        },
        cancellation: Cancellation? = null,
        hardTimeout: Duration = Duration.ofSeconds(properties.ffmpegTimeoutSeconds),
        onProgress: (Progress) -> Unit = {},
    ) {
        var frame = 0L
        var outTime = 0L
        val result = runner.run(
            command = listOf(
                binaries.ffmpeg, "-nostdin", "-hide_banner", "-v", "error", "-nostats", "-progress", "pipe:1",
                "-y",
            ) + arguments,
            hardTimeout = hardTimeout,
            stallTimeout = Duration.ofSeconds(properties.stallTimeoutSeconds),
            cancellation = cancellation,
        ) { line ->
            val value = line.substringAfter('=').trim()
            when (line.substringBefore('=')) {
                "frame" -> frame = value.toLongOrNull() ?: frame
                "out_time_us" -> outTime = value.toLongOrNull() ?: outTime
                // Closes each report.
                "progress" -> onProgress(Progress(frame, outTime))
            }
        }
        when (result.outcome) {
            Outcome.CANCELLED -> throw PipelineInterrupted()
            Outcome.TIMED_OUT -> throw PipelineFailure(
                ErrorCode.TIMEOUT, "Processing exceeded the time limit.", result.stderrTail,
            )
            Outcome.STALLED -> throw PipelineFailure(
                ErrorCode.TIMEOUT, "Processing stopped making progress.", result.stderrTail,
            )
            Outcome.EXITED -> if (result.exitCode != 0) throw failure(result.stderrTail)
        }
    }
}
