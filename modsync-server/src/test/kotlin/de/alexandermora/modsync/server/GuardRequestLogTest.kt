package de.alexandermora.modsync.server

import de.alexandermora.modsync.server.agent.ScannerAgentRepository
import de.alexandermora.modsync.server.auth.ClientDeviceRepository
import de.alexandermora.modsync.server.auth.CredentialRepository
import de.alexandermora.modsync.server.auth.Guard
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mockito
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse

@ExtendWith(OutputCaptureExtension::class)
class GuardRequestLogTest {
    @Test
    fun logsTheMethodAndStatusOfARequest(output: CapturedOutput) {
        Guard(
            Mockito.mock(CredentialRepository::class.java),
            Mockito.mock(ScannerAgentRepository::class.java),
            Mockito.mock(ClientDeviceRepository::class.java),
            false
        ).doFilter(MockHttpServletRequest("GET", "/api/v1/info"), MockHttpServletResponse(), MockFilterChain())

        assertTrue("http method=GET status=200" in output.all, output.all)
    }
}
