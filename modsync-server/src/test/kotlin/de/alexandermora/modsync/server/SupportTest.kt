package de.alexandermora.modsync.server

import de.alexandermora.modsync.server.common.Errors
import de.alexandermora.modsync.server.common.ServiceUnavailable
import de.alexandermora.modsync.server.common.acknowledged
import de.alexandermora.modsync.server.common.actor
import de.alexandermora.modsync.server.common.found
import de.alexandermora.modsync.server.common.notFound
import de.alexandermora.modsync.server.common.reject
import de.alexandermora.modsync.server.common.requireState
import de.alexandermora.modsync.server.common.unauthorized
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.server.ResponseStatusException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Verifies the HTTP error helpers, principal lookup and the validation error mapping. */
class SupportTest {
    @AfterTest
    fun clearContext() = SecurityContextHolder.clearContext()

    /** Runs [block] and returns the HTTP status of the resulting exception. */
    private fun statusOf(block: () -> Unit) = assertFailsWith<ResponseStatusException> { block() }.statusCode

    /** Each helper maps to its documented status code. */
    @Test
    fun helpersMapToStatuses() {
        assertEquals(HttpStatus.CONFLICT, statusOf { reject("x") })
        assertEquals(HttpStatus.CONFLICT, statusOf { requireState(false, "x") })
        assertEquals(HttpStatus.NOT_FOUND, statusOf { notFound() })
        assertEquals(HttpStatus.NOT_FOUND, statusOf { found(false) })
        assertEquals(HttpStatus.UNAUTHORIZED, statusOf { unauthorized() })
    }

    /** Satisfied conditions pass through without throwing. */
    @Test
    fun satisfiedConditionsDoNotThrow() {
        requireState(true, "x")
        found(true)
        assertTrue(acknowledged { })
    }

    /** The actor is the authenticated name and anonymous callers get 401. */
    @Test
    fun actorRequiresAuthentication() {
        assertEquals(HttpStatus.UNAUTHORIZED, statusOf { actor() })
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken("alice", "n/a")
        assertEquals("alice", actor())
    }

    /** Invalid payloads produce a generic failure that does not echo the exception message. */
    @Test
    fun invalidPayloadsDoNotLeakDetails() {
        val request = MockHttpServletRequest().apply { setAttribute("correlationId", "corr-1") }
        val failure = Errors().invalid(request)
        assertEquals("INVALID_REQUEST", failure.code)
        assertEquals("Invalid request payload", failure.message)
        assertEquals("corr-1", failure.correlationId)
    }

    /** Requests served outside the API chain carry no correlation id; the error mapping must still answer 400 instead of failing. */
    @Test
    fun invalidMappingToleratesMissingCorrelationId() {
        val failure = Errors().invalid(MockHttpServletRequest())

        assertEquals("INVALID_REQUEST", failure.code)
        assertEquals("", failure.correlationId)
    }

    /** A temporary refusal answers 503 with its stable code, its message, the correlation id and Retry-After when set. */
    @Test
    fun unavailableCarriesCodeAndRetryAfter() {
        val request = MockHttpServletRequest().apply { setAttribute("correlationId", "corr-2") }
        val cause = IllegalStateException("Deadlock found when trying to get lock; SELECT secret")

        val busy = Errors().unavailable(ServiceUnavailable("PROFILE_SAVE_BUSY", "Retry shortly", 1, cause), request)
        val down = Errors().unavailable(ServiceUnavailable("PROVIDER_UNAVAILABLE", "Modrinth is temporarily unavailable"), request)

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, busy.statusCode)
        assertEquals("1", busy.headers.getFirst(HttpHeaders.RETRY_AFTER))
        assertEquals("PROFILE_SAVE_BUSY", busy.body?.code)
        assertEquals("Retry shortly", busy.body?.message)
        assertEquals("corr-2", busy.body?.correlationId)
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, down.statusCode)
        assertEquals(null, down.headers.getFirst(HttpHeaders.RETRY_AFTER))
        assertEquals("PROVIDER_UNAVAILABLE", down.body?.code)
    }
}
