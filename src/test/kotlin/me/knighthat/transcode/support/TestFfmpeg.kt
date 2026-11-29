package me.knighthat.transcode.support

import me.knighthat.transcode.media.FfmpegBinaries
import java.nio.file.Path

/** The pinned ffmpeg that Gradle unpacks, used by the server under test and to make and inspect media. */
object TestFfmpeg {
    val home: Path = Path.of(
        checkNotNull(System.getProperty("transcode.test.ffmpeg-home")) { "Run the tests with ./gradlew test" },
    )
    val binaries = FfmpegBinaries.of(home)
}
