package de.alexandermora.modsync.client

import de.alexandermora.modsync.protocol.secureWrite
import de.alexandermora.modsync.protocol.wire
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Exercises the `modsync auto` command line against a temporary state directory without network access. */
class AutoCommandsTest {
    @TempDir
    lateinit var home: Path
    private val server = UUID.randomUUID().toString()
    private lateinit var state: Path

    /** Registers an instance named `main` and writes a client configuration that cannot reach any server. */
    @BeforeEach
    fun prepare() {
        state = home.resolve("state")
        val instance = Files.createDirectories(home.resolve("instance"))
        Installer(instance).configureTarget(InstanceTarget("1.21.1", "neoforge"))
        secureWrite(
            state.resolve("config.json"),
            wire.encodeToString(ClientConfig("https://modsync.invalid", UUID.randomUUID().toString(), UUID.randomUUID().toString(), null, mapOf("main" to instance.toRealPath().toString())))
        )
    }

    /** Runs the CLI with the state directory and returns the exit code and captured standard output. */
    private fun cli(vararg args: String): Pair<Int, String> {
        val captured = ByteArrayOutputStream()
        val original = System.out
        System.setOut(PrintStream(captured, true))
        try {
            val code = clientCommandLine().execute("--state-dir", state.toString(), *args)
            return code to captured.toString()
        } finally {
            System.setOut(original)
        }
    }

    /** Consent without a console and without `--yes` is refused and nothing is stored. */
    @Test
    fun enableNeedsConsent() {
        val (code, _) = cli("auto", "enable", "--instance", "main", "--server", server)
        assertEquals(1, code)
        assertEquals("No instance has automatic synchronization enabled", cli("auto", "status").second.trim())
    }

    /** Manual is not a valid automatic policy, and unknown instances cannot be enabled. */
    @Test
    fun enableRejectsManualAndUnknownInstances() {
        assertEquals(1, cli("auto", "enable", "--instance", "main", "--server", server, "--policy", "MANUAL", "--yes").first)
        assertEquals(1, cli("auto", "enable", "--instance", "ghost", "--server", server, "--yes").first)
        assertEquals(1, cli("auto", "enable", "--instance", "main", "--server", "not-a-uuid", "--yes").first)
    }

    /** Approving a removal needs an enabled instance and valid file names, is kept per instance, and `--clear` forgets it. */
    @Test
    fun approveRemovalLifecycle() {
        assertEquals(1, cli("auto", "approve-removal", "--instance", "main", "old.jar").first)
        assertEquals(0, cli("auto", "enable", "--instance", "main", "--server", server, "--yes").first)
        assertEquals(1, cli("auto", "approve-removal", "--instance", "main").first)
        assertEquals(1, cli("auto", "approve-removal", "--instance", "main", "../old.jar").first)
        val (code, output) = cli("auto", "approve-removal", "--instance", "main", "old.jar", "older.jar")
        assertEquals(0, code)
        assertTrue(output.contains("old.jar, older.jar"), output)
        assertEquals(setOf("old.jar", "older.jar"), AutoStore(state).load().getValue("main").approvedRemovals)
        assertTrue(cli("auto", "approve-removal", "--instance", "main", "--clear").second.contains("cleared"))
        assertEquals(emptySet(), AutoStore(state).load().getValue("main").approvedRemovals)
        cli("auto", "approve-removal", "--instance", "main", "old.jar")
        assertEquals(0, cli("auto", "enable", "--instance", "main", "--server", server, "--yes").first)
        assertEquals(emptySet(), AutoStore(state).load().getValue("main").approvedRemovals)
    }

    /** A standing approval is given at enable time or with `approve-removal --always`, is shown by `status`, and `--clear` forgets it. */
    @Test
    fun standingRemovalApprovalLifecycle() {
        assertEquals(1, cli("auto", "approve-removal", "--instance", "main", "--always").first)
        assertEquals(0, cli("auto", "enable", "--instance", "main", "--server", server, "--yes").first)
        assertEquals(false, AutoStore(state).load().getValue("main").autoRemoveOlderDuplicates)
        assertEquals(0, cli("auto", "approve-removal", "--instance", "main", "--always").first)
        assertEquals(true, AutoStore(state).load().getValue("main").autoRemoveOlderDuplicates)
        assertTrue(cli("auto", "status").second.contains("autoRemoveOlderDuplicates=true"))
        assertTrue(cli("auto", "approve-removal", "--instance", "main", "--clear").second.contains("cleared"))
        assertEquals(false, AutoStore(state).load().getValue("main").autoRemoveOlderDuplicates)
        assertEquals(0, cli("auto", "enable", "--instance", "main", "--server", server, "--yes", "--auto-remove-older-duplicates").first)
        assertEquals(true, AutoStore(state).load().getValue("main").autoRemoveOlderDuplicates)
    }

    /** `auto status` shows when the inventory was last reported and whether that worked. */
    @Test
    fun statusShowsTheLastReport() {
        assertEquals(0, cli("auto", "enable", "--instance", "main", "--server", server, "--yes").first)
        assertTrue(!cli("auto", "status").second.contains("last report"))
        val stored = AutoStore(state).load().getValue("main")
        AutoStore(state).save("main", stored.copy(lastReportAt = 1_700_000_000, lastReportResult = "FAILED: Server answered 503"))
        val line = cli("auto", "status").second
        assertTrue(line.contains("last report: 2023-11-14T22:13:20Z FAILED: Server answered 503"), line)
    }

    /** Enable, status, a failing offline pass and disable form a consistent lifecycle that keeps the instance id stable. */
    @Test
    fun lifecycle() {
        assertEquals(0, cli("auto", "enable", "--instance", "main", "--server", server, "--policy", "AUTO_APPROVED_UPDATE", "--yes").first)
        val store = AutoStore(state)
        val firstId = store.load().getValue("main").instanceId
        val status = cli("auto", "status").second
        assertTrue(status.contains("main") && status.contains("AUTO_APPROVED_UPDATE") && status.contains(server))
        assertEquals(0, cli("auto", "enable", "--instance", "main", "--server", server, "--yes").first)
        assertEquals(firstId, store.load().getValue("main").instanceId)
        assertEquals(1, cli("auto", "run", "--once").first)
        assertEquals(1, cli("auto", "run", "--once", "--instance", "ghost").first)
        assertTrue(cli("auto", "disable", "--instance", "main").second.contains("disabled"))
        assertTrue(cli("auto", "disable", "--instance", "main").second.contains("was not enabled"))
    }

    /** A pass over no enabled instances succeeds, and scheduler definitions are printed for supported platforms only. */
    @Test
    fun runAndSchedule() {
        assertEquals(0, cli("auto", "run", "--once").first)
        assertTrue(cli("auto", "schedule", "--platform", "systemd", "--executable", "/opt/modsync").second.contains("OnUnitActiveSec=30min"))
        assertTrue(cli("auto", "schedule", "--platform", "windows", "--executable", "C:\\modsync.exe", "--interval-minutes", "60").second.contains("-Minutes 60"))
        assertEquals(1, cli("auto", "schedule", "--platform", "cron", "--executable", "x").first)
    }
}
