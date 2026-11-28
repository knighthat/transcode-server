package me.knighthat.transcode.api

import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus

/** An error that is reported to the client as Problem Details; [detail] must be safe to show. */
class ApiException(
    val status: HttpStatus,
    val detail: String,
    val headers: Map<String, String> = emptyMap(),
) : RuntimeException(detail) {

    fun httpHeaders(): HttpHeaders = HttpHeaders().also { target -> headers.forEach(target::set) }

    companion object {
        fun badRequest(detail: String) = ApiException(HttpStatus.BAD_REQUEST, detail)

        fun forbidden(detail: String) = ApiException(HttpStatus.FORBIDDEN, detail)

        fun notFound(detail: String = "No such resource.") = ApiException(HttpStatus.NOT_FOUND, detail)

        fun conflict(detail: String, headers: Map<String, String> = emptyMap()) =
            ApiException(HttpStatus.CONFLICT, detail, headers)

        fun gone(detail: String) = ApiException(HttpStatus.GONE, detail)

        fun unavailable(detail: String, retryAfterSeconds: Long) = ApiException(
            HttpStatus.SERVICE_UNAVAILABLE, detail, mapOf(HttpHeaders.RETRY_AFTER to retryAfterSeconds.toString()),
        )
    }
}
