package me.knighthat.transcode.media

import me.knighthat.transcode.config.TranscodeProperties
import org.springframework.stereotype.Component
import java.math.BigInteger
import java.nio.file.Path
import java.time.Duration

/** The packets of one video stream in decode order. Timestamps are in units of [timeBase] seconds. */
class VideoPackets(
    val timeBase: Rational,
    val pts: LongArray,
    val key: BooleanArray,
    /** Packets that are decoded but not shown, such as the pre-roll of an edit list. */
    val discard: BooleanArray,
    /** Packets without a presentation timestamp; they are not part of [pts]. */
    val untimed: Int,
) {
    val count: Int get() = pts.size

    fun micros(value: Long): Long =
        BigInteger.valueOf(value)
            .multiply(BigInteger.valueOf(timeBase.numerator * 1_000_000))
            .divide(BigInteger.valueOf(timeBase.denominator))
            .toLong()
}

/** The span covered by the packets of one stream. */
data class Extent(val startMicros: Long, val endMicros: Long) {
    val durationMicros: Long get() = endMicros - startMicros
}

class PacketScan(
    val video: VideoPackets,
    val extents: Map<Int, Extent>,
    /** Per stream, how long the packets last that are decoded but not shown or heard. */
    val hiddenMicros: Map<Int, Long> = emptyMap(),
)

/** Reads every packet header of a file in one ffprobe pass; nothing is decoded. */
@Component
class PacketScanner(private val ffprobe: Ffprobe, private val properties: TranscodeProperties) {

    fun scan(
        file: Path,
        info: MediaInfo,
        videoIndex: Int,
        formats: List<String> = properties.inputFormats,
        cancellation: Cancellation? = null,
    ): PacketScan {
        val timeBases = info.streams.associate { it.index to it.timeBase }
        val videoBase = requireNotNull(timeBases[videoIndex]) { "Stream $videoIndex has no time base" }
        val pts = LongList()
        val key = StringBuilder()
        val discard = StringBuilder()
        var untimed = 0
        val extents = HashMap<Int, Extent>()
        val hidden = HashMap<Int, Long>()

        val result = ffprobe.run(
            file,
            listOf("-show_entries", "packet=stream_index,pts,duration,flags", "-of", "compact=p=0"),
            formats = formats,
            timeout = Duration.ofSeconds(properties.ffmpegTimeoutSeconds),
            cancellation = cancellation,
        ) { line ->
            var stream = -1
            var time: Long? = null
            var duration = 0L
            var flags = ""
            for (field in line.split('|')) {
                val value = field.substringAfter('=')
                when (field.substringBefore('=')) {
                    "stream_index" -> stream = value.toIntOrNull() ?: -1
                    "pts" -> time = value.toLongOrNull()
                    "duration" -> duration = value.toLongOrNull() ?: 0
                    "flags" -> flags = value
                }
            }
            if (stream == videoIndex) {
                val shown = time
                if (shown == null) {
                    untimed++
                } else {
                    pts.add(shown)
                    key.append(if ('K' in flags) '1' else '0')
                    discard.append(if ('D' in flags) '1' else '0')
                }
            }
            val base = timeBases[stream]
            val start = time
            if (base != null && 'D' in flags) {
                val micros = (duration.toDouble() * base.numerator / base.denominator * 1e6).toLong()
                hidden.merge(stream, micros, Long::plus)
            }
            if (base != null && start != null && 'D' !in flags) {
                val from = (start.toDouble() * base.numerator / base.denominator * 1e6).toLong()
                val to = ((start + duration).toDouble() * base.numerator / base.denominator * 1e6).toLong()
                extents.merge(stream, Extent(from, to)) { a, b ->
                    Extent(minOf(a.startMicros, b.startMicros), maxOf(a.endMicros, b.endMicros))
                }
            }
        }
        if (!result.succeeded) throw ProbeException(result.outcome == Outcome.TIMED_OUT, result.stderrTail)

        return PacketScan(
            VideoPackets(
                videoBase,
                pts.toArray(),
                BooleanArray(key.length) { key[it] == '1' },
                BooleanArray(discard.length) { discard[it] == '1' },
                untimed,
            ),
            extents,
            hidden,
        )
    }

    /** A growable array without a boxed object per packet; a two hour file has hundreds of thousands. */
    private class LongList {
        private var values = LongArray(1024)
        private var size = 0

        fun add(value: Long) {
            if (size == values.size) values = values.copyOf(size * 2)
            values[size++] = value
        }

        fun toArray() = values.copyOf(size)
    }
}
