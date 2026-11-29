package me.knighthat.transcode

import tools.jackson.databind.JsonNode
import me.knighthat.transcode.security.Purpose
import me.knighthat.transcode.security.SignedUrls
import me.knighthat.transcode.support.Fixtures
import me.knighthat.transcode.support.PipelineTest
import me.knighthat.transcode.support.TestMedia
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class CopyPipelineTest : PipelineTest() {

    @Autowired
    private lateinit var signedUrls: SignedUrls

    private fun JsonNode.tag(name: String): String? =
        path("tags").properties().firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.asString()

    private fun stream(file: Path, type: String): JsonNode =
        inspect(file)["streams"].first { it["codec_type"].asString() == type }

    @Test
    fun `a remux finishes, keeps every frame and leaves only the output behind`() {
        val source = TestMedia.simple()

        val job = finish(submit(source))

        assertEquals(listOf("video/h264", "audio/aac"), streams(job.file))
        assertEquals(frameTimes(source), frameTimes(job.file))
        assertEquals("2026-01-02T00:00:00Z", job.status["expires"].asString())
        assertEquals(1.0, job.status["progress"].asDouble())
        assertTrue(job.status["segments"].isNull)
        assertTrue(job.status["queue_position"].isNull)
        assertEquals(listOf(storage.outputs.resolve("${job.id}.mp4")), leftovers(job.id))
        val reserved = db.jdbc.sql("SELECT reserved_bytes FROM jobs").query(Long::class.java).single()
        assertEquals(0, reserved)
    }

    @Test
    fun `downloads support ranges, validators and the right headers`() {
        val job = finish(submit(TestMedia.simple()))
        val url = job.status["download_url"].asString()
        val content = Files.readAllBytes(job.file)
        val size = content.size

        val full = get(url)
        val tag = full.header("ETag")!!
        assertEquals("video/mp4", full.header("Content-Type"))
        assertEquals("attachment; filename=\"${job.id}.mp4\"", full.header("Content-Disposition"))
        assertEquals("bytes", full.header("Accept-Ranges"))
        assertEquals(size.toString(), full.header("Content-Length"))

        val head = head(url)
        assertEquals(200, head.statusCode())
        assertEquals(size.toString(), head.header("Content-Length"))
        assertEquals(tag, head.header("ETag"))

        listOf(
            Triple("bytes=0-99", 0, 99), Triple("bytes=100-", 100, size - 1),
            Triple("bytes=-50", size - 50, size - 1), Triple("bytes=10-999999999", 10, size - 1),
        ).forEach { (range, first, last) ->
            val part = get(url, "Range" to range)
            assertEquals(206, part.statusCode()) { range }
            assertEquals("bytes $first-$last/$size", part.header("Content-Range"))
            assertArrayEquals(content.copyOfRange(first, last + 1), part.body()) { range }
        }

        val outside = get(url, "Range" to "bytes=$size-")
        assertEquals(416, outside.statusCode())
        assertEquals("bytes */$size", outside.header("Content-Range"))
        assertEquals(200, get(url, "Range" to "bytes=0-1,5-6").statusCode())
        assertEquals(206, get(url, "Range" to "bytes=0-1", "If-Range" to tag).statusCode())
        assertEquals(200, get(url, "Range" to "bytes=0-1", "If-Range" to "\"other\"").statusCode())
        assertEquals(304, get(url, "If-None-Match" to tag).statusCode())
    }

    @Test
    fun `a download needs a valid signature and ends at its deadline`() {
        val job = finish(submit(TestMedia.simple()))
        val url = job.status["download_url"].asString()

        assertEquals(403, get(url.dropLast(1)).statusCode())
        assertEquals(403, get(url.substringBefore('?')).statusCode())
        assertEquals(403, get(url.replace("exp=", "exp=1")).statusCode())
        // A download signature does not open the upload resource.
        assertEquals(403, head(url.replace("/downloads/", "/uploads/")).statusCode())

        clock.advance(Duration.ofSeconds(86_400))

        assertEquals(404, get(url).statusCode())
        assertEquals(404, get("/v1/transcodes/${job.id}").statusCode())
        assertEquals(emptyList<Path>(), leftovers(job.id))
    }

    @Test
    fun `an unfinished job has nothing to download`() {
        val id = reserveFile(ByteArray(10)).id
        val deadline = clock.instant().plusSeconds(60)
        val signed = signedUrls.url("http://localhost:$port", id, deadline, Purpose.DOWNLOAD)

        assertEquals(404, get(signed).statusCode())
    }

    @Test
    fun `video copy with re-encoded audio`() {
        listOf("aac" to "aac", "libopus" to "opus").forEach { (encoder, codec) ->
            val audio = """{"codec":"$encoder"}"""
            val job = finish(submit(TestMedia.simple(), "mkv", audio = audio, force = true))

            assertEquals(listOf("video/h264", "audio/$codec"), streams(job.file))
        }
    }

    @Test
    fun `surround audio can be encoded with opus`() {
        val source = TestMedia.build(
            "surround.mkv", "-i", TestMedia.simple().toString(), "-f", "lavfi", "-i",
            "anullsrc=channel_layout=5.1(side):sample_rate=48000", "-t", "4", "-map", "0:v", "-map", "1:a",
            "-c:v", "copy", "-c:a", "ac3",
        )

        val job = finish(submit(source, "mp4", audio = """{"codec":"libopus"}"""))

        assertEquals(6, stream(job.file, "audio")["channels"].asInt())
    }

    @Test
    fun `every audio stream gets the same treatment`() {
        val source = TestMedia.build(
            "two-audio.mkv", "-i", TestMedia.simple().toString(), "-map", "0:v", "-map", "0:a", "-map", "0:a",
            "-c", "copy",
        )

        val job = finish(submit(source, audio = """{"codec":"libopus"}"""))

        assertEquals(listOf("video/h264", "audio/opus", "audio/opus"), streams(job.file))
    }

    @Test
    fun `drop removes subtitles, attachments, cover art, chapters and tags`() {
        val job = finish(submit(Fixtures.rich(), "mkv"))

        val info = inspect(job.file)
        assertEquals(listOf("video/h264", "audio/aac"), streams(job.file))
        assertEquals(0, info["chapters"].size())
        assertEquals(null, info["format"].tag("title"))
        assertEquals(null, info["format"].tag("CUSTOMTAG"))
        info["streams"].forEach {
            assertEquals(null, it.tag("title"))
            assertTrue(it.tag("language") in setOf(null, "und"))
        }
    }

    @Test
    fun `keep preserves everything in matroska`() {
        val job = finish(submit(Fixtures.rich(), "mkv", otherStreams = "keep"))

        val info = inspect(job.file)
        assertEquals(
            listOf("video/h264", "audio/aac", "subtitle/subrip", "attachment/ttf", "video/png"), streams(job.file),
        )
        assertEquals(listOf("One", "Two"), info["chapters"].values().map { it.tag("title") })
        assertEquals("A = B; #1", info["format"].tag("title"))
        assertEquals("custom value", info["format"].tag("CUSTOMTAG"))
        assertEquals("ger", stream(job.file, "subtitle").tag("language"))
        assertEquals("Signs", stream(job.file, "subtitle").tag("title"))
        assertEquals("Commentary", stream(job.file, "audio").tag("title"))
        assertEquals(1, info["streams"].last()["disposition"]["attached_pic"].asInt())
    }

    @Test
    fun `keep converts text subtitles to mov_text in mp4 and keeps track titles`() {
        val job = finish(submit(Fixtures.richMp4(), "mp4", otherStreams = "keep"))

        val info = inspect(job.file)
        val media = streams(job.file).filterNot { it.startsWith("data/") }
        assertEquals(listOf("video/h264", "audio/aac", "subtitle/mov_text"), media)
        assertEquals(listOf("One", "Two"), info["chapters"].values().map { it.tag("title") })
        assertEquals("A = B; #1", info["format"].tag("title"))
        assertEquals("custom value", info["format"].tag("CUSTOMTAG"))
        val subtitle = stream(job.file, "subtitle")
        assertEquals("deu", subtitle.tag("language"))
        assertEquals("Signs", subtitle.tag("name"))
    }

    @Test
    fun `keep moves mp4 subtitles into matroska`() {
        val job = finish(submit(Fixtures.richMp4(), "mkv", otherStreams = "keep"))

        assertEquals(listOf("video/h264", "audio/aac", "subtitle/ass"), streams(job.file))
        assertEquals("Signs", stream(job.file, "subtitle").tag("title"))
    }

    @Test
    fun `cover art stays cover art in mp4`() {
        val source = TestMedia.build(
            "covered.mp4", "-i", TestMedia.simple().toString(), "-f", "lavfi", "-i", "color=blue:size=32x32:d=1",
            "-map", "0", "-map", "1:v", "-c", "copy", "-c:v:1", "png", "-frames:v:1", "1",
            "-disposition:v:1", "attached_pic",
        )

        val job = finish(submit(source, "mp4", otherStreams = "keep"))

        val cover = inspect(job.file)["streams"].single { it["codec_name"].asString() == "png" }
        assertEquals(1, cover["disposition"]["attached_pic"].asInt())
    }

    @Test
    fun `mp4 cannot keep cover art and custom tags at once, and says so`() {
        val cover = TestMedia.build(
            "tagged-cover.png", "-f", "lavfi", "-i", "color=green:size=32x32:duration=1", "-frames:v", "1",
        )
        val source = TestMedia.build(
            "covered-tagged.mkv", "-i", TestMedia.simple().toString(), "-map", "0", "-c", "copy",
            "-metadata", "CUSTOMTAG=custom value", "-attach", cover.toString(),
            "-metadata:s:2", "mimetype=image/png", "-metadata:s:2", "filename=cover.png",
        )
        assertTrue(inspect(source)["streams"].any { it["disposition"]["attached_pic"].asInt() == 1 })

        val id = submit(source, "mp4", otherStreams = "keep")

        assertEquals("KEEP_STREAMS_UNSUPPORTED", failureCode(id))
        assertTrue("CUSTOMTAG" in status(id)["error"]["message"].asString())
    }

    @Test
    fun `data tracks such as timecodes cannot be kept`() {
        val source = TestMedia.build(
            "timecode.mp4", "-i", TestMedia.simple().toString(), "-c", "copy", "-timecode", "01:00:00:00",
        )
        assertTrue(streams(source).any { it.startsWith("data/") })

        listOf("mp4", "mkv").forEach {
            assertEquals("KEEP_STREAMS_UNSUPPORTED", failureCode(submit(source, it, otherStreams = "keep"))) { it }
        }
        finish(submit(source))
    }

    @Test
    fun `bitmap subtitles are kept in matroska but cannot go into mp4`() {
        val source = Fixtures.withBitmapSubtitles()

        val job = finish(submit(source, "mkv", otherStreams = "keep"))
        assertTrue("subtitle/hdmv_pgs_subtitle" in streams(job.file))

        val refused = submit(source, "mp4", otherStreams = "keep")
        assertEquals("KEEP_STREAMS_UNSUPPORTED", failureCode(refused))
        assertTrue(status(refused)["expires"].isNull)
        assertEquals(emptyList<Path>(), leftovers(refused))
        // The same file is fine when those streams are not wanted.
        finish(submit(source, "mp4"))
    }

    @Test
    fun `attachments cannot be kept in mp4`() {
        assertEquals("KEEP_STREAMS_UNSUPPORTED", failureCode(submit(Fixtures.rich(), "mp4", otherStreams = "keep")))
    }

    @Test
    fun `a codec the container cannot hold fails the copy`() {
        val vp9 = TestMedia.build(
            "vp9.webm", "-f", "lavfi", "-i", "testsrc2=size=64x64:rate=10:duration=1", "-c:v", "libvpx-vp9",
        )

        assertEquals("COPY_NOT_POSSIBLE", failureCode(submit(vp9, "mp4")))
        finish(submit(vp9, "mkv"))
    }

    @Test
    fun `an audio codec the container cannot hold fails the copy`() {
        val vorbis = TestMedia.build(
            "vorbis.mkv", "-i", TestMedia.simple().toString(), "-c:v", "copy", "-c:a", "libvorbis",
        )

        assertEquals("COPY_NOT_POSSIBLE", failureCode(submit(vorbis, "mp4")))
    }

    @Test
    fun `files that are not usable video are unsupported`() {
        val text = Files.write(TestMedia.directory.resolve("text.mp4"), "not a video".repeat(100).toByteArray())
        val audioOnly = TestMedia.build("audio.m4a", "-f", "lavfi", "-i", "sine=duration=1", "-c:a", "aac")
        val playlist = Files.writeString(
            TestMedia.directory.resolve("playlist.m3u8"),
            "#EXTM3U\n#EXTINF:4,\n${TestMedia.simple()}\n#EXT-X-ENDLIST\n",
        )

        // A script for the concat demuxer, which could otherwise name any local file.
        val script = Files.writeString(
            TestMedia.directory.resolve("script.mp4"), "ffconcat version 1.0\nfile '${TestMedia.simple()}'\n",
        )

        listOf(text, audioOnly, playlist, script).forEach {
            val id = submit(it)
            assertEquals("UNSUPPORTED_INPUT", failureCode(id)) { it.toString() }
            assertEquals(emptyList<Path>(), leftovers(id))
        }
    }

    @Test
    fun `mpeg-ts input is remuxed into mp4`() {
        val ts = TestMedia.build(
            "offset.ts", "-i", TestMedia.simple().toString(), "-c", "copy", "-output_ts_offset", "100",
        )

        val job = finish(submit(ts))

        assertEquals(120, decodedFrames(job.file))
        assertEquals(0.0, inspect(job.file)["format"]["start_time"].asDouble(), 0.1)
    }

    @Test
    fun `hevc in mp4 is tagged hvc1`() {
        val hevc = TestMedia.build(
            "hevc.mkv", "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=30:duration=1", "-c:v", "libx265",
            "-x265-params", "log-level=error",
        )

        val job = finish(submit(hevc))

        assertEquals("hvc1", stream(job.file, "video")["codec_tag_string"].asString())
    }

    @Test
    fun `rotation survives a remux`() {
        val rotated = TestMedia.build(
            "rotated.mp4", "-display_rotation", "90", "-i", TestMedia.simple().toString(), "-c", "copy",
        )

        val job = finish(submit(rotated))

        assertEquals(90, stream(job.file, "video")["side_data_list"][0]["rotation"].asInt())
    }
}
