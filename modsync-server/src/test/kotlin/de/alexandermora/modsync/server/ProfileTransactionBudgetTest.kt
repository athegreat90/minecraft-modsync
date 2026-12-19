package de.alexandermora.modsync.server

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.context.support.GenericApplicationContext
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals

/**
 * Pins how many database transactions one profile save opens: exactly one, the write, whatever the number of
 * artifacts. The ownership pre-check and every user-created registry check before a Modrinth batch are single autocommit
 * statements, so a save never pays for an extra transaction's `SET autocommit`, `SET SESSION TRANSACTION READ ONLY` and
 * `COMMIT` round trips.
 *
 * Counts `commit()` and `setReadOnly(true)` on the connections of this test's own application context only (a test-only
 * wrapper around its [DataSource]), so other test classes running in parallel do not disturb the numbers.
 */
class ProfileTransactionBudgetTest : ProfileApiHarness() {
    override fun initialize(context: GenericApplicationContext) {
        context.beanFactory.addBeanPostProcessor(
            object : BeanPostProcessor {
                override fun postProcessAfterInitialization(
                    bean: Any,
                    beanName: String
                ): Any = if (bean is DataSource) counting(bean) else bean
            }
        )
    }

    @Test
    fun aSaveOpensOnlyTheWriteTransactionWithOrWithoutArtifacts() {
        val replaced = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(replaced, "existing", emptyList())).status)
        val three = listOf(artifact("budget-a"), artifact("budget-b"), artifact("budget-c"))
        listOf(
            "create, 0 artifacts" to { put(alice, profile(UUID.randomUUID().toString(), "zero", emptyList())) },
            "replace, 0 artifacts" to { put(alice, profile(replaced, "zero again", emptyList())) },
            "create, 3 artifacts" to { put(alice, profile(UUID.randomUUID().toString(), "three", three)) },
            "replace, 3 artifacts" to { put(alice, profile(replaced, "three", three)) }
        ).forEach { (name, save) ->
            commits.set(0)
            readOnly.set(0)
            val answer = save()
            assertEquals(200, answer.status, "$name: ${answer.body}")
            assertEquals(1, commits.get(), "$name: transactions committed")
            assertEquals(0, readOnly.get(), "$name: read-only transactions opened")
        }
    }

    private fun counting(target: DataSource): DataSource =
        Proxy.newProxyInstance(DataSource::class.java.classLoader, arrayOf(DataSource::class.java)) { _, method, args ->
            val result = forward(target, method, args)
            if (method.name == "getConnection") countingConnection(result as Connection) else result
        } as DataSource

    private fun countingConnection(target: Connection): Connection =
        Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            when {
                method.name == "commit" -> commits.incrementAndGet()
                method.name == "setReadOnly" && args?.firstOrNull() == true -> readOnly.incrementAndGet()
            }
            forward(target, method, args)
        } as Connection

    private fun forward(
        target: Any,
        method: java.lang.reflect.Method,
        args: Array<out Any?>?
    ): Any? =
        try {
            method.invoke(target, *(args ?: emptyArray()))
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }

    private companion object {
        val commits = AtomicInteger()
        val readOnly = AtomicInteger()
    }
}
