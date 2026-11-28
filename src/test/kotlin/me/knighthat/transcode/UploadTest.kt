package me.knighthat.transcode

import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.security.Purpose
import me.knighthat.transcode.security.SignedUrls
import me.knighthat.transcode.support.IntegrationTest
import me.knighthat.transcode.support.TestMedia
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.io.OutputStream
import java.net.Socket
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import kotlin.random.Random

class UploadTest : IntegrationTest() {

    @Autowired
    private lateinit var jobs: JobRepository

    @Autowired
    private lateinit var signedUrls: SignedUrls

    private val content = Random(1).nextBytes(1000)

    private fun status(id: UUID) = jobs.find(id)!!.status

    private fun offsetOf(url: String) = head(url).header("Upload-Offset")!!.toLong()

    /** Starts a PATCH on a raw socket and sends only part of the announced body. */
    private fun startPatch(url: String, offset: Long, announced: Int, first: ByteArray): Pair<Socket, OutputStream> {
        val target = url(url)
        val socket = Socket("localhost", port)
        socket.soTimeout = 30_000
        val out = socket.getOutputStream()
        out.write(
            (
                "PATCH ${target.rawPath}?${target.rawQuery} HTTP/1.1\r\nHost: localhost\r\n" +
                    "Content-Type: application/offset+octet-stream\r\nUpload-Offset: $offset\r\n" +
                    "Content-Length: $announced\r\nConnection: close\r\n\r\n"
                ).toByteArray(),
        )
        out.write(first)
        out.flush()
        return socket to out
    }

    @Test
    fun `HEAD reports progress of a fresh upload`() {
        val reservation = reserveFile(content)

        val response = head(reservation.uploadUrl)

        assertEquals(200, response.statusCode())
        assertEquals("0", response.header("Upload-Offset"))
        assertEquals("1000", response.header("Upload-Length"))
        assertEquals("no-store", response.header("Cache-Control"))
        assertEquals("1.0.0", response.header("Tus-Resumable"))
    }

    @Test
    fun `a file uploaded in chunks is stored byte for byte and promoted only when complete`() {
        val reservation = reserveFile(content)
        val url = reservation.uploadUrl

        val first = patch(url, 0, content.copyOfRange(0, 400))
        assertEquals(204, first.statusCode())
        assertEquals("400", first.header("Upload-Offset"))
        assertEquals(JobStatus.UPLOADING, status(reservation.id))
        assertTrue(Files.exists(storage.partialUpload(reservation.id)))
        assertFalse(Files.exists(storage.upload(reservation.id)))

        assertEquals(204, patch(url, 400, content.copyOfRange(400, 900), chunked = true).statusCode())
        assertEquals(900, offsetOf(url))

        val last = patch(url, 900, content.copyOfRange(900, 1000))
        assertEquals(200, last.statusCode())
        assertEquals("1000", last.header("Upload-Offset"))
        val body = last.json()
        assertEquals(reservation.id.toString(), body["id"].asString())
        assertTrue(body["status"].asString() in setOf("VERIFYING", "QUEUED"))
        assertEquals(0, body["queue_position"].asInt())
        assertTrue(body.has("eta_seconds") && body["eta_seconds"].isNull) { "random bytes give no basis for an ETA" }
        assertFalse(Files.exists(storage.partialUpload(reservation.id)))
        assertArrayEquals(content, Files.readAllBytes(storage.upload(reservation.id)))
    }

    @Test
    fun `an empty chunk changes nothing`() {
        val reservation = reserveFile(content)

        assertEquals(204, patch(reservation.uploadUrl, 0, ByteArray(0)).statusCode())

        assertEquals(JobStatus.RESERVED, status(reservation.id))
    }

    @Test
    fun `an interrupted request keeps what arrived and can be resumed`() {
        val reservation = reserveFile(content)
        val url = reservation.uploadUrl

        startPatch(url, 0, announced = 1000, first = content.copyOfRange(0, 300)).first.use {
            waitUntil("the first bytes are acknowledged") { status(reservation.id) == JobStatus.UPLOADING }
        }
        waitUntil("the server notices the dropped connection") {
            offsetOf(url) == 300L && patch(url, 300, ByteArray(0)).statusCode() == 204
        }

        assertEquals(200, patch(url, 300, content.copyOfRange(300, 1000)).statusCode())
        assertArrayEquals(content, Files.readAllBytes(storage.upload(reservation.id)))
    }

    @Test
    fun `a wrong offset is a conflict that names the right one`() {
        val reservation = reserveFile(content)
        patch(reservation.uploadUrl, 0, content.copyOfRange(0, 100))

        listOf(0L, 99L, 101L).forEach {
            val response = patch(reservation.uploadUrl, it, content.copyOfRange(100, 200))
            assertEquals(409, response.statusCode())
            assertEquals("100", response.header("Upload-Offset"))
            assertTrue("does not match" in response.json()["detail"].asString())
        }
        assertEquals(100, offsetOf(reservation.uploadUrl))
    }

    @Test
    fun `the offset header and content type are required`() {
        val url = reserveFile(content).uploadUrl

        assertEquals(400, patch(url, null, content).statusCode())
        assertEquals(400, patch(url, -1, content).statusCode())
        val wrongType = patch(url, 0, content, contentType = "application/octet-stream")
        assertEquals(415, wrongType.statusCode())
        assertEquals("application/offset+octet-stream", wrongType.header("Accept-Patch"))
        assertEquals(0, offsetOf(url))
    }

    @Test
    fun `bytes beyond the declared size are refused and not stored`() {
        val reservation = reserveFile(content)
        val url = reservation.uploadUrl
        patch(url, 0, content.copyOfRange(0, 600))

        listOf(false, true).forEach { chunked ->
            val response = patch(url, 600, ByteArray(401), chunked = chunked)
            assertEquals(413, response.statusCode()) { "chunked=$chunked" }
            assertEquals(600, offsetOf(url))
        }
        assertEquals(600, Files.size(storage.partialUpload(reservation.id)))

        assertEquals(200, patch(url, 600, content.copyOfRange(600, 1000)).statusCode())
        assertArrayEquals(content, Files.readAllBytes(storage.upload(reservation.id)))
    }

    @Test
    fun `an oversized chunk that spans several buffers leaves nothing behind`() {
        val big = Random(2).nextBytes(1_000_000)
        val reservation = reserveFile(big)

        assertEquals(413, patch(reservation.uploadUrl, 0, big + ByteArray(1), chunked = true).statusCode())

        assertEquals(0, offsetOf(reservation.uploadUrl))
        assertEquals(200, patch(reservation.uploadUrl, 0, big).statusCode())
    }

    @Test
    fun `an undersized upload stays open`() {
        val reservation = reserveFile(content)

        assertEquals(204, patch(reservation.uploadUrl, 0, content.copyOfRange(0, 999)).statusCode())

        assertEquals(JobStatus.UPLOADING, status(reservation.id))
    }

    @Test
    fun `no more data is accepted once the upload is complete`() {
        val reservation = reserveFile(content)
        patch(reservation.uploadUrl, 0, content)

        assertEquals(409, patch(reservation.uploadUrl, 1000, byteArrayOf(1)).statusCode())
        assertEquals(409, patch(reservation.uploadUrl, 0, content).statusCode())
        assertEquals("1000", head(reservation.uploadUrl).header("Upload-Offset"))
    }

    @Test
    fun `only one request at a time may write`() {
        val reservation = reserveFile(content)
        val url = reservation.uploadUrl
        val (socket, out) = startPatch(url, 0, announced = 1000, first = content.copyOfRange(0, 300))

        socket.use {
            waitUntil("the first request is writing") { status(reservation.id) == JobStatus.UPLOADING }
            assertEquals(409, patch(url, 300, content.copyOfRange(300, 400)).statusCode())

            out.write(content, 300, 700)
            out.flush()
            assertTrue(socket.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 200"))
        }
    }

    @Test
    fun `the signature is checked on every request`() {
        val reservation = reserveFile(content)
        val url = reservation.uploadUrl
        val path = "/v1/uploads/${reservation.id}"
        val deadline = jobs.find(reservation.id)!!.uploadExpiresAt
        val downloadSignature = signedUrls.signature(reservation.id, deadline, Purpose.DOWNLOAD)

        val bad = listOf(
            path,
            "$path?exp=${deadline.epochSecond}",
            url.dropLast(2),
            url.replace("exp=${deadline.epochSecond}", "exp=${deadline.epochSecond + 3600}"),
            url.replace("exp=${deadline.epochSecond}", "exp=soon"),
            "$path?exp=${deadline.epochSecond}&sig=$downloadSignature",
            url.replace(reservation.id.toString(), UUID.randomUUID().toString()),
        )

        bad.forEach {
            assertEquals(403, head(it).statusCode()) { it }
            assertEquals(403, patch(it, 0, content).statusCode()) { it }
        }
        assertEquals(0, offsetOf(url))
    }

    @Test
    fun `a signed url for another deadline of the same job is refused`() {
        val reservation = reserveFile(content)
        val other = jobs.find(reservation.id)!!.uploadExpiresAt.plusSeconds(60)

        val url = signedUrls.url("http://localhost:$port", reservation.id, other, Purpose.UPLOAD)

        assertEquals(403, head(url).statusCode())
    }

    @Test
    fun `unknown ids are not found`() {
        val deadline = clock.instant().plusSeconds(60)
        val url = signedUrls.url("http://localhost:$port", UUID.randomUUID(), deadline, Purpose.UPLOAD)

        assertEquals(404, head(url).statusCode())
        assertEquals(404, head("/v1/uploads/..%2Fetc").let { if (it.statusCode() == 400) 404 else it.statusCode() })
        assertEquals(404, head("/v1/uploads/not-an-id?exp=1&sig=x").statusCode())
    }

    @Test
    fun `the url stops working at the deadline`() {
        val reservation = reserveFile(content)
        patch(reservation.uploadUrl, 0, content.copyOfRange(0, 10))
        clock.advance(Duration.ofSeconds(86_399))
        assertEquals(204, patch(reservation.uploadUrl, 10, content.copyOfRange(10, 20)).statusCode())

        clock.advance(Duration.ofSeconds(1))

        assertEquals(410, head(reservation.uploadUrl).statusCode())
        assertEquals(JobStatus.EXPIRED, status(reservation.id))
        assertFalse(Files.exists(storage.partialUpload(reservation.id)))
        val response = patch(reservation.uploadUrl, 20, content.copyOfRange(20, 30))
        assertEquals(410, response.statusCode())
        assertTrue("deadline" in response.json()["detail"].asString())
    }

    @Test
    fun `a request in flight when the deadline passes may finish`() {
        val reservation = reserveFile(content)
        val (socket, out) = startPatch(reservation.uploadUrl, 0, announced = 1000, first = content.copyOfRange(0, 1))

        socket.use {
            waitUntil("the request is writing") { status(reservation.id) == JobStatus.UPLOADING }
            clock.advance(Duration.ofDays(2))
            out.write(content, 1, 999)
            out.flush()

            assertTrue(socket.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 200"))
        }
        assertArrayEquals(content, Files.readAllBytes(storage.upload(reservation.id)))
    }

    @Test
    fun `the completion response estimates the time for a readable video`() {
        val video = Files.readAllBytes(TestMedia.simple())
        val first = reserveFile(video)
        val second = reserveFile(video)

        val firstBody = patch(first.uploadUrl, 0, video).json()
        // Keep the first job unfinished so that the second one has something ahead of it.
        db.write { it.sql("UPDATE jobs SET status = 'VERIFYING' WHERE id = ?").param(first.id.toString()).update() }
        val secondBody = patch(second.uploadUrl, 0, video).json()

        assertNotNull(firstBody["eta_seconds"].takeUnless { it.isNull })
        assertEquals(0, firstBody["queue_position"].asInt())
        assertEquals(1, secondBody["queue_position"].asInt())
        assertTrue(secondBody["eta_seconds"].asLong() >= firstBody["eta_seconds"].asLong())
        assertEquals(120, jobs.find(first.id)!!.estimatedFrames)
    }
}
