package de.alexandermora.modsync.server

import de.alexandermora.modsync.server.auth.Guard
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

@ExtendWith(OutputCaptureExtension::class)
class GuardRequestLogTest {
    @Test
    fun logsTheMethodAndStatusOfARequest(output: CapturedOutput) {
        Guard(JdbcTemplate(), false).doFilter(MockHttpServletRequest("GET", "/api/v1/info"), MockHttpServletResponse(), MockFilterChain())

        assertTrue("http method=GET status=200" in output.all, output.all)
    }
}
