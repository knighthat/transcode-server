package me.knighthat.transcode

import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.job.SegmentRepository
import me.knighthat.transcode.job.SegmentStatus
import me.knighthat.transcode.pipeline.SegmentFiles
import me.knighthat.transcode.job.ThroughputRepository
import me.knighthat.transcode.support.FfmpegControl
import me.knighthat.transcode.support.FfmpegControl.Stage
import me.knighthat.transcode.support.Fixtures
import me.knighthat.transcode.support.PipelineTest
import me.knighthat.transcode.support.TestMedia
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.roundToLong

class SegmentedPipelineTest : PipelineTest() {

    @Autowired
    private lateinit var segments: SegmentRepository

    @Autowired
    private lateinit var throughput: ThroughputRepository

    private val encode = """{"codec":"libx265","preset":"fast","crf":30}"""

    private fun transcode(
        source: Path,
        container: String = "mp4",
        audio: String = """{"codec":"aac"}""",
        otherStreams: String = "drop",
    ) = submit(source, container, encode, audio, otherStreams)

    /** Ten seconds with irregular frame intervals, a keyframe every 30 frames and audio. */
    private fun variableFrameRate(): Path = TestMedia.build(
        "vfr.mp4",
        "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=30:duration=10",
        "-f", "lavfi", "-i", "sine=duration=14",
        "-vf", "settb=1/90000,setpts=N*3000+800*mod(N*7\\,5)+45000*floor(N/70)",
        "-shortest", "-fps_mode", "passthrough", "-enc_time_base:v", "1/90000",
        "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-g", "30", "-bf", "3", "-c:a", "aac",
        "-video_track_timescale", "90000",
    )

    private fun assertSameTiming(source: Path, output: Path, toleranceSeconds: Double = 0.001) {
        val expected = frameTimes(source)
        val actual = frameTimes(output)
        assertEquals(expected.size, actual.size)
        val worst = expected.zip(actual).maxOf { (a, b) -> abs(a - b) }
        assertTrue(worst <= toleranceSeconds) { "A frame is off by ${worst * 1000} ms" }
    }

    /** Each output frame must show the same picture as the source frame in the same position. */
    private fun assertSamePictures(source: Path, output: Path) {
        val log = Files.createTempFile(TestMedia.directory, "psnr", ".log")
        TestMedia.run(
            listOf(
                "ffmpeg", "-nostdin", "-v", "error", "-i", output.toString(), "-i", source.toString(), "-lavfi",
                "[0:v]settb=1/1000,setpts=N[a];[1:v]settb=1/1000,setpts=N[b];[a][b]psnr=stats_file=$log",
                "-f", "null", "-",
            ),
        )
        val lowest = Files.readAllLines(log).minOf { it.substringAfter("psnr_avg:").substringBefore(' ').toDouble() }
        assertTrue(lowest > 25) { "Lowest PSNR is $lowest dB" }
    }

    @Test
    fun `a variable frame rate source keeps every frame and its timing`() {
        val source = variableFrameRate()

        listOf("mp4", "mkv").forEach { container ->
            val job = finish(transcode(source, container))

            assertEquals(listOf("video/hevc", "audio/aac"), streams(job.file))
            assertSameTiming(source, job.file)
            assertSamePictures(source, job.file)
            assertEquals(frameTimes(source).size, decodedFrames(job.file))
            val counts = job.status["segments"]
            assertTrue(counts["total"].asInt() >= 4) { "$counts" }
            assertEquals(counts["total"], counts["done"])
            assertEquals(listOf(storage.outputs.resolve("${job.id}.$container")), leftovers(job.id))
        }
    }

    @Test
    fun `mp4 output is tagged hvc1 and starts with its index`() {
        val job = finish(transcode(TestMedia.simple()))

        assertEquals("hvc1", inspect(job.file)["streams"][0]["codec_tag_string"].asString())
        val bytes = String(Files.readAllBytes(job.file), Charsets.ISO_8859_1)
        assertTrue(bytes.indexOf("moov") < bytes.indexOf("mdat"))
    }

    @Test
    fun `every status is passed through on the way to a correct download`() {
        val source = variableFrameRate()
        val content = Files.readAllBytes(source)
        FfmpegControl.Stage.entries.forEach(FfmpegControl::hold)
        val reservation = reserveFile(content)
        val id = reservation.id
        val url = reservation.uploadUrl
        fun state() = status(id)["status"].asString()
        assertEquals("RESERVED", state())

        // Upload in several chunks, with the connection dropping in the middle of the second.
        val third = content.size / 3
        assertEquals(204, patch(url, 0, content.copyOfRange(0, third)).statusCode())
        assertEquals("UPLOADING", state())
        Socket("localhost", port).use {
            val target = url(url)
            it.getOutputStream().write(
                (
                    "PATCH ${target.rawPath}?${target.rawQuery} HTTP/1.1\r\nHost: localhost\r\n" +
                        "Content-Type: application/offset+octet-stream\r\nUpload-Offset: $third\r\n" +
                        "Content-Length: ${content.size - third}\r\n\r\n"
                    ).toByteArray(),
            )
            it.getOutputStream().write(content, third, third)
        }
        var offset = 0
        waitUntil("the interrupted request is over") {
            offset = head(url).header("Upload-Offset")!!.toInt()
            offset > third && patch(url, offset.toLong(), ByteArray(0)).statusCode() == 204
        }
        val done = patch(url, offset.toLong(), content.copyOfRange(offset, content.size))
        assertEquals(200, done.statusCode())
        assertEquals("VERIFYING", done.json()["status"].asString().replace("QUEUED", "VERIFYING"))
        waitUntil("verified") { state() == "QUEUED" }
        assertEquals(0, status(id)["queue_position"].asInt())

        runner.resume()
        waitUntil("splitting") { state() == "SPLITTING" }
        assertTrue(status(id)["expires"].isNull)
        FfmpegControl.release(Stage.SPLIT)

        waitUntil("transcoding") { state() == "TRANSCODING" }
        val transcoding = status(id)
        assertEquals(0, transcoding["segments"]["done"].asInt())
        assertEquals(0.0, transcoding["progress"].asDouble())
        assertEquals(0, transcoding["queue_position"].asInt())
        assertTrue(!transcoding["eta_seconds"].isNull) { "$transcoding" }
        assertTrue(Files.notExists(storage.upload(id))) { "the upload is gone once it has been split" }
        FfmpegControl.release(Stage.ENCODE)

        waitUntil("merging") { state() == "MERGING" }
        assertEquals(1.0, status(id)["progress"].asDouble())
        FfmpegControl.release(Stage.MERGE)

        val job = finish(id)
        assertSameTiming(source, job.file)
    }

    @Test
    fun `the size estimate follows each finished segment and ends with transcoding`() {
        FfmpegControl.gate(Stage.ENCODE, pass = 0)
        FfmpegControl.hold(Stage.MERGE)
        val id = transcode(variableFrameRate())
        waitUntil("transcoding") { status(id)["status"].asString() == "TRANSCODING" }
        assertTrue(status(id)["estimated_size_bytes"].isNull) { "nothing is finished yet" }

        val work = storage.workDirectory(id)
        val estimates = (1..2).map { done ->
            FfmpegControl.allowOne(Stage.ENCODE)
            waitUntil("$done segment(s) done") { status(id)["segments"]["done"].asInt() == done }
            val pieces = segments.list(id)
            val finished = pieces.filter { it.status == SegmentStatus.DONE }
            val video = finished.sumOf { Files.size(work.resolve(it.outputName)) }.toDouble() /
                finished.sumOf { it.frames } * pieces.sumOf { it.frames }
            val estimate = status(id)["estimated_size_bytes"].asLong()
            assertEquals(Files.size(work.resolve(SegmentFiles.AUX)) + video.roundToLong(), estimate)
            estimate
        }

        FfmpegControl.openGate(Stage.ENCODE)
        waitUntil("merging") { status(id)["status"].asString() == "MERGING" }
        assertTrue(status(id)["estimated_size_bytes"].isNull)
        FfmpegControl.release(Stage.MERGE)

        val job = finish(id)
        assertTrue(job.status["estimated_size_bytes"].isNull)
        val size = Files.size(job.file)
        estimates.forEach { assertTrue(abs(it - size) < size / 4) { "Estimated $it bytes, wrote $size" } }
    }

    @Test
    fun `finished segments feed the throughput table`() {
        db.write { it.sql("UPDATE throughput SET samples = 0, fps = 1000000 WHERE resolution = '720p'").update() }

        finish(transcode(TestMedia.simple()))

        assertTrue(throughput.fps("libx265", "fast", "720p")!! < 100_000)
    }

    @Test
    fun `all segments are encoded with the same settings`() {
        finish(transcode(variableFrameRate()))

        val commands = FfmpegControl.invocations(Stage.ENCODE)
        assertTrue(commands.size >= 4)
        val settings = commands.map { it.substringAfter("-c:v ").substringBefore(" -f mp4") }.toSet()
        assertEquals(1, settings.size) { settings.joinToString("\n") }
        assertTrue("pools=2:fps=" in settings.single())
        assertTrue(commands.all { "-fps_mode passthrough" in it && "-threads 2" in it })
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "libx264, medium, 28, mp4, h264",
        "libx264, medium, 28, mkv, h264",
        "libsvtav1, 8, 35, mp4, av1",
        "libsvtav1, 8, 35, mkv, av1",
        "libvpx-vp9, 4, 35, mkv, vp9",
    )
    fun `every other encoder keeps each frame and its timing across segments`(
        encoder: String,
        preset: String,
        crf: Int,
        container: String,
        codec: String,
    ) {
        val source = variableFrameRate()

        val video = """{"codec":"$encoder","preset":"$preset","crf":$crf}"""

        // Forced: the source is H.264 with AAC, which would otherwise be copied.
        val job = finish(submit(source, container, video, """{"codec":"aac"}""", force = true))

        assertEquals(listOf("video/$codec", "audio/aac"), streams(job.file))
        assertSameTiming(source, job.file)
        assertSamePictures(source, job.file)
        assertEquals(frameTimes(source).size, decodedFrames(job.file))
        assertTrue(job.status["segments"]["total"].asInt() >= 4)
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource("libx264, fast", "libsvtav1, 8", "libvpx-vp9, 4")
    fun `ten bit video stays ten bit with the other encoders`(encoder: String, preset: String) {
        val source = TestMedia.build(
            "tenbit.mkv", "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=30:duration=4",
            "-c:v", "libx264", "-pix_fmt", "yuv420p10le", "-g", "30",
        )

        val video = """{"codec":"$encoder","preset":"$preset","crf":30}"""

        val job = finish(submit(source, "mkv", video, force = true))

        assertEquals("yuv420p10le", inspect(job.file)["streams"][0]["pix_fmt"].asString())
        assertSameTiming(source, job.file)
    }

    @Test
    fun `ten bit video stays ten bit`() {
        val source = TestMedia.build(
            "tenbit.mkv", "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=30:duration=4",
            "-c:v", "libx264", "-pix_fmt", "yuv420p10le", "-g", "30",
        )

        val job = finish(transcode(source, "mkv"))

        assertEquals("yuv420p10le", inspect(job.file)["streams"][0]["pix_fmt"].asString())
        assertSameTiming(source, job.file)
    }

    @Test
    fun `a pixel format x265 cannot take is unsupported`() {
        val source = TestMedia.build(
            "rgb.mkv", "-f", "lavfi", "-i", "testsrc2=size=64x64:rate=10:duration=1", "-c:v", "ffv1",
            "-pix_fmt", "bgr0",
        )

        val id = transcode(source, "mkv")

        assertEquals("UNSUPPORTED_INPUT", failureCode(id))
        assertEquals(emptyList<Path>(), leftovers(id))
    }

    @Test
    fun `edit list pre-roll is not turned into visible frames`() {
        val source = TestMedia.build(
            "trimmed.mp4", "-ss", "1.4", "-i", variableFrameRate().toString(), "-c", "copy",
        )
        val shown = frameTimes(source).size
        assertTrue(shown < packetCount(source)) { "the fixture needs discarded packets" }

        listOf("mp4", "mkv").forEach { container ->
            val job = finish(transcode(source, container))

            assertEquals(shown, decodedFrames(job.file))
            assertSameTiming(source, job.file)
            assertSamePictures(source, job.file)
        }
    }

    private fun packetCount(file: Path) = TestMedia.run(
        listOf(
            "ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries", "packet=flags", "-of", "csv=p=0",
            file.toString(),
        ),
    ).lines().count { it.isNotBlank() }

    @Test
    fun `open groups of pictures lose no frames`() {
        val source = TestMedia.build(
            "opengop.mp4", "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=30:duration=10", "-c:v", "libx264",
            "-pix_fmt", "yuv420p", "-x264-params", "keyint=30:min-keyint=30:scenecut=0:open-gop=1:bframes=3",
        )

        val job = finish(transcode(source))

        assertEquals(300, decodedFrames(job.file))
        assertSamePictures(source, job.file)
    }

    @Test
    fun `an mpeg-ts source with a late start works`() {
        val source = TestMedia.build(
            "late.ts", "-i", variableFrameRate().toString(), "-c", "copy", "-output_ts_offset", "100",
        )

        val job = finish(transcode(source, "mp4"))

        assertSameTiming(source, job.file)
    }

    private fun startTime(file: Path, type: String) =
        inspect(file)["streams"].first { it["codec_type"].asString() == type }["start_time"].asDouble()

    @Test
    fun `the offset between audio and video is preserved`() {
        val delayed = TestMedia.build(
            "audio-late.mkv", "-i", TestMedia.simple().toString(), "-itsoffset", "0.7", "-i",
            TestMedia.simple().toString(), "-map", "0:v", "-map", "1:a", "-c", "copy",
        )
        val expected = startTime(delayed, "audio") - startTime(delayed, "video")

        listOf("copy", "aac", "libopus").forEach { codec ->
            val job = finish(transcode(delayed, "mkv", audio = """{"codec":"$codec"}"""))

            val actual = startTime(job.file, "audio") - startTime(job.file, "video")
            // Re-encoded audio starts one codec delay early, which players skip.
            assertEquals(expected, actual, 0.03) { codec }
        }
    }

    @Test
    fun `a source without audio works`() {
        val source = TestMedia.build(
            "silent.mp4", "-i", TestMedia.simple().toString(), "-an", "-c", "copy",
        )

        assertEquals(listOf("video/hevc"), streams(finish(transcode(source)).file))
    }

    @Test
    fun `keep carries subtitles, attachments, cover art, chapters and tags through the segments`() {
        val job = finish(transcode(Fixtures.rich(), "mkv", audio = """{"codec":"copy"}""", otherStreams = "keep"))

        val info = inspect(job.file)
        assertEquals(
            listOf("video/hevc", "audio/aac", "subtitle/subrip", "attachment/ttf", "video/png"), streams(job.file),
        )
        assertEquals(2, info["chapters"].size())
        assertEquals("A = B; #1", info["format"]["tags"]["title"].asString())
        assertEquals("Commentary", info["streams"][1]["tags"]["title"].asString())
        assertEquals("ger", info["streams"][2]["tags"]["language"].asString())
    }

    @Test
    fun `keep turns subtitles into mov_text in mp4`() {
        val job = finish(transcode(Fixtures.richMp4(), "mp4", otherStreams = "keep"))

        val media = streams(job.file).filterNot { it.startsWith("data/") }
        assertEquals(listOf("video/hevc", "audio/aac", "subtitle/mov_text"), media)
        assertEquals(2, inspect(job.file)["chapters"].size())
    }

    @Test
    fun `bitmap subtitles cannot be kept in mp4, which fails before any encoding`() {
        val id = transcode(Fixtures.withBitmapSubtitles(), "mp4", otherStreams = "keep")

        assertEquals("KEEP_STREAMS_UNSUPPORTED", failureCode(id))
        assertEquals(emptyList<String>(), FfmpegControl.invocations(Stage.ENCODE))
    }

    @Test
    fun `drop leaves only video and audio`() {
        val job = finish(transcode(Fixtures.rich(), "mkv"))

        assertEquals(listOf("video/hevc", "audio/aac"), streams(job.file))
        assertEquals(0, inspect(job.file)["chapters"].size())
    }

    @Test
    fun `rotation survives the segments`() {
        val rotated = TestMedia.build(
            "rotated-encode.mp4", "-display_rotation", "90", "-i", TestMedia.simple().toString(), "-c", "copy",
        )

        val job = finish(transcode(rotated))

        val video = inspect(job.file)["streams"][0]
        assertEquals(90, video["side_data_list"][0]["rotation"].asInt())
        assertEquals(160, video["width"].asInt())
    }

    @Test
    fun `a segment that fails is retried`() {
        FfmpegControl.fail(Stage.ENCODE, 2)

        val job = finish(transcode(TestMedia.simple()))

        val total = job.status["segments"]["total"].asInt()
        assertEquals(total + 2, FfmpegControl.invocations(Stage.ENCODE).size)
    }

    @Test
    fun `a segment that keeps failing fails the job and leaves nothing behind`() {
        FfmpegControl.fail(Stage.ENCODE, 100)

        val id = transcode(TestMedia.simple())

        assertEquals("ENCODE_FAILED", failureCode(id))
        assertTrue("injected failure" in errorLog(id)!!)
        assertTrue("injected" !in status(id).toString()) { "ffmpeg output is not shown to clients" }
        assertTrue(status(id)["expires"].isNull)
        waitUntil("files are removed") { leftovers(id).isEmpty() }
    }

    @Test
    fun `a stalled encode is killed and retried`() {
        FfmpegControl.hang(Stage.ENCODE, 1)

        val job = finish(transcode(TestMedia.simple()))

        assertEquals(job.status["segments"]["total"].asInt() + 1, FfmpegControl.invocations(Stage.ENCODE).size)
    }

    @Test
    fun `a split that keeps stalling ends as a timeout`() {
        FfmpegControl.hang(Stage.SPLIT, 1)

        assertEquals("TIMEOUT", failureCode(transcode(TestMedia.simple())))
    }

    @Test
    fun `a failed merge fails the job`() {
        FfmpegControl.fail(Stage.MERGE, 1)

        val id = transcode(TestMedia.simple())

        assertEquals("ENCODE_FAILED", failureCode(id))
        assertEquals(emptyList<Path>(), leftovers(id))
    }

    @Test
    fun `an output that does not match the source fails verification`() {
        FfmpegControl.hold(Stage.MERGE)
        val id = transcode(TestMedia.simple())
        waitUntil("merging") { status(id)["status"].asString() == JobStatus.MERGING.name }
        // Leave one segment out of the merge: the result then has too few frames.
        val first = segments.list(id).first().outputName
        val list = storage.workDirectory(id).resolve("list.ffconcat")
        waitUntil("the list is written") { Files.exists(list) }
        Files.writeString(list, "ffconcat version 1.0\nfile '$first'\n")
        FfmpegControl.release(Stage.MERGE)

        assertEquals("MERGE_VERIFICATION_FAILED", failureCode(id))
        assertEquals(emptyList<Path>(), leftovers(id))
    }

    @Test
    fun `jobs run one after the other in upload order`() {
        FfmpegControl.hold(Stage.ENCODE)
        val first = transcode(TestMedia.simple())
        val second = transcode(TestMedia.simple())

        waitUntil("the first job transcodes") { status(first)["status"].asString() == "TRANSCODING" }
        waitUntil("the second job is queued") { status(second)["status"].asString() == "QUEUED" }
        assertEquals(1, status(second)["queue_position"].asInt())
        assertTrue(status(second)["eta_seconds"].asLong() >= status(first)["eta_seconds"].asLong())
        FfmpegControl.release(Stage.ENCODE)

        finish(first)
        finish(second)
    }
}
