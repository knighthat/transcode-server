package me.knighthat.transcode.api

import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.servlet.http.HttpServletRequest
import me.knighthat.transcode.job.ErrorCode
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.job.JobView
import me.knighthat.transcode.job.StatusService
import me.knighthat.transcode.security.Purpose
import me.knighthat.transcode.security.SignedUrls
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.support.ServletUriComponentsBuilder
import java.time.Instant
import java.util.UUID

data class SegmentCounts(val done: Int, val total: Int)

data class JobError(val code: ErrorCode, val message: String)

data class StatusResponse(
    val id: UUID,
    val status: JobStatus,
    @get:JsonProperty("queue_position") val queuePosition: Int?,
    val progress: Double?,
    @get:JsonProperty("eta_seconds") val etaSeconds: Long?,
    val segments: SegmentCounts?,
    /** Only while transcoding, from the first finished segment on. */
    @get:JsonProperty("estimated_size_bytes") val estimatedSizeBytes: Long?,
    /** Also true when the server chose to copy; that is decided when the upload is verified. */
    @get:JsonProperty("video_copied") val videoCopied: Boolean,
    val expires: Instant?,
    @get:JsonProperty("download_url") val downloadUrl: String?,
    val error: JobError?,
)

data class QueueResponse(val jobs: List<StatusResponse>)

@RestController
class StatusController(private val status: StatusService, private val signedUrls: SignedUrls) {

    @GetMapping("/v1/transcodes/{id}")
    fun status(@PathVariable id: String, request: HttpServletRequest): ResponseEntity<StatusResponse> {
        val view = status.view(parseJobId(id)) ?: throw ApiException.notFound("No such job.")
        val job = view.job
        val downloadUrl = if (job.status == JobStatus.FINISHED) {
            val base = ServletUriComponentsBuilder.fromContextPath(request).toUriString()
            signedUrls.url(base, job.id, job.downloadExpiresAt!!, Purpose.DOWNLOAD)
        } else {
            null
        }
        return uncached(response(view, downloadUrl))
    }

    /** Pending jobs only, so none of them has a download. */
    @GetMapping("/v1/transcodes")
    fun queue(): ResponseEntity<QueueResponse> =
        uncached(QueueResponse(status.queued().map { response(it, downloadUrl = null) }))

    private fun <T : Any> uncached(body: T): ResponseEntity<T> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body)

    private fun response(view: JobView, downloadUrl: String?): StatusResponse {
        val job = view.job
        return StatusResponse(
            id = job.id,
            status = job.status,
            queuePosition = view.queue.position,
            progress = view.progress,
            etaSeconds = view.queue.etaSeconds,
            segments = view.segments?.let { SegmentCounts(it.done, it.total) },
            videoCopied = job.output.copiesVideo,
            estimatedSizeBytes = view.estimatedSizeBytes,
            expires = view.expires,
            downloadUrl = downloadUrl,
            error = job.errorCode?.takeIf { job.status == JobStatus.FAILED }
                ?.let { JobError(it, job.errorMessage.orEmpty()) },
        )
    }
}
