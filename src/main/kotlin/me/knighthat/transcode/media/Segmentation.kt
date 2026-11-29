package me.knighthat.transcode.media

/** One piece of the video stream, as a run of packets in decode order. */
data class SegmentSpec(
    val firstPacket: Int,
    val packets: Int,
    /** Shown frames; [packets] minus the skipped ones. */
    val frames: Int,
    val skipHead: Int,
    val skipTail: Int,
    /** Presentation time of the first shown frame. */
    val startMicros: Long,
    /** Until the next segment starts, or until the last frame. */
    val durationMicros: Long,
)

/** Where a video stream can be cut without losing frames. Packet-level only, so it works for any codec. */
object Segmentation {

    /**
     * Packet numbers of the keyframes at which no frame reaches across: everything decoded earlier is shown
     * earlier, and everything decoded from here on is shown no earlier than the keyframe. Cutting at any other
     * keyframe of an open GOP loses the leading pictures.
     */
    fun safeCuts(video: VideoPackets): List<Int> {
        val pts = video.pts
        val lowestFrom = pts.copyOf()
        for (i in pts.size - 2 downTo 0) lowestFrom[i] = minOf(lowestFrom[i], lowestFrom[i + 1])
        val cuts = mutableListOf<Int>()
        var highestBefore = Long.MIN_VALUE
        for (i in pts.indices) {
            if (i > 0 && video.key[i] && highestBefore < pts[i] && pts[i] <= lowestFrom[i]) cuts.add(i)
            highestBefore = maxOf(highestBefore, pts[i])
        }
        return cuts
    }

    /**
     * `true` if the discarded packets are all before the first shown frame or after the last one. Only then
     * can they be left out by skipping frames at the ends of segments.
     */
    fun discardsOnlyAtEnds(video: VideoPackets): Boolean {
        var firstShown = Long.MAX_VALUE
        var lastShown = Long.MIN_VALUE
        for (i in video.pts.indices) {
            if (video.discard[i]) continue
            firstShown = minOf(firstShown, video.pts[i])
            lastShown = maxOf(lastShown, video.pts[i])
        }
        return video.pts.indices.none { video.discard[it] && video.pts[it] > firstShown && video.pts[it] < lastShown }
    }

    /** Cuts at the first safe point at or after every [targetMicros] of video. */
    fun split(video: VideoPackets, targetMicros: Long): List<SegmentSpec> {
        val shownBefore = IntArray(video.count + 1)
        for (i in 0 until video.count) shownBefore[i + 1] = shownBefore[i] + if (video.discard[i]) 0 else 1
        require(shownBefore[video.count] > 0) { "The video stream has no frames" }
        val firstShown = video.pts.indices.filter { !video.discard[it] }.minOf { video.pts[it] }

        val starts = mutableListOf(0)
        var segmentStart = video.micros(firstShown)
        for (cut in safeCuts(video)) {
            // Neither side of a cut may consist of discarded packets only.
            val usable = shownBefore[cut] > shownBefore[starts.last()] && shownBefore[video.count] > shownBefore[cut]
            if (usable && video.micros(video.pts[cut]) - segmentStart >= targetMicros) {
                starts.add(cut)
                segmentStart = video.micros(video.pts[cut])
            }
        }

        val pieces = starts.mapIndexed { n, from ->
            val to = starts.getOrNull(n + 1) ?: video.count
            val inOrder = (from until to).sortedBy { video.pts[it] }
            val head = inOrder.takeWhile { video.discard[it] }.size
            val tail = inOrder.asReversed().takeWhile { video.discard[it] }.size
            val shown = inOrder.subList(head, inOrder.size - tail)
            SegmentSpec(
                firstPacket = from,
                packets = to - from,
                frames = shown.size,
                skipHead = head,
                skipTail = tail,
                startMicros = video.micros(video.pts[shown.first()]),
                durationMicros = video.micros(video.pts[shown.last()]) - video.micros(video.pts[shown.first()]),
            )
        }
        return pieces.mapIndexed { n, piece ->
            val next = pieces.getOrNull(n + 1) ?: return@mapIndexed piece
            piece.copy(durationMicros = next.startMicros - piece.startMicros)
        }
    }

    /**
     * One frame rate for all segments of a job, taken from the packets (containers do not always know it).
     * It only informs the encoder's rate control; the timestamps of the frames are passed through unchanged.
     */
    fun nominalFrameRate(video: VideoPackets): Rational {
        val frames = video.count
        val span = video.micros(video.pts.max()) - video.micros(video.pts.min())
        if (frames < 2 || span <= 0) return Rational(25_000, 1000)
        val perThousandSeconds = Math.round((frames - 1) * 1e9 / span)
        return Rational(perThousandSeconds.coerceIn(1_000, 1_000_000), 1000)
    }
}
