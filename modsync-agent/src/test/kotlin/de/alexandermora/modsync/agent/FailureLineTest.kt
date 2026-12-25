package de.alexandermora.modsync.agent

import de.alexandermora.modsync.protocol.ApiStatusException
import de.alexandermora.modsync.scanner.JarScanException
import org.junit.jupiter.api.Test
import java.net.ConnectException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the agent says when a scan or an update step fails. */
class FailureLineTest {
    /** A restarting server is an expected, short line that still names what happened. */
    @Test fun unavailableServerIsExpected() {
        assertEquals(true to "Scan failed: server unavailable, retrying (ApiStatusException: API request failed: HTTP 503)", failureLine("Scan failed", ApiStatusException(503)))
        assertEquals(true to "Scan failed: server unavailable, retrying (ConnectException: refused)", failureLine("Scan failed", ConnectException("refused")))
    }

    /** A corrupt local JAR is a local failure with its recovery action, never a server outage. */
    @Test fun corruptJarIsNotAServerOutage() {
        val (expected, line) = failureLine("Scan failed", JarScanException("broken.jar", java.util.zip.ZipException("zip END header not found")))
        assertEquals(false, expected)
        assertTrue(line.startsWith("Scan failed: JarScanException: Mod JAR 'broken.jar' is corrupt"), line)
        assertTrue(line.contains("Replace it or re-download it"), line)
        assertTrue(line.endsWith("then run again. [JAR_UNREADABLE]"), line)
        assertFalse(line.contains("server unavailable") || line.contains("END header"), line)
    }

    /** A 240-character basename must not push the recovery action past the generic reason limit. */
    @Test fun longJarNameKeepsCompleteRecoveryAction() {
        val name = "a".repeat(236) + ".jar"
        val error = JarScanException(name, java.nio.file.AccessDeniedException("/home/user/mods/$name", null, "denied\nsecret"))
        val (expected, line) = failureLine("Scan failed", error)
        assertEquals(false, expected)
        assertEquals("Scan failed: JarScanException: ${error.message}", line)
        assertTrue(line.length > 300, line)
        assertTrue(line.contains("'$name'"), line)
        assertTrue(line.endsWith("then run again. [JAR_PERMISSION_DENIED]"), line)
        assertFalse(line.contains("/home/user") || line.contains("secret") || line.contains("\n"), line)

        val commandLine = commandFailureLine(error)
        assertEquals(
            "Agent command failed: Cannot read mod JAR '$name': permission denied. " +
                "Check that the file is readable by the user running modsync, then run again. [JAR_PERMISSION_DENIED]",
            commandLine
        )
        assertFalse(
            commandLine.contains('\r') || commandLine.contains('\n') ||
                commandLine.contains("/home/user") || commandLine.contains("secret"),
            commandLine
        )
    }

    /** The one-shot command handler shows the sanitized JAR message and keeps every other failure generic. */
    @Test fun commandFailureShowsJarGuidanceOnly() {
        val jar = commandFailureLine(JarScanException("broken.jar", java.util.zip.ZipException("zip END header not found")))
        assertTrue(jar.startsWith("Agent command failed: Mod JAR 'broken.jar' is corrupt"), jar)
        assertFalse(jar.contains("END header") || jar.contains("inspect configuration"), jar)
        assertEquals(
            "Agent command failed: IllegalStateException; inspect configuration and server status",
            commandFailureLine(IllegalStateException("secret /home/user/token"))
        )
    }

    /** Any other failure keeps its message, so the cause is in the log. */
    @Test fun otherFailuresCarryTheirCause() {
        assertEquals(false to "Update job could not be processed: ApiStatusException: API request failed: HTTP 401", failureLine("Update job could not be processed", ApiStatusException(401)))
        assertEquals(false to "Step: IllegalStateException: Instance is already locked", failureLine("Step", IllegalStateException("Instance is already locked")))
    }
}
