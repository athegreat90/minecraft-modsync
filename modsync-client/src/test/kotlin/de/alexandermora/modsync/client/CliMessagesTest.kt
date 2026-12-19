package de.alexandermora.modsync.client

import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.OperationKind
import de.alexandermora.modsync.domain.PlanOperation
import de.alexandermora.modsync.domain.SyncPlan
import de.alexandermora.modsync.fixtures.TestHttpsServer
import de.alexandermora.modsync.fixtures.TestReply
import de.alexandermora.modsync.protocol.Capabilities
import de.alexandermora.modsync.protocol.Credentials
import de.alexandermora.modsync.protocol.secureWrite
import de.alexandermora.modsync.protocol.wire
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Pins the actionable message of every client failure that used to print `Failed requirement.` or a raw exception name. */
class CliMessagesTest {
    @TempDir
    lateinit var home: Path
    private lateinit var state: Path
    private lateinit var instance: Path
    private val controlPlane = UUID.randomUUID().toString()
    private var server: TestHttpsServer? = null

    /** Registers one instance named `main` against an unreachable server; online tests replace the configuration. */
    @BeforeEach
    fun prepare() {
        state = home.resolve("state")
        instance = Files.createDirectories(home.resolve("instance"))
        Installer(instance).configureTarget(InstanceTarget("1.21.1", "neoforge"))
        writeConfig("https://modsync.invalid", null)
    }

    @AfterEach
    fun cleanUp() {
        server?.close()
    }

    private fun writeConfig(endpoint: String, credentials: Credentials?) =
        secureWrite(
            state.resolve("config.json"),
            wire.encodeToString(ClientConfig.serializer(), ClientConfig(endpoint, controlPlane, UUID.randomUUID().toString(), credentials, mapOf("main" to instance.toRealPath().toString())))
        )

    /** Starts an HTTPS control plane that advertises [controlPlane] and answers every other request with [reply]. */
    private fun startServer(reply: (String) -> String) {
        val started =
            TestHttpsServer(home) { request ->
                if (request.path == "/api/v1/info") TestReply(body = wire.encodeToString(Capabilities.serializer(), Capabilities(controlPlane))) else TestReply(body = reply(request.path))
            }
        server = started
        writeConfig(started.endpoint, Credentials("id", "token", Instant.now().plusSeconds(86400).toString(), "refresh"))
    }

    /** Runs the CLI and returns the exit code, standard output and the log line written to standard error. */
    private fun cli(vararg args: String): Triple<Int, String, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val (originalOut, originalErr) = System.out to System.err
        System.setOut(PrintStream(out, true))
        System.setErr(PrintStream(err, true))
        try {
            return Triple(clientCommandLine().execute("--state-dir", state.toString(), *args), out.toString(), err.toString())
        } finally {
            System.setOut(originalOut)
            System.setErr(originalErr)
        }
    }

    private fun assertFails(result: Triple<Int, String, String>, vararg expected: String) {
        assertEquals(1, result.first)
        assertFalse(result.third.contains("Failed requirement"), result.third)
        expected.forEach { assertTrue(result.third.contains(it), "expected '$it' in: ${result.third}") }
    }

    /** `--version` and `-V` print the release version produced by the build. */
    @Test
    fun versionIsPrinted() {
        listOf("--version", "-V").forEach {
            val (code, out) = cli(it)
            assertEquals(0, code)
            assertTrue(Regex("""\d+\.\d+\.\d+""").containsMatchIn(out), "version missing in: '$out'")
        }
    }

    /** A trusted id that differs from the identity the server reports says what to verify. */
    @Test
    fun setupWithWrongTrustedId() {
        startServer { "{}" }
        Files.delete(state.resolve("config.json"))
        assertFails(cli("setup", "--server-url", server!!.endpoint, "--trust-server-id", UUID.randomUUID().toString()), "does not match", "verify")
    }

    /** Only `server-url` can be set. */
    @Test
    fun configSetUnknownKey() {
        assertFails(cli("config", "set", "foo", "bar"), "foo", "server-url")
    }

    /** Invalid name, missing directory and symlink each get their own message. */
    @Test
    fun instancesAddMessages() {
        val dir = Files.createDirectories(home.resolve("game"))
        val flags = arrayOf("--minecraft-version", "1.20.1", "--loader", "fabric")
        assertFails(cli("instances", "add", "bad name", dir.toString(), *flags), "name", "A-Za-z0-9_-")
        assertFails(cli("instances", "add", "ok", home.resolve("missing").toString(), *flags), "directory", "missing")
        val link = home.resolve("link")
        val linked = runCatching { Files.createSymbolicLink(link, dir) }.isSuccess
        if (linked) assertFails(cli("instances", "add", "ok", link.toString(), *flags), "symbolic link")
    }

    /** An unknown personal profile is reported by name of the remedy. */
    @Test
    fun syncPlanUnknownProfile() {
        val serverId = UUID.randomUUID().toString()
        val manifest = Manifest(serverId, 1, "1.21.1", "neoforge", null, emptyList(), "2026-01-01T00:00:00Z", "d")
        startServer { path -> if (path.endsWith("/manifest")) wire.encodeToString(Manifest.serializer(), manifest) else "[]" }
        val plan = home.resolve("plan.json")
        assertFails(
            cli("sync", "plan", "--instance", "main", "--server", serverId, "--profile", UUID.randomUUID().toString(), "--out", plan.toString()),
            "Profile not found",
            "personal list"
        )
    }

    /** A corrupt JAR fails `mods scan` and `sync plan` with its basename and a recovery action, and plans nothing. */
    @Test
    fun corruptJarIsActionable() {
        val serverId = UUID.randomUUID().toString()
        val manifest = Manifest(serverId, 1, "1.21.1", "neoforge", null, emptyList(), "2026-01-01T00:00:00Z", "d")
        startServer { path -> if (path.endsWith("/manifest")) wire.encodeToString(Manifest.serializer(), manifest) else "[]" }
        Files.writeString(Files.createDirectories(instance.resolve("mods")).resolve("broken.jar"), "broken")
        val plan = home.resolve("plan.json")
        val scan = cli("mods", "scan", "--instance", "main")
        assertFails(scan, "'broken.jar'", "Replace it or re-download it")
        assertFalse(scan.third.contains(home.toString()), scan.third)
        assertFails(cli("sync", "plan", "--instance", "main", "--server", serverId, "--out", plan.toString()), "'broken.jar'", "Replace it or re-download it")
        assertFalse(Files.exists(plan))
        assertFails(cli("sync", "cached", "--server", serverId), "Nothing is cached")
    }

    /** A blocked plan file is refused with and without `--dry-run`, saying how to recover. */
    @Test
    fun syncApplyBlockedPlan() {
        val manifest = Manifest(UUID.randomUUID().toString(), 1, "1.21.1", "neoforge", null, emptyList(), "2026-01-01T00:00:00Z", "d")
        val plan = home.resolve("plan.json")
        Files.writeString(plan, wire.encodeToString(SyncPlan.serializer(), SyncPlan(manifest, listOf(PlanOperation(OperationKind.CONFLICT, "a.jar", "two files")), "x")))
        assertFails(cli("sync", "apply", "--instance", "main", "--plan", plan.toString()), "blocked", "sync plan")
        assertFails(cli("sync", "apply", "--instance", "main", "--plan", plan.toString(), "--dry-run"), "blocked", "sync plan")
    }

    /** Asking for a server whose manifest was never planned says nothing is cached. */
    @Test
    fun syncCachedWithoutCache() {
        val id = UUID.randomUUID().toString()
        assertFails(cli("sync", "cached", "--server", id), "Nothing is cached", id, "sync plan")
    }

    /** Rolling back an instance that has no journal says there is nothing to roll back. */
    @Test
    fun syncRollbackWithoutInstallation() {
        assertFails(cli("sync", "rollback", "--instance", "main"), "No installation to roll back")
    }

    /** A single pass with no enabled instance says so and still succeeds. */
    @Test
    fun autoRunOnceWithoutInstances() {
        val (code, out) = cli("auto", "run", "--once")
        assertEquals(0, code)
        assertTrue(out.contains("No instance has automatic synchronization enabled"))
    }

    /** The native-image resource configuration is valid JSON and covers the version resource (an invalid file only breaks `nativeCompile`). */
    @Test
    fun nativeResourceConfigCoversVersionResource() {
        val text = Client::class.java.getResource("/META-INF/native-image/de.alexandermora.modsync/client/resource-config.json")!!.readText()
        val includes =
            Json
                .parseToJsonElement(text)
                .jsonObject
                .getValue("resources")
                .jsonObject
                .getValue("includes")
                .jsonArray
        val patterns =
            includes.map {
                it.jsonObject
                    .getValue("pattern")
                    .jsonPrimitive.content
            }
        assertTrue(patterns.any { Regex(it).matches("modsync-version.properties") }, "patterns: $patterns")
    }

    /** An out-of-range interval is rejected with its range before any pass runs. */
    @Test
    fun autoRunRejectsIntervalBeforeAnyPass() {
        listOf("0", "1441").forEach {
            val result = cli("auto", "run", "--interval-minutes", it)
            assertFails(result, "1", "1440")
            assertFalse(result.second.contains("No instance has automatic synchronization enabled"), "a pass ran: ${result.second}")
        }
    }
}
