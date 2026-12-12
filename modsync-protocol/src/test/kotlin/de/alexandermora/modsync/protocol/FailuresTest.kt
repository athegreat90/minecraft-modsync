package de.alexandermora.modsync.protocol

import org.junit.jupiter.api.Test
import java.net.ConnectException
import java.net.http.HttpTimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Describes failures for logs and statuses, and tells a restarting server from a real problem. */
class FailuresTest {
    /** The text keeps the message but stays one short line, and a missing message leaves the class name alone. */
    @Test fun failureReasonKeepsTheMessageOnOneBoundedLine() {
        assertEquals("IllegalStateException", failureReason(IllegalStateException()))
        assertEquals("IllegalStateException: a b", failureReason(IllegalStateException("a\r\nb")))
        assertEquals(300 + "IllegalStateException: ".length, failureReason(IllegalStateException("x".repeat(1000))).length)
    }

    /** A refused connection, a timeout and a gateway status are an unavailable server; anything else is not. */
    @Test fun onlyConnectionProblemsAndGatewayStatusesMeanTheServerIsUnavailable() {
        assertTrue(isServerUnavailable(ConnectException("refused")))
        assertTrue(isServerUnavailable(HttpTimeoutException("slow")))
        listOf(502, 503, 504).forEach { assertTrue(isServerUnavailable(ApiStatusException(it)), "$it") }
        listOf(400, 401, 403, 404, 409, 500).forEach { assertFalse(isServerUnavailable(ApiStatusException(it)), "$it") }
        assertFalse(isServerUnavailable(IllegalStateException("API request failed: HTTP 503")))
        assertFalse(isServerUnavailable(IllegalArgumentException("x")))
    }

    /** The status failure keeps its message and stays an IllegalStateException for every existing handler. */
    @Test fun statusFailureKeepsItsMessageAndType() {
        val failure: IllegalStateException = ApiStatusException(503)
        assertEquals("API request failed: HTTP 503", failure.message)
        assertEquals(503, (failure as ApiStatusException).status)
    }
}
