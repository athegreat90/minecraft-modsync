package de.alexandermora.modsync.agent

import de.alexandermora.modsync.protocol.ApiStatusException
import org.junit.jupiter.api.Test
import java.net.ConnectException
import kotlin.test.assertEquals

/** What the agent says when a scan or an update step fails. */
class FailureLineTest {
    /** A restarting server is an expected, short line that still names what happened. */
    @Test fun unavailableServerIsExpected() {
        assertEquals(true to "Scan failed: server unavailable, retrying (ApiStatusException: API request failed: HTTP 503)", failureLine("Scan failed", ApiStatusException(503)))
        assertEquals(true to "Scan failed: server unavailable, retrying (ConnectException: refused)", failureLine("Scan failed", ConnectException("refused")))
    }

    /** Any other failure keeps its message, so the cause is in the log. */
    @Test fun otherFailuresCarryTheirCause() {
        assertEquals(false to "Update job could not be processed: ApiStatusException: API request failed: HTTP 401", failureLine("Update job could not be processed", ApiStatusException(401)))
        assertEquals(false to "Step: IllegalStateException: Instance is already locked", failureLine("Step", IllegalStateException("Instance is already locked")))
    }
}
