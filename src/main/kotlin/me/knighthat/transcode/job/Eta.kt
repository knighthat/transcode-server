package me.knighthat.transcode.job

import kotlin.math.ceil

/** The arithmetic behind `eta_seconds`. Every function returns `null` rather than guessing. */
object Eta {
    fun resolutionBucket(width: Int, height: Int): String {
        val pixels = width.toLong() * height
        return when {
            pixels <= 1280L * 720 -> "720p"
            pixels <= 1920L * 1088 -> "1080p"
            pixels <= 2560L * 1440 -> "1440p"
            pixels <= 4096L * 2176 -> "2160p"
            else -> "4320p"
        }
    }

    /** Seconds to encode [remainingFrames] on [parallel] segments that each run at [fpsPerSegment]. */
    fun encodeSeconds(remainingFrames: Long, fpsPerSegment: Double?, parallel: Int): Double? {
        if (fpsPerSegment == null || fpsPerSegment <= 0 || parallel < 1) return null
        return remainingFrames.coerceAtLeast(0) / (fpsPerSegment * parallel)
    }

    /** How many segments of a job that is not split yet will be able to run at once. */
    fun expectedParallelism(durationSeconds: Double?, segmentSeconds: Int, concurrentSegments: Int): Int {
        if (durationSeconds == null) return 1
        val segments = ceil(durationSeconds / segmentSeconds).toInt().coerceAtLeast(1)
        return minOf(segments, concurrentSegments)
    }

    /** Time until the last of the given jobs is done; unknown if any one of them is unknown. */
    fun total(perJob: List<Double?>): Long? {
        if (perJob.any { it == null }) return null
        return ceil(perJob.sumOf { it!! }).toLong()
    }
}
