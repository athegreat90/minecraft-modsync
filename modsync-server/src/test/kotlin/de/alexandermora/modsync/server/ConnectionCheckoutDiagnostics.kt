package de.alexandermora.modsync.server

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.context.support.GenericApplicationContext
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals

/**
 * Attributes every pooled connection checkout of one profile save to the code that asked for it, to explain how many
 * checkouts a save costs. Runs only with `MODSYNC_PROFILE_CHECKOUTS=1`; writes `checkouts.txt` to the directory in
 * `MODSYNC_PROFILE_CHECKOUTS_OUT` (default `build/profile-checkouts`).
 *
 * The application's [DataSource] is wrapped by a test-only bean post-processor that records, for each
 * `getConnection`, the requesting thread and the application frames on its stack. Nothing else changes.
 */
@EnabledIfEnvironmentVariable(named = "MODSYNC_PROFILE_CHECKOUTS", matches = "1")
class ConnectionCheckoutDiagnostics : ProfileApiHarness() {
    private val out = File(System.getenv("MODSYNC_PROFILE_CHECKOUTS_OUT") ?: "build/profile-checkouts").apply { mkdirs() }

    override fun initialize(context: GenericApplicationContext) {
        context.beanFactory.addBeanPostProcessor(
            object : BeanPostProcessor {
                override fun postProcessAfterInitialization(
                    bean: Any,
                    beanName: String
                ): Any = if (bean is DataSource && enabled) recording(bean) else bean
            }
        )
    }

    /** Saves of the three kinds the load numbers report, each attributed checkout by checkout. */
    @Test
    fun checkoutsOfOneSave() {
        // Every create, warm-ups included, uses a new id; every replace uses one profile that already exists.
        val replaced = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(replaced, "existing", emptyList())).status)
        val three = listOf(artifact("c-a"), artifact("c-b"), artifact("c-c"))
        val report = StringBuilder()
        listOf(
            "create, 0 artifacts" to { put(alice, profile(UUID.randomUUID().toString(), "zero", emptyList())) },
            "replace, 0 artifacts" to { put(alice, profile(replaced, "zero again", emptyList())) },
            "create, 3 artifacts" to { put(alice, profile(UUID.randomUUID().toString(), "three", three)) },
            "replace, 3 artifacts" to { put(alice, profile(replaced, "three", three)) }
        ).forEach { (name, save) ->
            repeat(2) { save() } // warm-up: caches and lazy beans
            checkouts.clear()
            val answer = save()
            assertEquals(200, answer.status, answer.body)
            Thread.sleep(200) // anything the request triggers after answering
            val taken = checkouts.toList()
            report.appendLine("== $name: ${taken.size} checkouts")
            taken.forEachIndexed { n, (thread, frames) -> report.appendLine("  ${n + 1}. [$thread] ${frames.joinToString(" <- ")}") }
        }
        File(out, "checkouts.txt").writeText(report.toString())
        println(report)
    }

    private fun recording(target: DataSource): DataSource =
        Proxy.newProxyInstance(DataSource::class.java.classLoader, arrayOf(DataSource::class.java)) { _, method, args ->
            if (method.name == "getConnection") {
                val frames =
                    Thread
                        .currentThread()
                        .stackTrace
                        .filter { it.className.startsWith("de.alexandermora.modsync.server") && !it.className.contains("ConnectionCheckoutDiagnostics") }
                        .take(FRAMES)
                        .map { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                        .ifEmpty { listOf(frameworkCaller()) }
                checkouts += Thread.currentThread().name to frames
            }
            try {
                method.invoke(target, *(args ?: emptyArray()))
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }
        } as DataSource

    /** The nearest framework frame that is not JDK, proxy or connection-pool plumbing, when no application frame is on the stack. */
    private fun frameworkCaller(): String =
        Thread
            .currentThread()
            .stackTrace
            .firstOrNull { frame -> listOf("java.", "jdk.", "com.zaxxer", "kotlin.", "jdk.proxy", "de.alexandermora").none { frame.className.startsWith(it) } && "Proxy" !in frame.className }
            ?.let { "(no application frame) ${it.className}.${it.methodName}" } ?: "(no application frame)"

    private companion object {
        const val FRAMES = 4
        val enabled = System.getenv("MODSYNC_PROFILE_CHECKOUTS") == "1"
        val checkouts: MutableList<Pair<String, List<String>>> = Collections.synchronizedList(mutableListOf())
    }
}
