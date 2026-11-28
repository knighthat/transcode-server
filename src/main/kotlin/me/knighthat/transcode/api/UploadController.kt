package me.knighthat.transcode.api

import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.servlet.http.HttpServletRequest
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.job.QueueService
import me.knighthat.transcode.upload.UploadService
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

data class UploadCompleteResponse(
    val id: UUID,
    val status: JobStatus,
    @get:JsonProperty("queue_position") val queuePosition: Int?,
    @get:JsonProperty("eta_seconds") val etaSeconds: Long?,
)

/** The upload resource, following the core protocol of tus 1.0. */
@RestController
@RequestMapping("/v1/uploads/{id}")
class UploadController(private val uploads: UploadService, private val queue: QueueService) {

    @RequestMapping(method = [RequestMethod.HEAD])
    fun offset(
        @PathVariable id: String,
        @RequestParam(required = false) exp: String?,
        @RequestParam(required = false) sig: String?,
    ): ResponseEntity<Void> {
        val job = uploads.authorize(parseJobId(id), exp?.toLongOrNull(), sig)
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .header(TUS_RESUMABLE, TUS_VERSION)
            .header(UPLOAD_OFFSET, job.receivedBytes.toString())
            .header(UPLOAD_LENGTH, job.size.toString())
            .build()
    }

    @RequestMapping(method = [RequestMethod.PATCH])
    fun append(
        @PathVariable id: String,
        @RequestParam(required = false) exp: String?,
        @RequestParam(required = false) sig: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        val contentType = request.contentType?.substringBefore(';')?.trim()
        if (!OFFSET_STREAM.equals(contentType, ignoreCase = true)) {
            throw ApiException(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Content-Type must be $OFFSET_STREAM.",
                mapOf(HttpHeaders.ACCEPT_PATCH to OFFSET_STREAM),
            )
        }
        val offset = request.getHeader(UPLOAD_OFFSET)?.toLongOrNull()?.takeIf { it >= 0 }
            ?: throw ApiException.badRequest("The Upload-Offset header must be a non-negative integer.")

        val job = uploads.append(
            parseJobId(id), exp?.toLongOrNull(), sig, offset, request.contentLengthLong, request.inputStream,
        )

        val complete = job.status !in JobStatus.UPLOADABLE
        val response = ResponseEntity.status(if (complete) HttpStatus.OK else HttpStatus.NO_CONTENT)
            .header(TUS_RESUMABLE, TUS_VERSION)
            .header(UPLOAD_OFFSET, job.receivedBytes.toString())
        if (!complete) return response.build()
        val view = queue.view(job)
        return response.body(UploadCompleteResponse(job.id, job.status, view.position, view.etaSeconds))
    }

    private companion object {
        const val UPLOAD_OFFSET = "Upload-Offset"
        const val UPLOAD_LENGTH = "Upload-Length"
        const val TUS_RESUMABLE = "Tus-Resumable"
        const val TUS_VERSION = "1.0.0"
        const val OFFSET_STREAM = "application/offset+octet-stream"
    }
}
