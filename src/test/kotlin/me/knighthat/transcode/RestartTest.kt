package me.knighthat.transcode

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import me.knighthat.transcode.support.FfmpegControl
import me.knighthat.transcode.support.FfmpegControl.Stage
import me.knighthat.transcode.support.IntegrationTest
import me.knighthat.transcode.support.TestMedia
import me.knighthat.transcode.support.sha256
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The real application in its own process, configured through environment variables, stopped and restarted. */
class RestartTest {
    @TempDir
    private lateinit var storage: Path

    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val mapper = JsonMapper()
    private val port = ServerSocket(0).use { it.localPort }
    private val base = "http://localhost:$port"
    private var server: Process? = null

    @BeforeEach
    fun reset() = FfmpegControl.reset()

    @AfterEach
    fun cleanUp() {
        server?.let(::killHard)
    }

    /** With [awaitHealth] off, returns as soon as the port accepts connections, before any request was made. */
    private fun start(awaitHealth: Boolean = true) {
        val builder = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Djava.io.tmpdir=${System.getProperty("java.io.tmpdir")}",
            "-cp", System.getProperty("java.class.path"), "me.knighthat.transcode.ApplicationKt",
        )
        builder.environment().putAll(
            mapOf(
                "PORT" to port.toString(), "SIGNING_SECRET" to IntegrationTest.SECRET,
                "STORAGE_DIR" to storage.toString(), "FFMPEG_PATH" to FfmpegControl.executable.toString(),
                "SEGMENT_SECONDS" to "2", "CONCURRENT_SEGMENTS" to "2", "THREADS_PER_SEGMENT" to "2",
                "BENCHMARK_ENABLED" to "false",
            ),
        )
        val log = storage.resolve("server.log").toFile()
        server = builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log)).start()
        waitUntil("the server answers") {
            check(server!!.isAlive) { log.readText() }
            runCatching {
                if (awaitHealth) {
                    send(HttpRequest.newBuilder(URI("$base/actuator/health"))).statusCode() == 200
                } else {
                    Socket("localhost", port).use { true }
                }
            }.getOrDefault(false)
        }
    }

    /** `kill -9`, children included, as when a container or machine dies. */
    private fun killHard(process: Process) {
        val children = process.descendants().toList()
        process.destroyForcibly().waitFor(30, TimeUnit.SECONDS)
        children.forEach { it.destroyForcibly() }
    }

    private fun send(request: HttpRequest.Builder): HttpResponse<ByteArray> =
        http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())

    private fun json(request: HttpRequest.Builder): JsonNode = mapper.readTree(send(request).body())

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting until $what" }
            Thread.sleep(100)
        }
    }

    private fun segmentRows(): List<Pair<String, Int>> =
        DriverManager.getConnection("jdbc:sqlite:${storage.resolve("transcode.db")}").use { connection ->
            val rows = connection.createStatement().executeQuery("SELECT status, attempt FROM segments ORDER BY idx")
            buildList { while (rows.next()) add(rows.getString(1) to rows.getInt(2)) }
        }

    /**
     * Every kind of request at once against a process that has not served anything yet. On Java 21 such a burst
     * once deadlocked all virtual-thread carriers while serializers were being built for the first time.
     */
    @RepeatedTest(3)
    fun `a burst of requests against a cold server is answered`() {
        start(awaitHealth = false)
        val reserve = """{"file":{"size":10,"sha256":"${"a".repeat(64)}"},"output":{"container":"mp4",""" +
            """"video":{"codec":"copy"},"audio":{"codec":"copy"},"other_streams":"drop"}}"""
        val unknown = "00000000-0000-4000-8000-000000000000"
        val requests: List<() -> HttpRequest.Builder> = listOf(
            {
                HttpRequest.newBuilder(URI("$base/v1/transcodes")).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(reserve))
            },
            { HttpRequest.newBuilder(URI("$base/v1/transcodes/$unknown")) },
            { HttpRequest.newBuilder(URI("$base/v1/uploads/$unknown?exp=1&sig=x")) },
            { HttpRequest.newBuilder(URI("$base/v1/downloads/$unknown?exp=1&sig=x")) },
            { HttpRequest.newBuilder(URI("$base/nothing")) },
            { HttpRequest.newBuilder(URI("$base/actuator/health")) },
            { HttpRequest.newBuilder(URI("$base/actuator/metrics/transcode.queue.size")) },
        )

        val statuses = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            (0 until 140).map { n ->
                executor.submit<Int> {
                    send(requests[n % requests.size]().timeout(Duration.ofSeconds(30))).statusCode()
                }
            }.map { it.get() }
        }

        assertEquals(0, statuses.count { it >= 500 && it != 503 }) { statuses.toString() }
        // The queue holds ten jobs.
        assertEquals(10, statuses.count { it == 201 })
    }

    @ParameterizedTest(name = "graceful={0}")
    @ValueSource(booleans = [true, false])
    fun `a restart in the middle of a job resumes without redoing finished segments`(graceful: Boolean) {
        val source = Files.readAllBytes(
            TestMedia.build(
                "restart.mp4", "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=30:duration=10", "-f", "lavfi",
                "-i", "sine=duration=10", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "30", "-c:a", "aac",
            ),
        )
        start()
        FfmpegControl.gate(Stage.ENCODE, pass = 2)
        val reservation = json(
            HttpRequest.newBuilder(URI("$base/v1/transcodes")).header("Content-Type", "application/json").POST(
                HttpRequest.BodyPublishers.ofString(
                    """{"file":{"size":${source.size},"sha256":"${sha256(source)}"},"output":{"container":"mp4",""" +
                        """"video":{"codec":"libx265","preset":"fast","crf":30},"audio":{"codec":"aac"},""" +
                        """"other_streams":"drop"}}""",
                ),
            ),
        )
        val id = reservation["id"].asString()
        send(
            HttpRequest.newBuilder(URI(reservation["upload_url"].asString()))
                .header("Content-Type", "application/offset+octet-stream").header("Upload-Offset", "0")
                .method("PATCH", HttpRequest.BodyPublishers.ofByteArray(source)),
        )
        fun status() = json(HttpRequest.newBuilder(URI("$base/v1/transcodes/$id")))
        waitUntil("two segments are done and two are running") {
            val states = runCatching { segmentRows().map { it.first } }.getOrDefault(emptyList())
            states.count { it == "DONE" } == 2 && states.count { it == "IN_PROGRESS" } == 2
        }
        val encodedBefore = FfmpegControl.invocations(Stage.ENCODE).size

        val process = server!!
        if (graceful) {
            val children = process.descendants().toList()
            process.destroy()
            check(process.waitFor(60, TimeUnit.SECONDS)) { "The server did not stop" }
            waitUntil("ffmpeg is gone") { children.none { it.isAlive } }
            val rows = segmentRows()
            assertFalse(rows.any { it.first == "IN_PROGRESS" })
            assertEquals(listOf(0), rows.filter { it.first == "PENDING" }.map { it.second }.distinct())
        } else {
            killHard(process)
            assertEquals(2, segmentRows().count { it.first == "IN_PROGRESS" })
        }

        FfmpegControl.openGate(Stage.ENCODE)
        start()
        waitUntil("the job ends") { status()["status"].asString() in setOf("FINISHED", "FAILED") }

        val done = status()
        assertEquals("FINISHED", done["status"].asString()) { storage.resolve("server.log").toFile().readText() }
        val total = done["segments"]["total"].asInt()
        // Before the stop: two finished and two cut off. Afterwards only the unfinished ones are encoded.
        assertEquals(4, encodedBefore)
        assertEquals(encodedBefore + total - 2, FfmpegControl.invocations(Stage.ENCODE).size)
        val file = storage.resolve("download.mp4")
        Files.write(file, send(HttpRequest.newBuilder(URI(done["download_url"].asString()))).body())
        val frames = TestMedia.run(
            listOf(
                "ffprobe", "-v", "error", "-count_frames", "-select_streams", "v:0", "-show_entries",
                "stream=nb_read_frames", "-of", "csv=p=0", file.toString(),
            ),
        ).trim().trimEnd(',')
        assertEquals("300", frames)
    }
}
