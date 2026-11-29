package me.knighthat.transcode.media

import java.nio.file.Files
import java.nio.file.Path

/** The executables the service runs. */
data class FfmpegBinaries(val ffmpeg: String, val ffprobe: String) {
    companion object {
        /** `bin/ffmpeg` and `bin/ffprobe` of an ffmpeg installation. Fails if either cannot be run. */
        fun of(home: Path): FfmpegBinaries {
            fun program(name: String): String {
                val file = home.resolve("bin").resolve(name)
                check(Files.isRegularFile(file) && Files.isExecutable(file)) {
                    "FFMPEG_HOME is $home, but $file is not an executable file"
                }
                return file.toString()
            }
            return FfmpegBinaries(program("ffmpeg"), program("ffprobe"))
        }
    }
}
