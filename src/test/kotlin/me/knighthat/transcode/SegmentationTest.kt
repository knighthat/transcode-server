package me.knighthat.transcode

import me.knighthat.transcode.codec.Container
import me.knighthat.transcode.job.Segment
import me.knighthat.transcode.job.SegmentStatus
import me.knighthat.transcode.media.Chapter
import me.knighthat.transcode.media.CoverArt
import me.knighthat.transcode.media.Expectation
import me.knighthat.transcode.media.Plan
import me.knighthat.transcode.media.PlannedStream
import me.knighthat.transcode.media.Rational
import me.knighthat.transcode.media.Segmentation
import me.knighthat.transcode.media.StreamKind
import me.knighthat.transcode.media.VideoPackets
import me.knighthat.transcode.pipeline.MergeStage
import me.knighthat.transcode.pipeline.PipelineState
import me.knighthat.transcode.pipeline.PipelineStateStore
import me.knighthat.transcode.pipeline.SegmentEncoder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID

class SegmentationTest {

    /** Packets in decode order at one tick per second. `K` marks keyframes, `D` discarded packets. */
    private fun video(vararg packets: String): VideoPackets {
        val parsed = packets.map { Triple(it.filter(Char::isDigit).toLong(), 'K' in it, 'D' in it) }
        return VideoPackets(
            Rational(1, 1),
            parsed.map { it.first }.toLongArray(),
            parsed.map { it.second }.toBooleanArray(),
            parsed.map { it.third }.toBooleanArray(),
            untimed = 0,
        )
    }

    @Test
    fun `a closed group of pictures can be cut at every keyframe`() {
        val packets = video("0K", "2", "1", "3K", "5", "4", "6K", "7")

        assertEquals(listOf(3, 6), Segmentation.safeCuts(packets))
    }

    @Test
    fun `keyframes with leading pictures are not cut points`() {
        // Frames 2 and 3 are decoded after keyframe 4 but shown before it.
        val packets = video("0K", "1", "4K", "2", "3", "5", "6K", "7")

        assertEquals(listOf(6), Segmentation.safeCuts(packets))
    }

    @Test
    fun `segments reach the target length and report their timing`() {
        val packets = video("0K", "1", "2K", "3", "4K", "5", "6K", "7", "8K")

        val segments = Segmentation.split(packets, 3_000_000)

        assertEquals(listOf(0, 4, 8), segments.map { it.firstPacket })
        assertEquals(listOf(4, 4, 1), segments.map { it.frames })
        assertEquals(listOf(0L, 4_000_000L, 8_000_000L), segments.map { it.startMicros })
        assertEquals(listOf(4_000_000L, 4_000_000L, 0L), segments.map { it.durationMicros })
    }

    @Test
    fun `a stream without a usable keyframe is one segment`() {
        val segments = Segmentation.split(video("0K", "1", "2", "3"), 1_000_000)

        assertEquals(1, segments.size)
        assertEquals(4, segments.single().packets)
    }

    @Test
    fun `discarded packets at the ends are counted per segment`() {
        val packets = video("0KD", "1D", "2", "3K", "4", "5K", "6D")

        val segments = Segmentation.split(packets, 1_000_000)

        assertTrue(Segmentation.discardsOnlyAtEnds(packets))
        assertEquals(listOf(0, 3, 5), segments.map { it.firstPacket })
        assertEquals(listOf(2, 0, 0), segments.map { it.skipHead })
        assertEquals(listOf(0, 0, 1), segments.map { it.skipTail })
        assertEquals(listOf(1, 2, 1), segments.map { it.frames })
        assertEquals(2_000_000, segments.first().startMicros)
    }

    @Test
    fun `no segment consists of discarded packets only`() {
        val packets = video("0KD", "1D", "2KD", "3", "4K", "5D", "6KD")

        val segments = Segmentation.split(packets, 1)

        assertTrue(segments.all { it.frames > 0 })
        assertEquals(7, segments.sumOf { it.packets })
        assertEquals(2, segments.sumOf { it.frames })
    }

    @Test
    fun `discarded packets between shown frames are detected`() {
        assertFalse(Segmentation.discardsOnlyAtEnds(video("0K", "1D", "2")))
    }

    @Test
    fun `the nominal frame rate comes from the timestamps`() {
        assertEquals(Rational(1000, 1000), Segmentation.nominalFrameRate(video("0K", "1", "2")))
        assertEquals(Rational(25_000, 1000), Segmentation.nominalFrameRate(video("0K")))
    }

    @Test
    fun `a long segment gets a proportionally long time limit`() {
        val day = Duration.ofDays(1)

        assertEquals(day, SegmentEncoder.timeLimit(100, day))
        assertEquals(Duration.ofSeconds(8_640_000), SegmentEncoder.timeLimit(432_000, day))
    }

    @Test
    fun `the concat list states the distance between segments`() {
        val id = UUID.randomUUID()
        val pieces = listOf(1_000_000L, 3_000_011L, 4_500_000L).mapIndexed { index, start ->
            Segment(id, index, SegmentStatus.DONE, 1, "s", "seg$index.mp4", start, 0.0, 1, 0, 0)
        }

        assertEquals(
            "ffconcat version 1.0\nfile 'seg0.mp4'\nduration 2.000011\nfile 'seg1.mp4'\nduration 1.499989\n" +
                "file 'seg2.mp4'\n",
            MergeStage.concatList(pieces),
        )
    }

    @Test
    fun `the pipeline state survives storage`() {
        val state = PipelineState(
            plan = Plan(
                Container.MKV, true, 0, "h264", "hevc", false, "yuv420p", 160, 90, null, mapOf("title" to "v"),
                listOf(PlannedStream(1, StreamKind.AUDIO, "aac", "libopus", mapOf("language" to "ger"))),
                listOf(CoverArt(2, "png")), mapOf("a" to "b"), listOf(Chapter(1, 2, emptyMap())),
            ),
            expectation = Expectation(10, 20, listOf(30)),
            sourceStartMicros = -5,
            frameRate = Rational(30_000, 1001),
            auxName = "aux.mka",
            metadataName = null,
            coverNames = listOf("cover0.png"),
        )

        val mapper = PipelineStateStore.MAPPER
        val restored = mapper.readValue(mapper.writeValueAsString(state), PipelineState::class.java)

        assertEquals(state, restored)
    }
}
