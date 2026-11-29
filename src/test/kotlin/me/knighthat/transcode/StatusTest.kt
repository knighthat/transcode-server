package me.knighthat.transcode

import tools.jackson.databind.JsonNode
import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.security.Purpose
import me.knighthat.transcode.security.SignedUrls
import me.knighthat.transcode.support.IntegrationTest
import me.knighthat.transcode.support.sha256
import me.knighthat.transcode.upload.VerificationService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.random.Random

class StatusTest : IntegrationTest() {

    @Autowired
    private lateinit var jobs: JobRepository

    @Autowired
    private lateinit var signedUrls: SignedUrls

    @Autowired
    private lateinit var verification: VerificationService

    private val content = Random(3).nextBytes(500)

    private fun status(id: UUID): JsonNode {
        val response = get("/v1/transcodes/$id")
        assertEquals(200, response.statusCode()) { String(response.body()) }
        return response.json()
    }

    private fun statusCode(id: UUID) = get("/v1/transcodes/$id").statusCode()

    private fun set(id: UUID, assignments: String) =
        db.write { it.sql("UPDATE jobs SET $assignments WHERE id = ?").param(id.toString()).update() }

    private fun JsonNode.isNullField(name: String) = has(name) && get(name).isNull

    @Test
    fun `a new reservation shows every field, most of them null`() {
        val reservation = reserveFile(content)

        val body = status(reservation.id)

        assertEquals(
            listOf(
                "id", "status", "queue_position", "progress", "eta_seconds", "segments", "estimated_size_bytes",
                "video_copied", "expires", "download_url", "error",
            ),
            body.propertyNames().toList(),
        )
        assertEquals("RESERVED", body["status"].asString())
        assertEquals(reservation.json["expires"].asString(), body["expires"].asString())
        listOf("queue_position", "progress", "eta_seconds", "segments", "download_url", "error")
            .forEach { assertTrue(body.isNullField(it)) { it } }
    }

    @ParameterizedTest
    @EnumSource(JobStatus::class)
    fun `expires depends on the status`(state: JobStatus) {
        val id = reserveFile(content).id
        val finished = clock.instant().plusSeconds(7200)
        set(id, "status = '${state.name}', upload_completed_at = 1, download_expires_at = ${finished.epochSecond}")
        if (state == JobStatus.FAILED) set(id, "error_code = 'ENCODE_FAILED', error_message = 'boom'")
        if (state == JobStatus.EXPIRED) clock.advance(Duration.ofSeconds(86_400))

        val body = status(id)

        assertEquals(state.name, body["status"].asString())
        val expected = when (state) {
            JobStatus.RESERVED, JobStatus.UPLOADING, JobStatus.EXPIRED -> "2026-01-02T00:00:00Z"
            JobStatus.FINISHED -> finished.toString()
            else -> null
        }
        assertEquals(expected, body["expires"].takeUnless { it.isNull }?.asString())
        assertEquals(state == JobStatus.FINISHED, !body["download_url"].isNull)
        assertEquals(state == JobStatus.FAILED, !body["error"].isNull)
        assertEquals(state in JobStatus.PENDING_WORK, !body["queue_position"].isNull)
    }

    @Test
    fun `a finished job links to a download signed for its deadline`() {
        val id = reserveFile(content).id
        val deadline = clock.instant().plusSeconds(100)
        set(id, "status = 'FINISHED', download_expires_at = ${deadline.epochSecond}")

        val body = status(id)

        assertEquals(
            signedUrls.url("http://localhost:$port", id, deadline, Purpose.DOWNLOAD), body["download_url"].asString(),
        )
        assertEquals(1.0, body["progress"].asDouble())
    }

    @Test
    fun `unknown and malformed ids are not found`() {
        assertEquals(404, statusCode(UUID.randomUUID()))
        val response = get("/v1/transcodes/nonsense")
        assertEquals(404, response.statusCode())
        assertEquals("application/problem+json", response.header("Content-Type"))
    }

    @Test
    fun `a correct upload is queued`() {
        val reservation = reserveFile(content)
        patch(reservation.uploadUrl, 0, content)

        waitUntil("the job leaves VERIFYING") { jobs.find(reservation.id)!!.status != JobStatus.VERIFYING }

        // The scheduler may already have picked it up, so only failure to verify is ruled out here.
        val job = jobs.find(reservation.id)!!
        assertTrue(job.errorCode?.name !in setOf("HASH_MISMATCH", "SIZE_MISMATCH"))
    }

    @Test
    fun `a wrong hash fails the job and deletes the file`() {
        val reservation = reserveFile(content, sha256 = sha256(byteArrayOf(1)))
        assertEquals(200, patch(reservation.uploadUrl, 0, content).statusCode())

        waitUntil("verification fails") { jobs.find(reservation.id)!!.status == JobStatus.FAILED }

        val body = status(reservation.id)
        assertEquals("HASH_MISMATCH", body["error"]["code"].asString())
        assertTrue("SHA-256" in body["error"]["message"].asString())
        assertTrue(body.isNullField("expires"))
        assertFalse(Files.exists(storage.upload(reservation.id)))
        assertEquals(0, jobs.find(reservation.id)!!.reservedBytes)
        assertEquals(409, patch(reservation.uploadUrl, 500, byteArrayOf(1)).statusCode())
    }

    @Test
    fun `a file of the wrong size fails verification`() {
        val id = reserveFile(content).id
        Files.write(storage.upload(id), content.copyOf(499))
        set(id, "status = 'VERIFYING', upload_completed_at = 1")

        verification.verify(id)

        assertEquals("SIZE_MISMATCH", status(id)["error"]["code"].asString())
        assertFalse(Files.exists(storage.upload(id)))
    }

    @Test
    fun `queue positions follow the order of upload completion`() {
        val ids = (1..3).map { reserveFile(content).id }
        listOf(ids[2], ids[0], ids[1]).forEachIndexed { order, id ->
            set(id, "status = 'QUEUED', upload_completed_at = ${order + 1}")
        }

        assertEquals(listOf(1, 2, 0), ids.map { status(it)["queue_position"].asInt() })

        set(ids[1], "status = 'TRANSCODING'")
        assertEquals(listOf(2, 0, 1), listOf(ids[0], ids[1], ids[2]).map { status(it)["queue_position"].asInt() })
    }

    @Test
    fun `the queue lists pending jobs from its head on, as their status shows them`() {
        val ids = (1..3).map { reserveFile(content).id }
        listOf("VERIFYING", "TRANSCODING", "QUEUED").forEachIndexed { index, state ->
            set(ids[index], "status = '$state', upload_completed_at = ${index + 1}, width = 1920, height = 1080, " +
                "estimated_frames = 150, estimated_duration = 6")
        }

        val response = get("/v1/transcodes")

        assertEquals(200, response.statusCode()) { String(response.body()) }
        assertEquals("no-store", response.header("Cache-Control"))
        val listed = response.json()["jobs"].toList()
        assertEquals(listOf(ids[1], ids[0], ids[2]).map(UUID::toString), listed.map { it["id"].asString() })
        assertEquals(listOf(0, 1, 2), listed.map { it["queue_position"].asInt() })
        assertTrue(listed.none { it["eta_seconds"].isNull })
        assertEquals(listOf(ids[1], ids[0], ids[2]).map(::status), listed)
    }

    @ParameterizedTest
    @EnumSource(JobStatus::class)
    fun `the queue holds only jobs that are uploaded and not done`(state: JobStatus) {
        val id = reserveFile(content).id
        set(id, "status = '${state.name}', upload_completed_at = 1")

        val listed = get("/v1/transcodes").json()["jobs"].toList()

        val expected = if (state in JobStatus.PENDING_WORK) listOf(id.toString()) else emptyList()
        assertEquals(expected, listed.map { it["id"].asString() })
    }

    @Test
    fun `progress and eta of a split job come from its segments`() {
        val id = reserveFile(content).id
        set(id, "status = 'TRANSCODING', upload_completed_at = 1, width = 1920, height = 1080")
        listOf("'DONE', 0", "'IN_PROGRESS', 50", "'PENDING', 0").forEachIndexed { index, state ->
            db.write {
                it.sql(
                    "INSERT INTO segments (job_id, idx, status, done_frames, src_path, out_path, start_us, " +
                        "duration, frames) VALUES (?, $index, $state, 'a', 'b', 0, 1, 100)",
                ).param(id.toString()).update()
            }
        }

        val body = status(id)

        assertEquals(0.5, body["progress"].asDouble())
        assertEquals(1, body["segments"]["done"].asInt())
        assertEquals(3, body["segments"]["total"].asInt())
        // 150 frames left, two segments in parallel, seeded at 15.68 fps each for 1080p "fast".
        assertEquals(5, body["eta_seconds"].asLong())
    }

    @Test
    fun `an unused upload shows EXPIRED for the grace period and then disappears`() {
        val reservation = reserveFile(content)
        patch(reservation.uploadUrl, 0, content.copyOf(100))
        clock.advance(Duration.ofSeconds(86_400))

        val body = status(reservation.id)

        assertEquals("EXPIRED", body["status"].asString())
        assertTrue(Instant.parse(body["expires"].asString()) <= clock.instant())
        assertFalse(Files.exists(storage.partialUpload(reservation.id)))
        assertEquals(0, jobs.find(reservation.id)!!.reservedBytes)
        assertEquals(410, head(reservation.uploadUrl).statusCode())

        clock.advance(Duration.ofSeconds(3_599))
        assertEquals("EXPIRED", status(reservation.id)["status"].asString())
        clock.advance(Duration.ofSeconds(1))
        assertEquals(404, statusCode(reservation.id))
        assertNull(jobs.find(reservation.id))
        assertEquals(410, head(reservation.uploadUrl).statusCode())
    }

    @Test
    fun `a job first looked at after the grace period is simply gone`() {
        val id = reserveFile(content).id
        clock.advance(Duration.ofDays(3))

        assertEquals(404, statusCode(id))
        assertNull(jobs.find(id))
    }

    @Test
    fun `expired reservations free their slot and disk space`() {
        disk.usable.set(content.size * 3L * 3)
        repeat(3) { reserveFile(content) }
        assertEquals(503, postJson("/v1/transcodes", reservationBody(size = 500)).statusCode())

        clock.advance(Duration.ofSeconds(86_400))

        assertEquals(201, postJson("/v1/transcodes", reservationBody(size = 500)).statusCode())
    }

    @Test
    fun `after the download deadline status is 404 and the output is deleted`() {
        val id = reserveFile(content).id
        val output = storage.outputs.resolve("$id.mp4")
        Files.write(output, content)
        set(id, "status = 'FINISHED', download_expires_at = ${clock.instant().plusSeconds(60).epochSecond}")
        clock.advance(Duration.ofSeconds(59))
        assertEquals(200, statusCode(id))

        clock.advance(Duration.ofSeconds(1))

        assertEquals(404, statusCode(id))
        assertFalse(Files.exists(output))
        assertNull(jobs.find(id))
    }
}
