package de.alexandermora.modsync.protocol

import java.io.IOException

private const val MAX_REASON_CHARS = 300
private val GATEWAY_STATUSES = setOf(502, 503, 504)

/**
 * An API request got an answer outside 200..299.
 *
 * It is an [IllegalStateException] with the message the transport always had, so every existing handler keeps working.
 *
 * @property status HTTP status of the answer.
 */
class ApiStatusException(
    val status: Int
) : IllegalStateException("API request failed: HTTP $status")

/**
 * Describes a failure for a status line or a log: the class name and, when there is one, its message.
 *
 * The message stays on one line and is cut at 300 characters.
 *
 * @param error What went wrong.
 * @return For example `IllegalStateException: Instance is already locked`.
 */
fun failureReason(error: Throwable): String {
    val message =
        error.message
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.take(MAX_REASON_CHARS)
    return if (message.isNullOrEmpty()) error.javaClass.simpleName else "${error.javaClass.simpleName}: $message"
}

/**
 * Tells a server that is restarting or not reachable from a request the server really refused.
 *
 * @param error Failure of an API request.
 * @return True for a connection problem, a timeout or a 502, 503 or 504 answer, which a retry normally cures.
 */
fun isServerUnavailable(error: Throwable): Boolean = error is IOException || (error is ApiStatusException && error.status in GATEWAY_STATUSES)
