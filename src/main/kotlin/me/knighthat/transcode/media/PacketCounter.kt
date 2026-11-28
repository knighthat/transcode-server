package me.knighthat.transcode.media

import me.knighthat.transcode.config.TranscodeProperties
import org.springframework.stereotype.Component
import java.nio.file.Path
import java.time.Duration

/** Counts the video packets of an intermediate file. */
@Component
class PacketCounter(private val ffprobe: Ffprobe, private val properties: TranscodeProperties) {

    /** Zero if the file cannot be read. */
    fun videoPackets(file: Path, format: String, cancellation: Cancellation? = null): Int {
        var count = 0
        val result = ffprobe.run(
            file,
            listOf("-select_streams", "v:0", "-show_entries", "packet=flags", "-of", "compact=p=0:nk=1"),
            formats = listOf(format),
            timeout = Duration.ofSeconds(properties.ffmpegTimeoutSeconds),
            cancellation = cancellation,
        ) { if (it.isNotBlank() && it[0] in "K_") count++ }
        if (result.outcome == Outcome.CANCELLED) throw me.knighthat.transcode.pipeline.PipelineInterrupted()
        return if (result.succeeded) count else 0
    }
}
