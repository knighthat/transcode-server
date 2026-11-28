package me.knighthat.transcode.media

/** What the finished output has to show, measured on the source while it still exists. */
data class Expectation(
    val videoFrames: Int,
    /** Distance from the first to the last presentation timestamp of the video. */
    val videoSpanMicros: Long,
    /** Duration of every audio stream, in order. */
    val audioDurationsMicros: List<Long>,
) {
    companion object {
        /**
         * A remux keeps every packet. An encode writes only the frames that are shown, so discarded packets
         * are not counted then.
         */
        fun of(plan: Plan, scan: PacketScan): Expectation {
            val video = scan.video
            val counted = video.pts.indices.filter { plan.copyVideo || !video.discard[it] }
            require(counted.isNotEmpty()) { "The video stream has no frames" }
            val span = video.micros(counted.maxOf { video.pts[it] }) - video.micros(counted.minOf { video.pts[it] })
            return Expectation(
                videoFrames = counted.size,
                videoSpanMicros = span,
                audioDurationsMicros = plan.streams.filter { it.kind == StreamKind.AUDIO }
                    .map { scan.extents[it.sourceIndex]?.durationMicros ?: 0 },
            )
        }
    }
}
