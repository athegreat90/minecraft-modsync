package de.alexandermora.modsync.server.common

import de.alexandermora.modsync.protocol.Failure
import de.alexandermora.modsync.protocol.ProviderDecodingError
import de.alexandermora.modsync.protocol.ProviderHttpError
import de.alexandermora.modsync.protocol.ProviderRateLimited
import de.alexandermora.modsync.protocol.ProviderUnavailable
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
import java.net.SocketTimeoutException
import java.net.http.HttpTimeoutException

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

/** Carries a recognized provider failure from [providerEndpoint] to the [Errors] provider handler. */
private class ProviderFailure(cause: Throwable) : RuntimeException(null, cause)

private fun Throwable.isProviderFailure() = this is ProviderUnavailable || this is ProviderHttpError

/**
 * Opts one REST entry point into typed provider error responses.
 *
 * Only a direct [ProviderUnavailable] or [ProviderHttpError], or one that is the immediate cause of a
 * [ResponseStatusException] or [ServiceUnavailable], is converted; everything else is rethrown unchanged.
 *
 * @param call The provider-backed operation.
 * @return The result of [call].
 */
internal fun <T> providerEndpoint(call: () -> T): T =
    try {
        call()
    } catch (error: ProviderHttpError) {
        throw ProviderFailure(error)
    } catch (error: ProviderUnavailable) {
        throw ProviderFailure(error)
    } catch (error: ResponseStatusException) {
        throw unwrapProvider(error)
    } catch (error: ServiceUnavailable) {
        throw unwrapProvider(error)
    }

/** Wraps the immediate provider cause of [error], or returns [error] itself when it has none. */
private fun unwrapProvider(error: RuntimeException): RuntimeException =
    error.cause?.takeIf { it.isProviderFailure() }?.let { ProviderFailure(it) } ?: error

/** Maps request errors to protocol failure bodies. */
@RestControllerAdvice
class Errors {
    /**
     * Maps a provider failure raised through [providerEndpoint] to its typed status, code and, when rate limited,
     * `Retry-After`, without exposing upstream diagnostics.
     *
     * @param error The marker carrying the provider cause.
     * @param request Failing request, whose correlation id is returned for support.
     * @return Failure body with a stable provider code.
     */
    @ExceptionHandler(ProviderFailure::class)
    fun provider(error: Exception, request: HttpServletRequest): ResponseEntity<Failure> {
        val causes = generateSequence(error.cause) { it.cause }.take(12).toList()
        val refusal = causes.filterIsInstance<ProviderHttpError>().firstOrNull()
        val limit = causes.filterIsInstance<ProviderRateLimited>().firstOrNull()

        fun reply(status: HttpStatus, code: String, message: String, retry: Long? = null): ResponseEntity<Failure> {
            val response = ResponseEntity.status(status)
            retry?.let { response.header(HttpHeaders.RETRY_AFTER, it.coerceIn(1, 60).toString()) }
            return response.body(Failure(code, message, request.getAttribute("correlationId")?.toString().orEmpty()))
        }

        if (refusal?.status == 404) return reply(HttpStatus.BAD_GATEWAY, "PROVIDER_NOT_FOUND", "Unknown provider project")
        if (refusal != null || causes.any { it is ProviderDecodingError }) {
            return reply(HttpStatus.BAD_GATEWAY, "PROVIDER_ERROR", "The provider did not return a usable response")
        }
        if (limit != null) return reply(HttpStatus.TOO_MANY_REQUESTS, "PROVIDER_RATE_LIMITED", "Provider rate limit reached", limit.retryAfterSeconds ?: 30L)
        if (causes.any { it is HttpTimeoutException || it is SocketTimeoutException }) {
            return reply(HttpStatus.GATEWAY_TIMEOUT, "PROVIDER_TIMEOUT", "The provider did not answer in time")
        }
        return reply(HttpStatus.SERVICE_UNAVAILABLE, "PROVIDER_UNAVAILABLE", "The provider is temporarily unavailable")
    }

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
