package me.knighthat.transcode

import me.knighthat.transcode.codec.Container
import me.knighthat.transcode.job.Eta
import me.knighthat.transcode.job.Job
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.job.OtherStreams
import me.knighthat.transcode.job.OutputSpec
import me.knighthat.transcode.job.QueueService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class QueueAndEtaTest {

    private fun job(status: JobStatus) = Job(
        id = UUID.randomUUID(), status = status, createdAt = Instant.EPOCH, size = 1, sha256 = "",
        output = OutputSpec(Container.MP4, "libx265", "fast", 28, "aac", 192, OtherStreams.DROP),
        retentionSeconds = 1, uploadExpiresAt = Instant.EPOCH, receivedBytes = 1, reservedBytes = 0,
        uploadCompletedAt = Instant.EPOCH, downloadExpiresAt = null, errorCode = null, errorMessage = null,
        estimatedFrames = null, estimatedDurationSeconds = null, width = null, height = null, progress = null,
    )

    private fun position(pending: List<Job>, of: Job) = QueueService.jobsAhead(pending, of.id)?.size

    @Test
    fun `waiting jobs queue in upload-completion order`() {
        val pending = listOf(job(JobStatus.QUEUED), job(JobStatus.VERIFYING), job(JobStatus.QUEUED))

        assertEquals(listOf(0, 1, 2), pending.map { position(pending, it) })
    }

    @Test
    fun `the active job is at the head even if an earlier upload is still verifying`() {
        val verifying = job(JobStatus.VERIFYING)
        val active = job(JobStatus.TRANSCODING)
        val queued = job(JobStatus.QUEUED)
        val pending = listOf(verifying, active, queued)

        assertEquals(0, position(pending, active))
        assertEquals(1, position(pending, verifying))
        assertEquals(2, position(pending, queued))
        assertEquals(listOf(active, verifying), QueueService.jobsAhead(pending, queued.id))
    }

    @Test
    fun `a job that is not pending has no position`() {
        assertNull(QueueService.jobsAhead(listOf(job(JobStatus.QUEUED)), UUID.randomUUID()))
    }

    @Test
    fun `resolution buckets`() {
        assertEquals("720p", Eta.resolutionBucket(160, 90))
        assertEquals("720p", Eta.resolutionBucket(1280, 720))
        assertEquals("1080p", Eta.resolutionBucket(1920, 1080))
        assertEquals("1080p", Eta.resolutionBucket(1080, 1920))
        assertEquals("1440p", Eta.resolutionBucket(2560, 1440))
        assertEquals("2160p", Eta.resolutionBucket(3840, 2160))
        assertEquals("4320p", Eta.resolutionBucket(7680, 4320))
    }

    @Test
    fun `encode time is frames over total throughput`() {
        assertEquals(125.0, Eta.encodeSeconds(1000, 2.0, 4))
        assertEquals(0.0, Eta.encodeSeconds(-5, 2.0, 4))
    }

    @Test
    fun `there is no estimate without a basis`() {
        assertNull(Eta.encodeSeconds(1000, null, 4))
        assertNull(Eta.encodeSeconds(1000, 0.0, 4))
        assertNull(Eta.encodeSeconds(1000, 2.0, 0))
        assertNull(Eta.total(listOf(10.0, null)))
    }

    @Test
    fun `totals are rounded up`() {
        assertEquals(31, Eta.total(listOf(10.2, 20.1)))
    }

    @Test
    fun `parallelism is limited by the number of segments`() {
        assertEquals(1, Eta.expectedParallelism(100.0, 180, 4))
        assertEquals(3, Eta.expectedParallelism(500.0, 180, 4))
        assertEquals(4, Eta.expectedParallelism(7200.0, 180, 4))
        assertEquals(1, Eta.expectedParallelism(null, 180, 4))
    }
}
