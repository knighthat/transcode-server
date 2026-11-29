package me.knighthat.transcode

import me.knighthat.transcode.observability.StartupChecks
import me.knighthat.transcode.media.FfmpegBinaries
import me.knighthat.transcode.media.ProcessRunner
import me.knighthat.transcode.support.FfmpegControl
import me.knighthat.transcode.support.FfmpegControl.Stage
import me.knighthat.transcode.support.PipelineTest
import me.knighthat.transcode.support.TestMedia
import me.knighthat.transcode.support.testProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ObservabilityTest : PipelineTest() {

    private fun metric(name: String): Double {
        val response = get("/actuator/metrics/$name")
        assertEquals(200, response.statusCode()) { name }
        return response.json()["measurements"][0]["value"].asDouble()
    }

    @Test
    fun `health reports up`() {
        val response = get("/actuator/health")

        assertEquals(200, response.statusCode())
        assertEquals("UP", response.json()["status"].asString())
    }

    @Test
    fun `metrics follow the queue and the active job without naming it`() {
        assertEquals(0.0, metric("transcode.queue.size"))
        assertEquals(0.0, metric("transcode.job.active"))
        FfmpegControl.gate(Stage.ENCODE, pass = 1)
        val id = submit(TestMedia.simple(), video = """{"codec":"libx265","preset":"fast","crf":30}""")
        waitUntil("one segment is done") { status(id)["segments"].path("done").asInt() == 1 }

        assertEquals(1.0, metric("transcode.queue.size"))
        assertEquals(1.0, metric("transcode.job.active"))
        assertEquals(1.0, metric("transcode.segments.done"))
        assertEquals(2.0, metric("transcode.segments.total"))
        assertEquals(3.0 * java.nio.file.Files.size(TestMedia.simple()), metric("transcode.disk.reserved"))
        assertEquals(disk.usable.get().toDouble(), metric("transcode.disk.free"))
        listOf("/actuator/health", "/actuator/metrics", "/actuator/metrics/http.server.requests").forEach {
            assertFalse(id.toString() in String(get(it).body())) { "$it exposes the job id" }
        }

        FfmpegControl.openGate(Stage.ENCODE)
        finish(id)
        assertEquals(0.0, metric("transcode.disk.reserved"))
    }

    @Test
    fun `a missing ffprobe stops startup`() {
        assertThrows(Exception::class.java) {
            StartupChecks(
                testProperties(), FfmpegBinaries("ffmpeg", "/nonexistent/ffprobe"), ProcessRunner(),
            )
        }
    }
}
