package me.knighthat.transcode

import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.security.Purpose
import me.knighthat.transcode.security.SignedUrls
import me.knighthat.transcode.support.IntegrationTest
import me.knighthat.transcode.support.MutableClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.springframework.beans.factory.annotation.Autowired
import java.net.URI
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors

class ReserveTest : IntegrationTest() {

    @Autowired
    private lateinit var jobs: JobRepository

    @Autowired
    private lateinit var signedUrls: SignedUrls

    private fun reserve(body: String = reservationBody()) = postJson("/v1/transcodes", body)

    @Test
    fun `reserving returns 201 with a signed upload url and the upload deadline`() {
        val response = reserve()

        assertEquals(201, response.statusCode())
        val body = response.json()
        val id = UUID.fromString(body["id"].asString())
        assertEquals(4, id.version())
        assertEquals("RESERVED", body["status"].asString())
        assertEquals("2026-01-02T00:00:00Z", body["expires"].asString())
        assertEquals("http://localhost:$port/v1/transcodes/$id", response.header("Location"))

        val upload = URI.create(body["upload_url"].asString())
        assertEquals("/v1/uploads/$id", upload.path)
        val query = upload.query.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
        val expires = Instant.parse("2026-01-02T00:00:00Z")
        assertEquals(expires.epochSecond.toString(), query["exp"])
        assertTrue(signedUrls.isValid(id, expires, Purpose.UPLOAD, query.getValue("sig")))

        val job = jobs.find(id)!!
        assertEquals(86_400, job.retentionSeconds)
        assertEquals(3000, job.reservedBytes)
        assertEquals(192, job.output.audioBitrateKbps)
        assertEquals(MutableClock.START, job.createdAt)
    }

    @Test
    fun `copy codecs, keep and an explicit retention are accepted and stored`() {
        val response = reserve(
            reservationBody(
                container = "mkv", video = """{"codec":"copy"}""", audio = """{"codec":"copy"}""",
                otherStreams = "keep", retention = 3600, sha256 = "AB".repeat(32),
            ),
        )

        assertEquals(201, response.statusCode())
        val job = jobs.find(UUID.fromString(response.json()["id"].asString()))!!
        assertEquals(3600, job.retentionSeconds)
        assertEquals("ab".repeat(32), job.sha256)
        assertTrue(job.output.copiesVideo)
    }

    @Test
    fun `retention bounds are inclusive`() {
        assertEquals(201, reserve(reservationBody(retention = 3600)).statusCode())
        assertEquals(201, reserve(reservationBody(retention = 604_800)).statusCode())
    }

    @TestFactory
    fun `every invalid reservation is rejected with a specific problem detail`(): List<DynamicTest> {
        val ok = reservationBody()
        fun video(json: String) = reservationBody(video = json)
        val cases = listOf(
            Triple("not json", "{", "not valid JSON"),
            Triple("array body", "[]", "must be a JSON object"),
            Triple("empty body", "", "must be a JSON object"),
            Triple("trailing tokens", "$ok {}", "not valid JSON"),
            Triple("duplicate key", """{"file":{},"file":{}}""", "not valid JSON"),
            Triple("unknown field", ok.dropLast(1) + ""","extra":1}""", "Unknown field \"extra\""),
            Triple("no file", """{"output":{}}""", "file is required"),
            Triple("no output", """{"file":{"size":1,"sha256":"${"a".repeat(64)}"}}""", "output is required"),
            Triple("no size", ok.replace("\"size\":1000,", ""), "file.size is required"),
            Triple("size zero", reservationBody(size = 0), "greater than 0"),
            Triple("size negative", reservationBody(size = -1), "greater than 0"),
            Triple("size too big", reservationBody(size = 68_719_476_737), "exceeds the maximum"),
            Triple("size string", ok.replace("\"size\":1000", "\"size\":\"1000\""), "file.size must be an integer"),
            Triple("size fraction", ok.replace("\"size\":1000", "\"size\":1.5"), "file.size must be an integer"),
            Triple("size overflow", ok.replace("\"size\":1000", "\"size\":99999999999999999999"), "must be an integer"),
            Triple("short hash", reservationBody(sha256 = "a".repeat(63)), "64 hexadecimal"),
            Triple("non-hex hash", reservationBody(sha256 = "g".repeat(64)), "64 hexadecimal"),
            Triple("bad container", reservationBody(container = "avi"), "output.container must be one of"),
            Triple("bad video codec", video("""{"codec":"mpeg4","preset":"fast","crf":23}"""), "video.codec must be"),
            Triple("missing preset", video("""{"codec":"libx265","crf":23}"""), "output.video.preset is required"),
            Triple("bad preset", video("""{"codec":"libx265","preset":"placebo","crf":23}"""), "preset must be one"),
            Triple("missing crf", video("""{"codec":"libx265","preset":"fast"}"""), "output.video.crf is required"),
            Triple("crf low", video("""{"codec":"libx265","preset":"fast","crf":17}"""), "between 18 and 35"),
            Triple("crf high", video("""{"codec":"libx265","preset":"fast","crf":36}"""), "between 18 and 35"),
            Triple("crf string", video("""{"codec":"libx265","preset":"fast","crf":"23"}"""), "crf must be an integer"),
            Triple("copy with preset", video("""{"codec":"copy","preset":"fast"}"""), "preset must be absent"),
            Triple("copy with crf", video("""{"codec":"copy","crf":23}"""), "crf must be absent"),
            Triple("copy with null crf", video("""{"codec":"copy","crf":null}"""), "crf must be absent"),
            Triple("bad audio codec", reservationBody(audio = """{"codec":"mp3"}"""), "audio.codec must be one"),
            Triple("audio options", reservationBody(audio = """{"codec":"aac","bitrate":1}"""), "Unknown field"),
            Triple(
                "force not a boolean",
                reservationBody().replace("\"drop\"", "\"drop\",\"force\":\"yes\""),
                "output.force must be true or false",
            ),
            Triple("bad other_streams", reservationBody(otherStreams = "all"), "\"drop\" or \"keep\""),
            Triple("retention low", reservationBody(retention = 3599), "between 3600 and 604800"),
            Triple("retention high", reservationBody(retention = 604_801), "between 3600 and 604800"),
            Triple("retention null", ok.dropLast(1) + ""","retention":null}""", "retention must be an integer"),
        )
        return cases.map { (name, body, expected) ->
            DynamicTest.dynamicTest(name) {
                val response = reserve(body)
                assertEquals(400, response.statusCode())
                assertEquals("application/problem+json", response.header("Content-Type"))
                val detail = response.json()["detail"].asString()
                assertTrue(expected in detail) { "Expected \"$expected\" in \"$detail\"" }
                assertEquals(0, db.jdbc.sql("SELECT COUNT(*) FROM jobs").query(Int::class.java).single())
            }
        }
    }

    @Test
    fun `a body that is not declared as json is refused`() {
        val response = postJson("/v1/transcodes", reservationBody(), contentType = "text/plain")

        assertEquals(415, response.statusCode())
        assertEquals("application/problem+json", response.header("Content-Type"))
    }

    @Test
    fun `an oversized body is refused`() {
        assertEquals(413, reserve(" ".repeat(20_000)).statusCode())
    }

    @Test
    fun `a full queue answers 503 with Retry-After`() {
        repeat(3) { assertEquals(201, reserve().statusCode()) }

        val response = reserve()

        assertEquals(503, response.statusCode())
        assertEquals("60", response.header("Retry-After"))
        assertTrue("queue is full" in response.json()["detail"].asString())
    }

    @Test
    fun `finished and failed jobs do not occupy a slot`() {
        repeat(3) { assertEquals(201, reserve().statusCode()) }
        db.write { it.sql("UPDATE jobs SET status = 'FINISHED'").update() }
        repeat(3) { assertEquals(201, reserve().statusCode()) }
        db.write { it.sql("UPDATE jobs SET status = 'FAILED' WHERE status = 'RESERVED'").update() }

        assertEquals(201, reserve().statusCode())
    }

    @Test
    fun `concurrent reservations never overshoot the cap`() {
        val statuses = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            (1..40).map { executor.submit<Int> { reserve().statusCode() } }.map { it.get() }
        }

        assertEquals(3, statuses.count { it == 201 })
        assertEquals(37, statuses.count { it == 503 })
        assertEquals(3, db.jdbc.sql("SELECT COUNT(*) FROM jobs").query(Int::class.java).single())
    }

    @Test
    fun `disk space already reserved by other jobs is not handed out twice`() {
        disk.usable.set(5_999)
        assertEquals(201, reserve(reservationBody(size = 1000)).statusCode())

        val response = reserve(reservationBody(size = 1000))

        assertEquals(503, response.statusCode())
        assertTrue("disk space" in response.json()["detail"].asString())
        disk.usable.set(6_000)
        assertEquals(201, reserve(reservationBody(size = 1000)).statusCode())
    }
}
