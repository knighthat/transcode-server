package me.knighthat.transcode.api

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import me.knighthat.transcode.job.Job
import me.knighthat.transcode.job.JobLifecycle
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.security.Purpose
import me.knighthat.transcode.security.SignedUrls
import me.knighthat.transcode.storage.Storage
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.Instant
import java.util.UUID

@RestController
class DownloadController(
    private val signedUrls: SignedUrls,
    private val lifecycle: JobLifecycle,
    private val storage: Storage,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @RequestMapping("/v1/downloads/{id}", method = [RequestMethod.GET, RequestMethod.HEAD])
    fun download(
        @PathVariable id: String,
        @RequestParam(required = false) exp: String?,
        @RequestParam(required = false) sig: String?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val job = authorize(parseJobId(id), exp?.toLongOrNull(), sig)
        val container = job.output.container
        val file = try {
            FileChannel.open(storage.output(job.id, container), StandardOpenOption.READ)
        } catch (e: NoSuchFileException) {
            throw ApiException.notFound("The file is no longer available.")
        }
        // The open channel stays readable even if the file expires and is deleted while it is being sent.
        file.use { channel ->
            val size = channel.size()
            val tag = "\"${job.id}-$size\""
            response.setHeader(HttpHeaders.ETAG, tag)
            response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes")
            response.setHeader(
                HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"${job.id}.${container.extension}\"",
            )

            if (matches(request.getHeader(HttpHeaders.IF_NONE_MATCH), tag)) {
                response.status = HttpStatus.NOT_MODIFIED.value()
                return
            }
            val head = request.method == "HEAD"
            // Ranges apply to GET only, and only if the client's copy is of this very file.
            val ifRange = request.getHeader(HttpHeaders.IF_RANGE)
            val header = request.getHeader(HttpHeaders.RANGE).takeIf { !head && (ifRange == null || ifRange == tag) }
            val range = when (val parsed = ByteRange.parse(header, size)) {
                ByteRange.Unsatisfiable -> {
                    response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */$size")
                    throw ApiException(
                        HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE, "The range lies outside the file.",
                        mapOf(HttpHeaders.CONTENT_RANGE to "bytes */$size"),
                    )
                }
                is ByteRange.Part -> parsed
                ByteRange.Whole -> null
            }

            response.contentType = container.contentType
            val start = range?.first ?: 0
            val length = range?.let { it.last - it.first + 1 } ?: size
            if (range != null) {
                response.status = HttpStatus.PARTIAL_CONTENT.value()
                response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes ${range.first}-${range.last}/$size")
            }
            response.setContentLengthLong(length)
            if (!head) send(channel, start, length, response)
        }
    }

    private fun authorize(id: UUID, expires: Long?, signature: String?): Job {
        val deadline = expires?.let { runCatching { Instant.ofEpochSecond(it) }.getOrNull() }
        if (deadline == null || signature == null || !signedUrls.isValid(id, deadline, Purpose.DOWNLOAD, signature)) {
            throw ApiException.forbidden("The download URL signature is missing or invalid.")
        }
        // Reading the job applies its deadline: an expired output is deleted here if nothing has done so yet.
        val job = lifecycle.current(id)
        if (!clock.instant().isBefore(deadline) || job == null || job.status != JobStatus.FINISHED) {
            throw ApiException.notFound("The download is not available.")
        }
        if (job.downloadExpiresAt != deadline) throw ApiException.forbidden("The download URL does not match this job.")
        return job
    }

    private fun matches(ifNoneMatch: String?, tag: String): Boolean =
        ifNoneMatch?.split(',')?.map { it.trim().removePrefix("W/") }?.any { it == tag || it == "*" } == true

    private fun send(file: FileChannel, start: Long, length: Long, response: HttpServletResponse) {
        try {
            val target = Channels.newChannel(response.outputStream)
            var position = start
            var remaining = length
            while (remaining > 0) {
                val sent = file.transferTo(position, minOf(remaining, CHUNK_BYTES), target)
                if (sent <= 0) break
                position += sent
                remaining -= sent
            }
        } catch (e: IOException) {
            // Normally the client hanging up. The status line is out already, so there is nothing to answer.
            log.debug("Download aborted: {}", e.message)
        }
    }

    private companion object {
        const val CHUNK_BYTES = 1024L * 1024
    }
}
