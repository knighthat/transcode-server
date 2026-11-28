package me.knighthat.transcode

import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.job.SegmentRepository
import me.knighthat.transcode.job.SegmentStatus
import me.knighthat.transcode.lifecycle.Recovery
import me.knighthat.transcode.lifecycle.Sweeper
import me.knighthat.transcode.support.FfmpegControl
import me.knighthat.transcode.support.FfmpegControl.Stage
import me.knighthat.transcode.support.PipelineTest
import me.knighthat.transcode.support.TestMedia
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

class LifecycleTest : PipelineTest() {

    @Autowired
    private lateinit var jobs: JobRepository

    @Autowired
    private lateinit var segments: SegmentRepository

    @Autowired
    private lateinit var sweeper: Sweeper

    @Autowired
    private lateinit var recovery: Recovery

    private val content = ByteArray(300) { it.toByte() }

    private val encode = """{"codec":"libx265","preset":"fast","crf":30}"""

    private fun set(id: UUID, assignments: String) =
        db.write { it.sql("UPDATE jobs SET $assignments WHERE id = ?").param(id.toString()).update() }

    private fun file(path: Path): Path {
        Files.createDirectories(path.parent)
        return Files.write(path, byteArrayOf(1))
    }

    @Test
    fun `the sweeper expires unused uploads and removes them after the grace period`() {
        val reservation = reserveFile(content)
        patch(reservation.uploadUrl, 0, content.copyOf(100))
        val id = reservation.id

        clock.advance(Duration.ofSeconds(86_399))
        sweeper.sweep()
        assertEquals(JobStatus.UPLOADING, jobs.find(id)!!.status)

        clock.advance(Duration.ofSeconds(1))
        sweeper.sweep()
        assertEquals(JobStatus.EXPIRED, jobs.find(id)!!.status)
        assertEquals(emptyList<Path>(), leftovers(id))

        clock.advance(Duration.ofSeconds(3_599))
        sweeper.sweep()
        assertEquals(JobStatus.EXPIRED, jobs.find(id)!!.status)
        clock.advance(Duration.ofSeconds(1))
        sweeper.sweep()
        assertNull(jobs.find(id))
    }

    @Test
    fun `the sweeper removes finished jobs past their deadline`() {
        val id = reserveFile(content).id
        set(id, "status = 'FINISHED', download_expires_at = ${clock.instant().plusSeconds(100).epochSecond}")
        val output = file(storage.outputs.resolve("$id.mp4"))

        sweeper.sweep()
        assertTrue(Files.exists(output))
        clock.advance(Duration.ofSeconds(100))
        sweeper.sweep()

        assertFalse(Files.exists(output))
        assertNull(jobs.find(id))
    }

    @Test
    fun `orphaned files are deleted, needed and foreign files are not`() {
        val nobody = UUID.randomUUID()
        val orphans = listOf(
            file(storage.uploads.resolve("$nobody.part")),
            file(storage.uploads.resolve("$nobody.upload")),
            file(storage.work.resolve("$nobody/src00000.nut")),
            file(storage.outputs.resolve("$nobody.mkv")),
            file(storage.outputs.resolve("$nobody.mp4.tmp")),
        )
        val failed = reserveFile(content).id
        set(failed, "status = 'FAILED'")
        val finished = reserveFile(content).id
        val deadline = clock.instant().plusSeconds(100).epochSecond
        set(finished, "status = 'FINISHED', download_expires_at = $deadline")
        val splitting = reserveFile(content).id
        set(splitting, "status = 'SPLITTING', upload_completed_at = 1")
        val uploading = reserveFile(content).id

        val stale = listOf(
            file(storage.outputs.resolve("$failed.mp4")),
            file(storage.uploads.resolve("$finished.upload")),
            file(storage.work.resolve("$finished/seg00000.mp4")),
            file(storage.outputs.resolve("$finished.mp4.tmp")),
        )
        val needed = listOf(
            file(storage.outputs.resolve("$finished.mp4")),
            file(storage.uploads.resolve("$splitting.upload")),
            file(storage.work.resolve("$splitting/src00000.nut")),
            file(storage.uploads.resolve("$uploading.part")),
            file(storage.uploads.resolve("notes.txt")),
            file(storage.outputs.resolve("$nobody.avi")),
        )

        sweeper.sweep()

        (orphans + stale).forEach { assertFalse(Files.exists(it)) { "$it should be gone" } }
        needed.forEach { assertTrue(Files.exists(it)) { "$it should remain" } }
        assertFalse(Files.exists(storage.work.resolve(nobody.toString())))
    }

    @Test
    fun `an upload promoted just before a crash is verified after the restart`() {
        val id = reserveFile(content).id
        Files.write(storage.upload(id), content)

        recovery.recover()

        waitUntil("verification ends") { jobs.find(id)!!.status !in setOf(JobStatus.UPLOADING, JobStatus.VERIFYING) }
        assertEquals(JobStatus.QUEUED, jobs.find(id)!!.status)
    }

    @Test
    fun `a job interrupted during verification is verified again`() {
        val id = reserveFile(content).id
        Files.write(storage.upload(id), content)
        set(id, "status = 'VERIFYING', upload_completed_at = 1")

        recovery.recover()

        waitUntil("verification ends") { jobs.find(id)!!.status == JobStatus.QUEUED }
    }

    @Test
    fun `an interrupted split starts again from nothing`() {
        val source = Files.readAllBytes(TestMedia.simple())
        val id = reserveFile(source, video = encode).id
        Files.write(storage.upload(id), source)
        set(id, "status = 'SPLITTING', upload_completed_at = 1")
        val junk = file(storage.work.resolve("$id/src00099.nut"))

        recovery.recover()
        runner.resume()

        assertEquals(120, decodedFrames(finish(id).file))
        assertFalse(Files.exists(junk))
    }

    @Test
    fun `an interrupted remux is done again`() {
        val source = Files.readAllBytes(TestMedia.simple())
        val id = reserveFile(source, video = """{"codec":"copy"}""", audio = """{"codec":"copy"}""").id
        Files.write(storage.upload(id), source)
        set(id, "status = 'MERGING', upload_completed_at = 1")
        file(storage.outputs.resolve("$id.mp4.tmp"))

        recovery.recover()
        runner.resume()

        assertEquals(120, decodedFrames(finish(id).file))
    }

    /** Runs a job up to the point where one segment is done and the others are being encoded. */
    private fun partlyTranscoded(): UUID {
        val source = TestMedia.build(
            "ten-seconds.mp4", "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=30:duration=10", "-c:v", "libx264",
            "-pix_fmt", "yuv420p", "-g", "30",
        )
        FfmpegControl.gate(Stage.ENCODE, pass = 1)
        val id = submit(source, video = encode)
        waitUntil("one segment is done and two are running") {
            segments.list(id).let { list ->
                list.count { it.status == SegmentStatus.DONE } == 1 &&
                    list.count { it.status == SegmentStatus.IN_PROGRESS } == 2
            }
        }
        return id
    }

    @Test
    fun `stopping hands segments back without spending an attempt`() {
        val id = partlyTranscoded()

        runner.pause()

        val list = segments.list(id)
        assertEquals(JobStatus.TRANSCODING, jobs.find(id)!!.status)
        assertEquals(1, list.count { it.status == SegmentStatus.DONE })
        assertEquals(0, list.count { it.status == SegmentStatus.IN_PROGRESS })
        assertTrue(list.filter { it.status == SegmentStatus.PENDING }.all { it.attempt == 0 })
    }

    @Test
    fun `recovery resumes a transcode without redoing finished segments`() {
        val id = partlyTranscoded()
        runner.pause()
        val done = segments.list(id).single { it.status == SegmentStatus.DONE }
        // What a hard crash would leave behind.
        db.write {
            it.sql("UPDATE segments SET status = 'IN_PROGRESS', attempt = 1 WHERE job_id = ? AND status = 'PENDING'")
                .param(id.toString()).update()
        }
        val stray = file(storage.work.resolve("$id/seg00003.mp4.tmp"))

        recovery.recover()
        assertFalse(Files.exists(stray))
        assertEquals(0, segments.list(id).count { it.status == SegmentStatus.IN_PROGRESS })
        FfmpegControl.openGate(Stage.ENCODE)
        runner.resume()

        assertEquals(300, decodedFrames(finish(id).file))
        val runs = FfmpegControl.invocations(Stage.ENCODE).count { done.sourceName in it && id.toString() in it }
        assertEquals(1, runs)
    }

    @Test
    fun `losing the output of a finished segment fails the job, as its source is gone`() {
        val id = partlyTranscoded()
        runner.pause()
        val done = segments.list(id).single { it.status == SegmentStatus.DONE }
        Files.delete(storage.workDirectory(id).resolve(done.outputName))

        recovery.recover()

        // Its source was deleted after the encode, so the job cannot be completed.
        assertEquals(JobStatus.FAILED, jobs.find(id)!!.status)
        assertEquals("INTERNAL", status(id)["error"]["code"].asString())
        assertEquals(emptyList<Path>(), leftovers(id))
    }
}
