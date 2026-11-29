package me.knighthat.transcode

import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.support.FfmpegControl
import me.knighthat.transcode.support.FfmpegControl.Stage
import me.knighthat.transcode.support.PipelineTest
import me.knighthat.transcode.support.TestMedia
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.nio.file.Files
import java.nio.file.Path

/** Streams that are already in the requested codec are copied, unless the client forces an encode. */
class MatchingStreamsTest : PipelineTest() {

    @Autowired
    private lateinit var jobs: JobRepository

    private val x264 = """{"codec":"libx264","preset":"fast","crf":30}"""
    private val x265 = """{"codec":"libx265","preset":"fast","crf":30}"""
    private val aac = """{"codec":"aac"}"""

    /** A checksum of one stream's packets: equal only if the stream was copied. */
    private fun packets(file: Path, stream: String): String = TestMedia.run(
        listOf("ffmpeg", "-nostdin", "-v", "error", "-i", file.toString(), "-map", "0:$stream", "-c", "copy",
            "-f", "md5", "-"),
    ).trim()

    @Test
    fun `matching video and audio are copied`() {
        // The source is H.264 with AAC.
        val source = TestMedia.simple()

        val job = finish(submit(source, "mp4", x264, aac))

        assertEquals(listOf("video/h264", "audio/aac"), streams(job.file))
        assertTrue(job.status["video_copied"].asBoolean())
        assertTrue(job.status["segments"].isNull)
        assertEquals(frameTimes(source), frameTimes(job.file))
        assertEquals(packets(source, "v:0"), packets(job.file, "v:0"))
        assertEquals(packets(source, "a:0"), packets(job.file, "a:0"))
        assertTrue(FfmpegControl.invocations(Stage.ENCODE).isEmpty())
    }

    @Test
    fun `force encodes streams that already match`() {
        val source = TestMedia.simple()

        val job = finish(submit(source, "mp4", x264, aac, force = true))

        assertTrue(!job.status["video_copied"].asBoolean())
        assertTrue(job.status["segments"]["total"].asInt() >= 1)
        assertNotEquals(packets(source, "v:0"), packets(job.file, "v:0"))
        assertNotEquals(packets(source, "a:0"), packets(job.file, "a:0"))
    }

    @Test
    fun `matching audio is copied while other video is encoded`() {
        val source = TestMedia.simple()

        val job = finish(submit(source, "mp4", x265, aac))

        assertEquals(listOf("video/hevc", "audio/aac"), streams(job.file))
        assertTrue(!job.status["video_copied"].asBoolean())
        assertEquals(packets(source, "a:0"), packets(job.file, "a:0"))
    }

    @Test
    fun `each audio stream is decided on its own`() {
        val source = TestMedia.build(
            "two-codecs.mkv", "-i", TestMedia.simple().toString(), "-f", "lavfi", "-i", "sine=duration=4",
            "-map", "0:v", "-map", "0:a", "-map", "1:a", "-c:v", "copy", "-c:a:0", "copy", "-c:a:1", "ac3",
            "-shortest",
        )

        val job = finish(submit(source, "mkv", x264, aac))

        assertEquals(listOf("video/h264", "audio/aac", "audio/aac"), streams(job.file))
        assertEquals(packets(source, "a:0"), packets(job.file, "a:0"))
    }

    @Test
    fun `an input with hidden frames is encoded although its codecs match`() {
        // Cut between keyframes, so that an edit list hides the start of both streams.
        val long = TestMedia.build(
            "long.mp4", "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=30:duration=6", "-f", "lavfi", "-i",
            "sine=duration=6", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "30", "-c:a", "aac",
        )
        val source = TestMedia.build("hidden.mp4", "-ss", "1.4", "-i", long.toString(), "-c", "copy")

        val job = finish(submit(source, "mkv", x264, aac))

        assertTrue(!job.status["video_copied"].asBoolean())
        assertEquals(frameTimes(source).size, decodedFrames(job.file))
        assertNotEquals(packets(source, "a:0"), packets(job.file, "a:0"))
    }

    @Test
    fun `a job with matching video goes straight to merging and has no encoding estimate`() {
        val source = TestMedia.build(
            "matching-hevc.mp4", "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=30:duration=2", "-c:v", "libx265",
            "-pix_fmt", "yuv420p",
        )
        val content = Files.readAllBytes(source)
        val id = reserveFile(content, video = x265).also {
            assertEquals(200, patch(it.uploadUrl, 0, content).statusCode())
        }.id
        waitUntil("verified") { status(id)["status"].asString() == "QUEUED" }

        val queued = status(id)
        assertTrue(queued["video_copied"].asBoolean()) { "$queued" }
        assertTrue(queued["eta_seconds"].isNull) { "$queued" }
        assertEquals(JobStatus.MERGING, jobs.claimNextQueued()?.status)
    }
}
