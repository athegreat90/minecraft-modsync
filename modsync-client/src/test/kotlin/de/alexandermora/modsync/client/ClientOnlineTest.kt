package de.alexandermora.modsync.client

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.OperationKind
import de.alexandermora.modsync.domain.PersonalProfile
import de.alexandermora.modsync.domain.PlanOperation
import de.alexandermora.modsync.domain.SyncPlan
import de.alexandermora.modsync.fixtures.Fixtures
import de.alexandermora.modsync.fixtures.TestHttpsServer
import de.alexandermora.modsync.fixtures.TestReply
import de.alexandermora.modsync.fixtures.TestRequest
import de.alexandermora.modsync.protocol.Capabilities
import de.alexandermora.modsync.protocol.Credentials
import de.alexandermora.modsync.protocol.ServerInfo
import de.alexandermora.modsync.protocol.secureWrite
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.scanner.fileHash
import kotlinx.serialization.builtins.ListSerializer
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

/** Exercises the online client commands against an in-process HTTPS control plane. */
class ClientOnlineTest {
    @TempDir
    lateinit var home: Path
    private lateinit var server: TestHttpsServer
    private lateinit var state: Path
    private lateinit var instance: Path
    private val controlPlane = UUID.randomUUID().toString()
    private val serverId = UUID.randomUUID().toString()
    private var advertisedControlPlane = controlPlane
    private var manifest = Manifest(serverId, 1, "1.21.1", "neoforge", null, emptyList(), "2026-01-01T00:00:00Z", "d")
    private var profiles = emptyList<PersonalProfile>()
    private var servers = serverList(ServerInfo(serverId, "Survival", "1.21.1", "neoforge", "21.1.77"))

    /** Starts the control plane and registers one instance with a managed mod that the manifest does not select. */
    @BeforeEach
    fun prepare() {
        server = TestHttpsServer(home, ::handle)
        state = home.resolve("state")
        instance = Files.createDirectories(home.resolve("instance"))
        val installer = Installer(instance)
        installer.configureTarget(InstanceTarget("1.21.1", "neoforge"))
        val old = Fixtures.jar(installer.mods.resolve("old.jar"), "old")
        secureWrite(instance.resolve(".modsync/managed.json"), wire.encodeToString(ManagedState.serializer(), ManagedState(mapOf("old.jar" to fileHash(old)))))
        config()
    }

    @AfterEach
    fun cleanUp() = server.close()

    private fun credentials(
        token: String = "token",
        lifetimeSeconds: Long = 86400
    ) = Credentials("id", token, Instant.now().plusSeconds(lifetimeSeconds).toString(), "refresh")

    private fun handle(request: TestRequest): TestReply =
        when {
            request.path == "/api/v1/info" -> {
                TestReply(body = wire.encodeToString(Capabilities.serializer(), Capabilities(advertisedControlPlane)))
            }

            request.path == "/api/v1/auth/login" || request.path == "/api/v1/auth/refresh" -> {
                TestReply(body = wire.encodeToString(Credentials.serializer(), credentials(if (request.path.endsWith("login")) "logged-in" else "refreshed")))
            }

            request.path == "/api/v1/personal" && request.method == "GET" -> {
                TestReply(body = wire.encodeToString(ListSerializer(PersonalProfile.serializer()), profiles))
            }

            request.path.endsWith("/manifest") -> {
                TestReply(body = wire.encodeToString(Manifest.serializer(), manifest))
            }

            request.path == "/api/v1/servers" -> {
                TestReply(body = servers)
            }

            request.path == "/api/v1/sync/reports" -> {
                TestReply(500, "boom")
            }

            else -> {
                TestReply(body = "{\"ok\":true}")
            }
        }

    private fun config(credentials: Credentials? = credentials()) =
        secureWrite(
            state.resolve("config.json"),
            wire.encodeToString(ClientConfig.serializer(), ClientConfig(server.endpoint, controlPlane, UUID.randomUUID().toString(), credentials, mapOf("main" to instance.toRealPath().toString())))
        )

    private fun cli(vararg args: String): Pair<Int, String> {
        val captured = ByteArrayOutputStream()
        val original = System.out
        System.setOut(PrintStream(captured, true))
        try {
            return clientCommandLine().execute("--state-dir", state.toString(), *args) to captured.toString()
        } finally {
            System.setOut(original)
        }
    }

    private fun serverList(vararg entries: ServerInfo) = wire.encodeToString(ListSerializer(ServerInfo.serializer()), entries.toList())

    private fun cliWithErrors(vararg args: String): Triple<Int, String, String> {
        val captured = ByteArrayOutputStream()
        val original = System.err
        System.setErr(PrintStream(captured, true))
        try {
            val (code, out) = cli(*args)
            return Triple(code, out, captured.toString())
        } finally {
            System.setErr(original)
        }
    }

    private fun String.lf() = replace(System.lineSeparator(), "\n")

    private fun String.compact() = filterNot(Char::isWhitespace)

    private fun assertReadable(out: String) {
        assertFalse('\u001b' in out, "ANSI escape in output")
        assertEquals(emptyList(), out.lines().filter { it.length > 80 }, "lines over 80 columns")
    }

    private fun planned(): Path {
        val plan = home.resolve("plan.json")
        assertEquals(0, cli("sync", "plan", "--instance", "main", "--server", serverId, "--out", plan.toString()).first)
        return plan
    }

    private fun applyPlan(
        plan: Path,
        vararg flags: String
    ) = cli("sync", "apply", "--instance", "main", "--plan", plan.toString(), *flags)

    /** Every file and directory an apply could touch, with file contents reduced to their hash. */
    private fun snapshot(plan: Path) =
        listOf(instance, state, plan)
            .flatMap { root -> Files.walk(root).use { it.toList() } }
            .associateWith { if (Files.isRegularFile(it)) fileHash(it) else "directory" }

    /** Writes a plan of 301 operations directly; a dry run only checks it against the published manifest. */
    private fun largePlan(): Pair<Path, List<PlanOperation>> {
        val longName = "very-long-".repeat(12) + ".jar"
        val artifact = Artifact("project", "version", longName, "0".repeat(128), 1, null, setOf("1.21.1"), setOf("neoforge"), Classification.CLIENT_REQUIRED)
        val operations =
            (0 until 300).map { PlanOperation(OperationKind.SKIP, "mod-$it.jar", "synthetic reason $it end") } +
                PlanOperation(OperationKind.INSTALL, longName, "keeps the newest compatible version ".repeat(8).trim(), artifact)
        val plan = home.resolve("large-plan.json")
        secureWrite(plan, wire.encodeToString(SyncPlan.serializer(), SyncPlan(manifest, operations, "digest")))
        return plan to operations
    }

    /** The server list is readable by default and keeps full server ids. */
    @Test
    fun serversListIsReadable() {
        val other = UUID.randomUUID().toString()
        servers =
            serverList(
                ServerInfo(serverId, "Survival", "1.21.1", "neoforge", "21.1.77"),
                ServerInfo(other, "Creative", "1.20.1", "fabric", null)
            )
        val (code, out) = cli("servers", "list")
        assertEquals(0, code)
        assertReadable(out)
        assertEquals(
            "Survival\n  ID: $serverId\n  Minecraft 1.21.1, neoforge 21.1.77\n" +
                "Creative\n  ID: $other\n  Minecraft 1.20.1, fabric\n",
            out.lf()
        )
    }

    /** Long server names and versions wrap without losing text. */
    @Test
    fun serversListWrapsLongText() {
        val name = "A very long server name ".repeat(8).trim()
        val loaderVersion = "21.1.77-" + "x".repeat(100)
        servers = serverList(ServerInfo(serverId, name, "1.21.1", "neoforge", loaderVersion))
        val (code, out) = cli("servers", "list")
        assertEquals(0, code)
        assertReadable(out)
        assertTrue(serverId in out, out)
        assertTrue(name.compact() in out.compact() && loaderVersion in out.compact(), out)
    }

    /** `--json` passes the server response through unchanged, whatever its formatting. */
    @Test
    fun serversListJsonIsRaw() {
        servers =
            "[ {\"name\":\"Survival\",  \"id\":\"$serverId\", \"extra\":true,\n\t\"minecraftVersion\":\"1.21.1\"," +
            " \"loader\":\"neoforge\", \"loaderVersion\":null} ]\n"
        assertEquals(0 to servers + System.lineSeparator(), cli("servers", "list", "--json"))
        config(null)
        assertEquals(1 to "", cli("servers", "list", "--json"))
    }

    /** A response that is not a server list fails instead of being echoed. */
    @Test
    fun serversListRejectsMalformedResponse() {
        servers = "{\"unexpected\":true}"
        assertEquals(1 to "", cli("servers", "list"))
    }

    /** A dry run describes each operation, changes nothing and leaves the plan applicable. */
    @Test
    fun dryRunIsReadable() {
        val plan = home.resolve("plan.json")
        val (planCode, planOut) = cli("sync", "plan", "--instance", "main", "--server", serverId, "--out", plan.toString())
        assertEquals(0, planCode)
        assertEquals("REMOVE_MANAGED old.jar: Previously managed artifact no longer selected\n", planOut.lf())
        val before = snapshot(plan)
        val (code, out) = applyPlan(plan, "--dry-run")
        assertEquals(0, code)
        assertReadable(out)
        assertEquals("REMOVE_MANAGED old.jar\n  Previously managed artifact no longer selected\n", out.lf())
        assertEquals(before, snapshot(plan))
        val (applied, result) = applyPlan(plan)
        assertEquals(0, applied)
        assertEquals("Installation verified\n", result.lf())
        assertFalse(Files.exists(instance.resolve("mods/old.jar")))
    }

    /** A large dry run stays within 80 columns and keeps every file and reason. */
    @Test
    fun largeDryRunWraps() {
        val (plan, operations) = largePlan()
        val (code, out) = applyPlan(plan, "--dry-run")
        assertEquals(0, code)
        assertReadable(out)
        val compact = out.compact()
        val missing = operations.filterNot { "${it.kind}${it.fileName}${it.reason}".compact() in compact }
        assertEquals(emptyList(), missing.map { it.fileName })
    }

    /** `--dry-run --json` prints the planned operations as a wire JSON array and changes nothing. */
    @Test
    fun dryRunJsonIsWireArray() {
        val (plan, operations) = largePlan()
        val before = snapshot(plan)
        val (code, out) = applyPlan(plan, "--dry-run", "--json")
        assertEquals(0, code)
        assertEquals(operations, wire.decodeFromString(ListSerializer(PlanOperation.serializer()), out))
        assertEquals(before, snapshot(plan))
        assertFalse(server.requests.any { it.startsWith("POST /api/v1/sync/reports") })
    }

    /** A JSON dry run still refuses a superseded plan and prints no operations. */
    @Test
    fun dryRunJsonRefusesStalePlan() {
        val plan = planned()
        manifest = manifest.copy(revision = 2)
        val before = snapshot(plan)
        assertEquals(1 to "", applyPlan(plan, "--dry-run", "--json"))
        assertEquals(before, snapshot(plan))
    }

    /** `--json` without `--dry-run` is rejected before an otherwise valid plan changes anything. */
    @Test
    fun applyJsonRequiresDryRun() {
        val plan = planned()
        val before = snapshot(plan)
        val (code, out, err) = cliWithErrors("sync", "apply", "--instance", "main", "--plan", plan.toString(), "--json")
        assertTrue(code != 0, "apply must fail")
        assertEquals("", out)
        assertTrue("--dry-run" in err && "Unknown option" !in err, err)
        assertEquals(before, snapshot(plan))
        assertFalse(server.requests.any { it.startsWith("POST /api/v1/sync/reports") })
    }

    /** Setup and login store the verified identity and the issued credentials. */
    @Test
    fun setupAndLogin() {
        Files.delete(state.resolve("config.json"))
        assertEquals(0, cli("setup", "--server-url", server.endpoint, "--trust-server-id", controlPlane).first)
        advertisedControlPlane = UUID.randomUUID().toString()
        assertEquals(1, cli("setup", "--server-url", server.endpoint, "--trust-server-id", controlPlane).first)
        advertisedControlPlane = controlPlane
        val password = Files.writeString(home.resolve("pw"), "secret\n")
        val (code, out) = cli("login", "--username", "alice", "--password-file", password.toString())
        assertEquals(0, code)
        assertTrue(out.contains("Authenticated") && Files.readString(state.resolve("config.json")).contains("logged-in"))
        assertEquals(0, cli("config", "show").first)
    }

    /** Authenticated read commands print the server responses and refresh expiring tokens. */
    @Test
    fun readCommandsAndTokenRefresh() {
        assertTrue(cli("connection", "test").second.contains("passed"))
        assertTrue(cli("servers", "list", "--json").second.contains("\"id\""))
        assertTrue(cli("personal", "list").second.contains("["))
        config(credentials(lifetimeSeconds = 10))
        assertEquals(0, cli("servers", "list").first)
        assertTrue(server.requests.contains("POST /api/v1/auth/refresh") && Files.readString(state.resolve("config.json")).contains("refreshed"))
    }

    /** A changed control-plane identity or missing login is refused before any request is sent. */
    @Test
    fun identityAndLoginAreEnforced() {
        advertisedControlPlane = UUID.randomUUID().toString()
        assertEquals(1, cli("servers", "list").first)
        advertisedControlPlane = controlPlane
        config(null)
        assertEquals(1, cli("servers", "list").first)
    }

    /** Importing a personal profile sends it to the server. */
    @Test
    fun personalImport() {
        val file = home.resolve("profile.json")
        Files.writeString(file, wire.encodeToString(PersonalProfile.serializer(), PersonalProfile(UUID.randomUUID().toString(), "mine", emptyList())))
        assertEquals(0, cli("personal", "import", file.toString()).first)
        assertTrue(server.requests.any { it.startsWith("PUT /api/v1/personal/") })
    }

    /** Plan, dry run, apply, verify and rollback of a removal-only change work end to end. */
    @Test
    fun planApplyVerifyRollback() {
        val plan = home.resolve("plan.json")
        val (code, out) = cli("sync", "plan", "--instance", "main", "--server", serverId, "--out", plan.toString())
        assertEquals(0, code)
        assertTrue(out.contains("REMOVE_MANAGED old.jar"))
        assertTrue(Files.exists(state.resolve("manifest-$serverId.json")))
        assertEquals(0, cli("sync", "apply", "--instance", "main", "--plan", plan.toString(), "--dry-run").first)
        assertTrue(Files.exists(instance.resolve("mods/old.jar")))
        assertEquals(0, cli("sync", "apply", "--instance", "main", "--plan", plan.toString()).first)
        assertFalse(Files.exists(instance.resolve("mods/old.jar")))
        assertTrue(cli("sync", "verify", "--instance", "main").second.contains("verified"))
        assertEquals(0, cli("sync", "rollback", "--instance", "main").first)
        assertTrue(Files.exists(instance.resolve("mods/old.jar")))
    }

    /** Apply refuses a plan whose manifest was superseded or whose personal artifacts are no longer authorized. */
    @Test
    fun applyRefusesStalePlan() {
        val plan = home.resolve("plan.json")
        assertEquals(0, cli("sync", "plan", "--instance", "main", "--server", serverId, "--out", plan.toString()).first)
        manifest = manifest.copy(revision = 2)
        assertEquals(1, cli("sync", "apply", "--instance", "main", "--plan", plan.toString()).first)
        assertTrue(Files.exists(instance.resolve("mods/old.jar")))
    }

    /** Verification notices a newer published manifest even when local files match. */
    @Test
    fun verifyNoticesNewerManifest() {
        val plan = home.resolve("plan.json")
        cli("sync", "plan", "--instance", "main", "--server", serverId, "--out", plan.toString())
        assertEquals(0, cli("sync", "apply", "--instance", "main", "--plan", plan.toString()).first)
        manifest = manifest.copy(revision = 2)
        assertEquals(1, cli("sync", "verify", "--instance", "main").first)
    }
}
