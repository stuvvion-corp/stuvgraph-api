package org.stuvvion.stuvgraph.shared.adapter.input.web

import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.bind.support.WebExchangeBindException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebInputException
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.EntitlementException
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import org.stuvvion.stuvgraph.shared.domain.QuotaExceededException
import org.stuvvion.stuvgraph.shared.domain.UpstreamUnavailableException

/** Formato de error compatible con el CMS PHP: `{code, message}` (+ `errors` en validación). */
data class ErrorResponse(val code: String, val message: String, val errors: Map<String, String>? = null)

@RestControllerAdvice
class ApiExceptionHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    private fun r(s: HttpStatus, code: String, msg: String, errors: Map<String, String>? = null) =
        ResponseEntity.status(s).body(ErrorResponse(code, msg, errors))

    @ExceptionHandler(NotFoundException::class) fun nf(e: NotFoundException) = r(HttpStatus.NOT_FOUND, "not_found", e.message ?: "not found")
    @ExceptionHandler(ConflictException::class) fun cf(e: ConflictException) = r(HttpStatus.CONFLICT, "conflict", e.message ?: "conflict")
    @ExceptionHandler(InvalidInputException::class) fun bad(e: InvalidInputException) =
        r(HttpStatus.UNPROCESSABLE_CONTENT, "validation_failed", e.message ?: "invalid input", e.errors.ifEmpty { null })
    @ExceptionHandler(ForbiddenOperationException::class) fun fo(e: ForbiddenOperationException) = r(HttpStatus.FORBIDDEN, "forbidden", e.message ?: "forbidden")
    @ExceptionHandler(EntitlementException::class) fun en(e: EntitlementException) = r(HttpStatus.PAYMENT_REQUIRED, "plan_required", e.message ?: "plan does not allow this")
    @ExceptionHandler(QuotaExceededException::class) fun q(e: QuotaExceededException) = r(HttpStatus.TOO_MANY_REQUESTS, "quota_exceeded", e.message ?: "quota exceeded")
    @ExceptionHandler(UpstreamUnavailableException::class) fun up(e: UpstreamUnavailableException) = r(HttpStatus.SERVICE_UNAVAILABLE, "upstream_unavailable", e.message ?: "try again later")
    @ExceptionHandler(WebExchangeBindException::class) fun bind(e: WebExchangeBindException) =
        r(HttpStatus.UNPROCESSABLE_CONTENT, "validation_failed", "invalid input", e.fieldErrors.associate { it.field to (it.defaultMessage ?: "invalid") })
    @ExceptionHandler(ServerWebInputException::class) fun input(e: ServerWebInputException) = r(HttpStatus.BAD_REQUEST, "invalid_input", "malformed request")
    /** Rutas inexistentes (404), método (405) o tipo de contenido (415) no admitidos: son errores de quien llama, no un 500. */
    @ExceptionHandler(ResponseStatusException::class) fun status(e: ResponseStatusException): ResponseEntity<ErrorResponse> {
        val s = HttpStatus.resolve(e.statusCode.value()) ?: HttpStatus.INTERNAL_SERVER_ERROR
        if (s.is5xxServerError) log.error("unhandled {}", e.javaClass.name)
        return r(s, s.name.lowercase(), s.reasonPhrase.lowercase())
    }
    @ExceptionHandler(Exception::class) fun other(e: Exception): ResponseEntity<ErrorResponse> {
        log.error("unhandled {}", e.javaClass.name)
        return r(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "unexpected error")
    }
}
