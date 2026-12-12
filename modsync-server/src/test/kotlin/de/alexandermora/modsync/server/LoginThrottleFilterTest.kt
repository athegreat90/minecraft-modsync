package de.alexandermora.modsync.server

import de.alexandermora.modsync.server.ui.LoginThrottleFilter
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The dashboard slows down password guessing: ten sign-in submissions per address and minute. */
class LoginThrottleFilterTest {
    private var now = 0L
    private val filter = LoginThrottleFilter { now }

    /** Sends one request and returns the status, or 200 when the chain ran. */
    private fun send(
        method: String,
        path: String,
        address: String = "10.0.0.1"
    ): Int {
        val request = MockHttpServletRequest(method, path).apply { remoteAddr = address }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        filter.doFilter(request, response, chain)
        return if (chain.request != null) 200 else response.status
    }

    private fun signIn(address: String = "10.0.0.1") = send("POST", "/login", address)

    /** The eleventh submission within a minute is refused before it reaches the password check. */
    @Test fun theEleventhSignInInAMinuteIsRefused() {
        repeat(10) { assertEquals(200, signIn()) }

        assertEquals(429, signIn())
        assertEquals(429, signIn())
    }

    /** One address being refused does not affect another. */
    @Test fun otherAddressesAreNotAffected() {
        repeat(11) { signIn("10.0.0.1") }

        assertEquals(200, signIn("10.0.0.2"))
    }

    /** The allowance returns when the minute is over. */
    @Test fun theAllowanceReturnsInTheNextMinute() {
        repeat(11) { signIn() }

        now += 60_000

        assertEquals(200, signIn())
    }

    /** Provider callbacks count against the same limit as password submissions. */
    @Test fun providerCallbacksShareTheLimit() {
        repeat(10) { assertEquals(200, send("GET", "/login/oauth2/code/github")) }

        assertEquals(429, signIn())
    }

    /** Pages, the API and a plain GET of the login form are never limited. */
    @Test fun otherRequestsAreNeverLimited() {
        repeat(30) {
            assertEquals(200, send("GET", "/ui/login"))
            assertEquals(200, send("GET", "/login"))
            assertEquals(200, send("POST", "/ui/api/servers/s1/mod-updates/check"))
        }
        assertEquals(200, signIn())
    }

    /** A refused request does not reach the rest of the chain. */
    @Test fun aRefusedRequestStopsTheChain() {
        repeat(10) { signIn() }
        val chain = MockFilterChain()

        filter.doFilter(MockHttpServletRequest("POST", "/login").apply { remoteAddr = "10.0.0.1" }, MockHttpServletResponse(), chain)

        assertNull(chain.request)
    }
}
