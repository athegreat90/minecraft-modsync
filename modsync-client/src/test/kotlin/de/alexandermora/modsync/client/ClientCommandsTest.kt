package de.alexandermora.modsync.client

import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.ModInfo
import de.alexandermora.modsync.fixtures.Fixtures
import de.alexandermora.modsync.protocol.secureWrite
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.scanner.Scanner
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Exercises the offline commands of the client command line against a temporary state directory. */
class ClientCommandsTest {
    @TempDir
    lateinit var home: Path
    private val controlPlane = UUID.randomUUID().toString()
    private val device = UUID.randomUUID().toString()
    private lateinit var state: Path
    private lateinit var instance: Path

    /** Writes a configuration for an unreachable server with one registered instance named `main`. */
    @BeforeEach
    fun prepare() {
        state = home.resolve("state")
        instance = Files.createDirectories(home.resolve("instance"))
        Installer(instance).configureTarget(InstanceTarget("1.21.1", "neoforge"))
        secureWrite(
            state.resolve("config.json"),
            wire.encodeToString(ClientConfig("https://modsync.invalid", controlPlane, device, null, mapOf("main" to instance.toRealPath().toString())))
        )
    }

    /** Runs the CLI with the state directory and returns the exit code and captured standard output. */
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

    /** The configuration is shown without secrets. */
    @Test
    fun configShow() {
        val (code, out) = cli("config", "show")
        assertEquals(0, code)
        assertTrue(out.contains("server-url=https://modsync.invalid") && out.contains("control-plane-id=$controlPlane") && out.contains("device-id=$device"))
    }

    /** Doctor lists registered instances and fails when one disappeared. */
    @Test
    fun doctor() {
        val (code, out) = cli("doctor")
        assertEquals(0, code)
        assertTrue(out.contains("Instance registered: main") && out.contains("Local diagnostics passed"))
        instance.toFile().deleteRecursively()
        assertEquals(1, cli("doctor").first)
    }

    /** Instances are registered only with valid names and directories, and persist their target. */
    @Test
    fun instancesAdd() {
        val other = Files.createDirectories(home.resolve("other"))
        val (code, out) = cli("instances", "add", "second", other.toString(), "--minecraft-version", "1.20.1", "--loader", "fabric", "--loader-version", "0.15")
        assertEquals(0, code)
        assertTrue(out.contains("Instance registered"))
        assertEquals(InstanceTarget("1.20.1", "fabric", "0.15"), Installer(other).target())
        assertTrue(cli("config", "show").first == 0 && Files.readString(state.resolve("config.json")).contains("second"))
        assertEquals(1, cli("instances", "add", "bad name", other.toString(), "--minecraft-version", "1.20.1", "--loader", "fabric").first)
        assertEquals(1, cli("instances", "add", "third", home.resolve("missing").toString(), "--minecraft-version", "1.20.1", "--loader", "fabric").first)
    }

    /** Discovery only prints candidates and never registers anything. */
    @Test
    fun instancesDiscover() {
        val (code, out) = cli("instances", "discover")
        assertEquals(0, code)
        assertTrue(out.contains("Candidates only"))
    }

    /** Scanning an instance prints the inventory of its mods directory offline. */
    @Test
    fun modsScanAndList() {
        val mods = Installer(instance).mods
        Fixtures.jar(mods.resolve("a.jar"), "alpha")
        val scan = cli("mods", "scan", "--instance", "main")
        assertEquals(0, scan.first)
        assertEquals(wire.encodeToString(Scanner().scan(mods)) + System.lineSeparator(), scan.second)
        assertEquals(scan, cli("mods", "list", "--instance", "main", "--json"))
        assertEquals(1, cli("mods", "scan", "--instance", "ghost").first)
        assertEquals(1 to "", cli("mods", "list", "--instance", "ghost", "--json"))
    }

    /** Subcommands offer help only; the version flags stay usage errors that run nothing. */
    @Test
    fun subcommandRejectsVersionFlags() {
        assertEquals(2 to "", cli("mods", "scan", "--instance", "main", "--version"))
        assertEquals(2 to "", cli("mods", "scan", "--instance", "main", "-V"))
    }

    /** The mod list shows each file with the ids and versions it declares. */
    @Test
    fun modsListIsReadable() {
        val mods = Installer(instance).mods
        Fixtures.modJar(mods.resolve("alpha-1.jar"), ModInfo("alpha", "1.0.0"))
        Fixtures.modJar(mods.resolve("multi.jar"), ModInfo("beta", "2.1"), ModInfo("gamma", "3"))
        val (code, out) = cli("mods", "list", "--instance", "main")
        assertEquals(0, code)
        assertReadable(out)
        assertEquals(
            "alpha-1.jar\n  alpha 1.0.0\nmulti.jar\n  beta 2.1\n  gamma 3\n",
            out.replace(System.lineSeparator(), "\n")
        )
    }

    /** A large mod list stays within 80 columns and keeps every file, id and version. */
    @Test
    fun largeModsListWraps() {
        val mods = Installer(instance).mods
        val expected =
            (0 until 300).map {
                Fixtures.jar(mods.resolve("mod-$it.jar"), "synthetic$it")
                "mod-$it.jarsynthetic${it}1"
            }
        val name = "very-long-".repeat(12) + ".jar"
        val id = "longid".repeat(16)
        val version = "1.0.0-" + "beta.".repeat(24)
        Fixtures.modJar(mods.resolve(name), ModInfo(id, version))
        val (code, out) = cli("mods", "list", "--instance", "main")
        assertEquals(0, code)
        assertReadable(out)
        val compact = out.filterNot(Char::isWhitespace)
        assertEquals(emptyList(), (expected + "$name$id$version").filterNot { it in compact })
    }

    /** Every command group describes each of its subcommands. */
    @Test
    fun helpDescribesEveryCommand() {
        val root = clientCommandLine()
        val groups = (listOf(emptyList<String>() to root) + commandTree(root)).filter { it.second.subcommands.isNotEmpty() }
        val undescribed =
            groups.flatMap { (path, group) ->
                val (code, out) = cli(*path.toTypedArray(), "--help")
                assertEquals(0, code)
                val listing = out.lines().dropWhile { it != "Commands:" }
                group.subcommands.keys
                    .filterNot { name -> listing.any { Regex("""  ${Regex.escape(name)}\s+\S.*""").matches(it) } }
                    .map { (path + it).joinToString(" ") }
            }
        assertEquals(emptyList(), undescribed)
    }

    /** Every command in the tree answers `--help` with its own usage. */
    @Test
    fun everyCommandAcceptsHelp() {
        val rejected =
            commandTree(clientCommandLine()).map { it.first }.filterNot { path ->
                val (code, out) = cli(*path.toTypedArray(), "--help")
                code == 0 && "Usage: modsync ${path.joinToString(" ")}" in out
            }
        assertEquals(emptyList(), rejected.map { it.joinToString(" ") })
    }

    /** The commands with machine-readable output document `--json`. */
    @Test
    fun helpDocumentsJson() {
        listOf("servers list", "mods list", "sync apply").forEach {
            val (code, out) = cli(*it.split(" ").toTypedArray(), "--help")
            assertEquals(0, code, it)
            assertTrue("--json" in out, "$it: $out")
        }
    }

    /** All commands below [line], each with its path from the root. */
    private fun commandTree(
        line: CommandLine,
        path: List<String> = emptyList()
    ): List<Pair<List<String>, CommandLine>> =
        line.subcommands.flatMap { (name, child) -> listOf(path + name to child) + commandTree(child, path + name) }

    private fun assertReadable(out: String) {
        assertFalse('\u001b' in out, "ANSI escape in output")
        assertEquals(emptyList(), out.lines().filter { it.length > 80 }, "lines over 80 columns")
    }

    /** Cached manifests are shown with their age and never claim to be current. */
    @Test
    fun syncCached() {
        val server = UUID.randomUUID().toString()
        assertEquals(1, cli("sync", "cached", "--server", server).first)
        Files.writeString(state.resolve("manifest-$server.cached-at"), Instant.now().minusSeconds(120).toString())
        Files.writeString(state.resolve("manifest-$server.json"), "{\"cached\":true}")
        val (code, out) = cli("sync", "cached", "--server", server)
        assertEquals(0, code)
        assertTrue(out.contains("Cached at") && out.contains("{\"cached\":true}"))
        assertEquals(1, cli("sync", "cached", "--server", "not-a-uuid").first)
    }

    /** Rollback and verification refuse to act without recorded state. */
    @Test
    fun syncWithoutRecordedState() {
        assertEquals(1, cli("sync", "rollback", "--instance", "main").first)
        assertEquals(1, cli("sync", "verify", "--instance", "main").first)
    }

    /** Verification fails offline, naming the files, when several installed files provide the same mod. */
    @Test
    fun verifyRejectsDuplicateMods() {
        val installer = Installer(instance)
        Fixtures.modJar(installer.mods.resolve("alpha-1.jar"), ModInfo("alpha", "1.0.0"))
        Fixtures.modJar(installer.mods.resolve("alpha-2.jar"), ModInfo("alpha", "2.0.0"))
        val manifest = Manifest("s", 1, "1.21.1", "neoforge", null, emptyList(), "2026-01-01T00:00:00Z", "d")
        secureWrite(instance.resolve(".modsync/managed.json"), wire.encodeToString(ManagedState.serializer(), ManagedState(emptyMap(), manifest, emptyMap())))
        val (code, out) = cli("sync", "verify", "--instance", "main")
        assertEquals(1, code)
        assertTrue(out.contains("DUPLICATE mod alpha is provided by alpha-1.jar, alpha-2.jar"), out)
    }

    /** Online commands fail closed when the server is unreachable. */
    @Test
    fun onlineCommandsFailClosed() {
        assertEquals(1, cli("connection", "test").first)
        assertEquals(1, cli("servers", "list").first)
        assertEquals(1, cli("personal", "list").first)
        assertEquals(1, cli("login", "--username", "u", "--password-file", home.resolve("pw").toString()).first)
    }

    /** The terminal UI launcher needs an explicit distribution directory. */
    @Test
    fun interactiveNeedsDistribution() {
        assertEquals(1, cli("interactive", "--tui-home", home.resolve("missing").toString()).first)
        assertFalse(Files.exists(home.resolve("missing")))
    }
}
