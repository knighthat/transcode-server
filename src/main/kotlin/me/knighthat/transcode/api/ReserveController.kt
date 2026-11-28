package me.knighthat.transcode.api

import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.servlet.http.HttpServletRequest
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.job.ReservationService
import me.knighthat.transcode.security.Purpose
import me.knighthat.transcode.security.SignedUrls
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.support.ServletUriComponentsBuilder
import java.net.URI
import java.time.Instant
import java.util.UUID

data class ReserveResponse(
    val id: UUID,
    val status: JobStatus,
    @get:JsonProperty("upload_url") val uploadUrl: String,
    val expires: Instant,
)

@RestController
class ReserveController(
    private val parser: ReserveRequestParser,
    private val reservations: ReservationService,
    private val signedUrls: SignedUrls,
) {
    @PostMapping("/v1/transcodes", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun reserve(request: HttpServletRequest): ResponseEntity<ReserveResponse> {
        // Read with a hard limit: this body is a few hundred bytes, whatever the client claims.
        val body = request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
        if (body.size > MAX_BODY_BYTES) {
            throw ApiException(HttpStatus.CONTENT_TOO_LARGE, "The request body exceeds $MAX_BODY_BYTES bytes.")
        }
        val job = reservations.reserve(parser.parse(body))
        val base = ServletUriComponentsBuilder.fromContextPath(request).toUriString()
        return ResponseEntity.created(URI.create("$base/v1/transcodes/${job.id}")).body(
            ReserveResponse(
                id = job.id,
                status = job.status,
                uploadUrl = signedUrls.url(base, job.id, job.uploadExpiresAt, Purpose.UPLOAD),
                expires = job.uploadExpiresAt,
            ),
        )
    }

    private companion object {
        const val MAX_BODY_BYTES = 16 * 1024
    }
}
