package de.alexandermora.modsync.client.tui

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Smoke tests of the installed distribution, whose generated start script runs on the JDK of the test JVM. */
class LauncherTest {
    @TempDir
    lateinit var temp: Path

    private val bin = Path.of(checkNotNull(System.getProperty("modsync.tui.install"))).resolve("bin")
    private val windows = System.getProperty("os.name").startsWith("Windows")

    private class Run(val status: Int, val out: String, val err: String)

    /** Pipes [input] into the start script; files instead of pipes so a chatty or stuck child cannot block the test. */
    private fun launch(input: String): Run {
        val script = bin.resolve(if (windows) "modsync-client-tui.bat" else "modsync-client-tui").toString()
        val stdin = Files.writeString(temp.resolve("stdin"), input)
        val stdout = temp.resolve("stdout")
        val stderr = temp.resolve("stderr")
        val builder =
            ProcessBuilder(if (windows) listOf("cmd.exe", "/c", script) else listOf(script))
                .directory(temp.toFile())
                .redirectInput(stdin.toFile())
                .redirectOutput(stdout.toFile())
                .redirectError(stderr.toFile())
        builder.environment().apply {
            // Options inherited from the caller could hide a JVM warning or print one of their own.
            listOf("JAVA_OPTS", "MODSYNC_CLIENT_TUI_OPTS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS").forEach(::remove)
            put("JAVA_HOME", System.getProperty("java.home"))
            put("MODSYNC_STATE_DIR", temp.resolve("state").toString())
        }
        val process = builder.start()
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "The launcher did not exit")
        } finally {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
        }
        return Run(process.exitValue(), Files.readString(stdout), Files.readString(stderr))
    }

    // Without a terminal JLine may never touch native code, so the packaged default is asserted as well.
    @Test
    fun startScriptsGrantNativeAccessByDefault() {
        for (name in listOf("modsync-client-tui", "modsync-client-tui.bat")) {
            val defaults = Files.readAllLines(bin.resolve(name)).single { it.removePrefix("set ").startsWith("DEFAULT_JVM_OPTS=") }
            assertContains(defaults, "--enable-native-access=ALL-UNNAMED", message = name)
        }
    }

    @Test
    fun installedLauncherShowsHelpRunsCommandsAndExitsWithoutJvmWarnings() {
        val run = launch("help\nservers --help\n  exit  \nconfig --help\n")

        assertEquals(0, run.status, run.err)
        assertContains(run.out, "Usage: modsync [", message = run.err)
        assertContains(run.out, "Usage: modsync servers", message = run.err)
        assertFalse("Usage: modsync config" in run.out, "Input after exit was executed")
        assertFalse("Unmatched argument" in run.err, run.err)
        for (warning in listOf("restricted method", "enable-native-access")) {
            assertFalse(warning in run.out + run.err, run.err)
        }
    }
}
