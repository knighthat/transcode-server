package me.knighthat.transcode.support

import tools.jackson.databind.JsonNode
import me.knighthat.transcode.job.JobStatus
import org.junit.jupiter.api.Assertions.assertEquals
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class FinishedJob(val id: UUID, val status: JsonNode, val file: Path)

/** Integration tests that let jobs run and look at what comes out. */
abstract class PipelineTest : IntegrationTest() {

    protected fun status(id: UUID): JsonNode = get("/v1/transcodes/$id").json()

    /** Reserves, uploads in one request and starts the job runner. */
    protected fun submit(
        source: Path,
        container: String = "mp4",
        video: String = """{"codec":"copy"}""",
        audio: String = """{"codec":"copy"}""",
        otherStreams: String = "drop",
        force: Boolean? = null,
    ): UUID {
        val content = Files.readAllBytes(source)
        val reservation = reserveFile(content, container, video, audio, otherStreams, force = force)
        assertEquals(200, patch(reservation.uploadUrl, 0, content).statusCode())
        runner.resume()
        return reservation.id
    }

    protected fun awaitEnd(id: UUID): JsonNode {
        var last = status(id)
        waitUntil("job $id ends", java.time.Duration.ofSeconds(150)) {
            last = status(id)
            last["status"].asString() in setOf(JobStatus.FINISHED.name, JobStatus.FAILED.name)
        }
        return last
    }

    /** Waits for success and downloads the result. */
    protected fun finish(id: UUID): FinishedJob {
        val body = awaitEnd(id)
        assertEquals("FINISHED", body["status"].asString()) { "$body\n${errorLog(id)}" }
        val download = get(body["download_url"].asString())
        assertEquals(200, download.statusCode())
        val file = Files.createTempFile(TestMedia.directory, "download-", ".bin")
        Files.write(file, download.body())
        return FinishedJob(id, body, file)
    }

    protected fun failureCode(id: UUID): String {
        val body = awaitEnd(id)
        assertEquals("FAILED", body["status"].asString()) { "$body" }
        return body["error"]["code"].asString()
    }

    protected fun errorLog(id: UUID): String? =
        db.jdbc.sql("SELECT error_log FROM jobs WHERE id = ?").param(id.toString()).query(String::class.java)
            .optional().orElse(null)

    protected fun leftovers(id: UUID): List<Path> =
        Files.walk(storage.uploads.parent).use { paths ->
            paths.filter { it.fileName.toString().startsWith(id.toString()) }.toList()
        }

    protected fun inspect(file: Path): JsonNode = mapper.readTree(
        TestMedia.run(
            listOf(
                "ffprobe", "-v", "error", "-show_streams", "-show_format", "-show_chapters", "-of", "json",
                file.toString(),
            ),
        ),
    )

    protected fun streams(file: Path): List<String> =
        inspect(file)["streams"].values().map { "${it["codec_type"].asString()}/${it.path("codec_name").asString("?")}" }

    /** Presentation timestamps in seconds of the shown video frames, relative to the first one. */
    protected fun frameTimes(file: Path): List<Double> {
        val packets = TestMedia.run(
            listOf(
                "ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries", "packet=pts_time,flags",
                "-of", "csv=p=0", file.toString(),
            ),
        ).lines().filter { it.isNotBlank() }.map { it.split(',') }
        val shown = packets.filter { 'D' !in it[1] }.map { it[0].toDouble() }.sorted()
        return shown.map { it - shown.first() }
    }

    protected fun decodedFrames(file: Path): Int = TestMedia.run(
        listOf(
            "ffprobe", "-v", "error", "-count_frames", "-select_streams", "v:0", "-show_entries",
            "stream=nb_read_frames", "-of", "csv=p=0", file.toString(),
        ),
    ).trim().trimEnd(',').toInt()
}
