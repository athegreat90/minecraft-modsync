package de.alexandermora.modsync.server.common

import de.alexandermora.modsync.protocol.Failure
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.server.ResponseStatusException

/**
 * Aborts with 409 Conflict.
 *
 * @param message Reason reported to the caller.
 * @return Never returns.
 */
fun reject(message: String): Nothing = throw ResponseStatusException(HttpStatus.CONFLICT, message)

/**
 * Aborts with 409 Conflict unless [ok].
 *
 * @param ok Condition that must hold.
 * @param message Reason reported when it does not.
 */
fun requireState(ok: Boolean, message: String) {
    if (!ok) reject(message)
}

/**
 * Aborts with 404 Not Found.
 *
 * @return Never returns.
 */
fun notFound(): Nothing = throw ResponseStatusException(HttpStatus.NOT_FOUND)

/**
 * Aborts with 401 Unauthorized.
 *
 * @return Never returns.
 */
fun unauthorized(): Nothing = throw ResponseStatusException(HttpStatus.UNAUTHORIZED)

/**
 * Aborts with 404 Not Found unless [ok]; used to hide inaccessible resources.
 *
 * @param ok Condition that must hold.
 */
fun found(ok: Boolean) {
    if (!ok) notFound()
}

/**
 * Names the authenticated principal of the current request.
 *
 * @return The principal name (user, device owner or agent UUID); aborts with 401 when unauthenticated.
 */
fun actor(): String = SecurityContextHolder.getContext().authentication?.name ?: unauthorized()

/**
 * Runs a command and answers with the `true` acknowledgement expected by the wire protocol.
 *
 * @param command Action to perform.
 * @return Always `true`.
 */
inline fun acknowledged(command: () -> Unit): Boolean {
    command()
    return true
}

/**
 * Aborts with 503 and a protocol [Failure] body: the request was valid but cannot be completed right now.
 *
 * @property code Stable failure code.
 * @property retryAfterSeconds Sent as `Retry-After` when set.
 * @param message Reason reported to the caller; never database or provider details.
 * @param cause Underlying failure, kept for logs only.
 */
class ServiceUnavailable(
    val code: String,
    message: String,
    val retryAfterSeconds: Long? = null,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/**
 * Aborts with 409 and a protocol [Failure] body: the request conflicts with what the server can store, and repeating it
 * unchanged fails the same way.
 *
 * @property code Stable failure code.
 * @param message Reason reported to the caller; never database details.
 * @param cause Underlying failure, kept for logs only.
 */
class Conflict(
    val code: String,
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/** Maps request errors to protocol failure bodies. */
@RestControllerAdvice
class Errors {
    /**
     * Maps a temporary refusal to a 503 with its stable code and, when known, how long to wait.
     *
     * @param error The refusal.
     * @param request Failing request, whose correlation id is returned for support.
     * @return Failure body with the refusal's code and message.
     */
    @ExceptionHandler(ServiceUnavailable::class)
    fun unavailable(
        error: ServiceUnavailable,
        request: HttpServletRequest
    ): ResponseEntity<Failure> {
        val response = ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        error.retryAfterSeconds?.let { response.header(HttpHeaders.RETRY_AFTER, it.toString()) }
        return response.body(Failure(error.code, error.message.orEmpty(), request.getAttribute("correlationId")?.toString().orEmpty()))
    }

    /**
     * Maps a typed conflict to a 409 with its stable code.
     *
     * @param error The conflict.
     * @param request Failing request, whose correlation id is returned for support.
     * @return Failure body with the conflict's code and message.
     */
    @ExceptionHandler(Conflict::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun conflict(
        error: Conflict,
        request: HttpServletRequest
    ) = Failure(error.code, error.message.orEmpty(), request.getAttribute("correlationId")?.toString().orEmpty())

    /**
     * Maps malformed or invalid payloads to a 400 without echoing the offending input.
     *
     * @param request Failing request, whose correlation id is returned for support.
     * @return Failure body with code `INVALID_REQUEST`.
     */
    @ExceptionHandler(IllegalArgumentException::class, HttpMessageNotReadableException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun invalid(request: HttpServletRequest) =
        Failure("INVALID_REQUEST", "Invalid request payload", request.getAttribute("correlationId")?.toString().orEmpty())
}
