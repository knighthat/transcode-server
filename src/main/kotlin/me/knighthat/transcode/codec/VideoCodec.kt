package me.knighthat.transcode.codec

import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.media.Rational

/**
 * The video encoders this service knows how to drive. Which of them, with which presets and pixel formats, a
 * server offers is decided by [CodecRegistry]'s scan.
 */
enum class VideoCodec(
    /** ffmpeg encoder name, which is also the name used in the API. */
    val encoder: String,
    /** ffprobe codec name of what it produces. */
    val outputCodec: String,
    /** Presets the scan tries, in the order they are listed to clients. */
    val candidatePresets: List<String>,
) {
    X265("libx265", "hevc", X26X_PRESETS),
    X264("libx264", "h264", X26X_PRESETS),

    // Presets 10 and up are meant by SVT-AV1 for tooling and may leave visible artifacts.
    SVT_AV1("libsvtav1", "av1", (2..9).map(Int::toString)),

    /** libvpx has no presets; the API's preset is `-cpu-used` at the "good" deadline. */
    VP9("libvpx-vp9", "vp9", (0..5).map(Int::toString));

    fun crfRange(properties: TranscodeProperties): IntRange = when (this) {
        X265 -> properties.x265CrfMin..properties.x265CrfMax
        X264 -> properties.x264CrfMin..properties.x264CrfMax
        SVT_AV1 -> properties.svtAv1CrfMin..properties.svtAv1CrfMax
        VP9 -> properties.vp9CrfMin..properties.vp9CrfMax
    }

    /**
     * The encoder options of one segment. The scan, the benchmark and real jobs all use these, so that what
     * was tested is what runs. [frameRate] only informs rate control and must be the same for every segment.
     */
    fun arguments(preset: String, crf: Int, threads: Int, frameRate: Rational): List<String> {
        val rate = "${frameRate.numerator}/${frameRate.denominator}"
        val own = when (this) {
            // pools limits x265's threads (-threads does not).
            X265 -> listOf("-preset", preset, "-x265-params", "pools=$threads:fps=$rate:log-level=error")
            X264 -> listOf("-preset", preset, "-threads", "$threads", "-x264-params", "fps=$rate")
            SVT_AV1 -> listOf(
                "-preset", preset, "-svtav1-params",
                "lp=${svtParallelism(threads)}:fps-num=${frameRate.numerator}:fps-denom=${frameRate.denominator}",
            )
            VP9 -> listOf(
                "-deadline", "good", "-cpu-used", preset, "-b:v", "0", "-row-mt", "1", "-threads", "$threads",
            )
        }
        return listOf("-c:v", encoder, "-crf", "$crf") + own
    }

    companion object {
        fun fromEncoder(name: String): VideoCodec? = entries.find { it.encoder == name }

        /**
         * SVT-AV1 takes a level of parallelism, not a thread count. With version 4.2 on 16 hardware threads,
         * levels 1 to 4 kept about 1, 3, 4 and 7 cores busy.
         */
        fun svtParallelism(threads: Int): Int = when {
            threads <= 1 -> 1
            threads < 4 -> 2
            threads < 7 -> 3
            else -> 4
        }
    }
}

private val X26X_PRESETS = listOf(
    "ultrafast", "superfast", "veryfast", "faster", "fast", "medium", "slow", "slower", "veryslow",
)
