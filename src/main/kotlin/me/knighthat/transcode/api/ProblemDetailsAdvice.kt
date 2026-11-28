package me.knighthat.transcode.api

import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler

/** The superclass turns Spring MVC's own errors (405, 415, ...) into Problem Details as well. */
@RestControllerAdvice
class ProblemDetailsAdvice : ResponseEntityExceptionHandler() {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(ApiException::class)
    fun handle(e: ApiException): ResponseEntity<ProblemDetail> =
        ResponseEntity.status(e.status)
            .headers(e.httpHeaders())
            .body(ProblemDetail.forStatusAndDetail(e.status, e.detail))

    @ExceptionHandler(Exception::class)
    fun handleUnexpected(e: Exception): ResponseEntity<ProblemDetail> {
        log.error("Unhandled error", e)
        val status = HttpStatus.INTERNAL_SERVER_ERROR
        return ResponseEntity.status(status)
            .body(ProblemDetail.forStatusAndDetail(status, "The server failed to handle the request."))
    }
}
