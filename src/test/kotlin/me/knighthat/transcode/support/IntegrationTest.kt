package me.knighthat.transcode.support

import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import me.knighthat.transcode.job.Database
import me.knighthat.transcode.pipeline.JobRunner
import me.knighthat.transcode.storage.DiskSpace
import me.knighthat.transcode.storage.Storage
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class MutableClock(start: Instant = START) : Clock() {
    private val now = AtomicReference(start)

    override fun instant(): Instant = now.get()

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    fun advance(duration: Duration) {
        now.updateAndGet { it.plus(duration) }
    }

    fun reset() = now.set(START)

    companion object {
        val START: Instant = Instant.parse("2026-01-01T00:00:00Z")
    }
}

class FakeDiskSpace : DiskSpace {
    val usable = AtomicLong(PLENTY)

    override fun usableBytes(): Long = usable.get()

    companion object {
        const val PLENTY = 1L shl 50
    }
}

@TestConfiguration
class TestOverrides {
    @Bean
    @Primary
    fun testClock() = MutableClock()

    @Bean
    @Primary
    fun testDisk() = FakeDiskSpace()
}

/** A running server on a random port, a controllable clock and an empty database for every test. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestOverrides::class)
abstract class IntegrationTest {
    @LocalServerPort
    protected var port = 0

    @Autowired
    protected lateinit var clock: MutableClock

    @Autowired
    protected lateinit var disk: FakeDiskSpace

    @Autowired
    protected lateinit var db: Database

    @Autowired
    protected lateinit var storage: Storage

    @Autowired
    protected lateinit var mapper: ObjectMapper

    @Autowired
    protected lateinit var runner: JobRunner

    protected val http: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

    @BeforeEach
    fun resetState() {
        // Nothing processes jobs unless a test asks for it, so that tests can arrange states by hand.
        FfmpegControl.reset()
        runner.pause()
        clock.reset()
        disk.usable.set(FakeDiskSpace.PLENTY)
        db.write {
            it.sql("DELETE FROM jobs").update()
            // Fixed speeds in place of the startup benchmark, which the tests turn off.
            it.sql("DELETE FROM throughput").update()
            listOf("720p" to 30.0, "1080p" to 15.0, "2160p" to 4.0).forEach { (resolution, fps) ->
                it.sql("INSERT INTO throughput VALUES ('libx265', 'fast', ?, ?, 0)").params(resolution, fps).update()
            }
        }
    }

    protected fun url(path: String): URI =
        URI.create(if (path.startsWith("http")) path else "http://localhost:$port$path")

    protected fun send(request: HttpRequest.Builder): HttpResponse<ByteArray> =
        http.send(request.timeout(Duration.ofSeconds(60)).build(), HttpResponse.BodyHandlers.ofByteArray())

    protected fun get(path: String, vararg headers: Pair<String, String>): HttpResponse<ByteArray> =
        send(HttpRequest.newBuilder(url(path)).GET().apply { headers.forEach { header(it.first, it.second) } })

    protected fun postJson(path: String, body: String, contentType: String = "application/json") =
        send(
            HttpRequest.newBuilder(url(path)).header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofString(body)),
        )

    protected fun HttpResponse<ByteArray>.json(): JsonNode = mapper.readTree(body())

    protected fun HttpResponse<ByteArray>.header(name: String): String? = headers().firstValue(name).orElse(null)

    protected fun reservationBody(
        size: Long = 1000,
        sha256: String = "a".repeat(64),
        container: String = "mp4",
        video: String = """{"codec":"libx265","preset":"fast","crf":28}""",
        audio: String = """{"codec":"aac"}""",
        otherStreams: String = "drop",
        retention: Long? = null,
        force: Boolean? = null,
    ): String = """{"file":{"size":$size,"sha256":"$sha256"},"output":{"container":"$container","video":$video,""" +
        """"audio":$audio,"other_streams":"$otherStreams"""" +
        (force?.let { ""","force":$it""" } ?: "") + "}" +
        (retention?.let { ""","retention":$it""" } ?: "") + "}"

    class Reservation(val id: UUID, val uploadUrl: String, val json: JsonNode)

    protected fun reserveFile(
        content: ByteArray,
        container: String = "mp4",
        video: String = """{"codec":"libx265","preset":"fast","crf":28}""",
        audio: String = """{"codec":"aac"}""",
        otherStreams: String = "drop",
        retention: Long? = null,
        sha256: String = sha256(content),
        size: Long = content.size.toLong(),
        force: Boolean? = null,
    ): Reservation {
        val response = postJson(
            "/v1/transcodes",
            reservationBody(size, sha256, container, video, audio, otherStreams, retention, force),
        )
        check(response.statusCode() == 201) { String(response.body()) }
        val json = response.json()
        return Reservation(UUID.fromString(json["id"].asString()), json["upload_url"].asString(), json)
    }

    protected fun head(path: String) =
        send(HttpRequest.newBuilder(url(path)).method("HEAD", HttpRequest.BodyPublishers.noBody()))

    protected fun patch(
        path: String,
        offset: Long?,
        bytes: ByteArray,
        contentType: String = "application/offset+octet-stream",
        chunked: Boolean = false,
    ): HttpResponse<ByteArray> {
        val body = if (chunked) {
            HttpRequest.BodyPublishers.ofInputStream { bytes.inputStream() }
        } else {
            HttpRequest.BodyPublishers.ofByteArray(bytes)
        }
        val request = HttpRequest.newBuilder(url(path)).header("Content-Type", contentType).method("PATCH", body)
        offset?.let { request.header("Upload-Offset", it.toString()) }
        return send(request)
    }

    protected fun waitUntil(what: String, timeout: Duration = Duration.ofSeconds(60), condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting until $what" }
            Thread.sleep(50)
        }
    }

    companion object {
        const val SECRET = "test-signing-secret-0123456789-abcdef"
        val STORAGE: Path = Files.createTempDirectory("transcode-test")

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("transcode.signing-secret") { SECRET }
            registry.add("transcode.storage-dir") { STORAGE.toString() }
            registry.add("transcode.segment-seconds") { 2 }
            registry.add("transcode.max-queue-size") { 3 }
            registry.add("transcode.concurrent-segments") { 2 }
            registry.add("transcode.threads-per-segment") { 2 }
            registry.add("transcode.ffmpeg-home") { FfmpegControl.home.toString() }
            registry.add("transcode.stall-timeout-seconds") { 8 }
            registry.add("transcode.benchmark-enabled") { false }
            // Tests sweep by hand, at the moment they choose.
            registry.add("transcode.sweep-interval-seconds") { 86_400 }
        }
    }
}
