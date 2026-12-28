package de.alexandermora.modsync.server

import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.LoggerContext
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The benchmark probe's cleanup, against the real server context. */
class ProfileLoadProbeTest : ProfileApiHarness() {
    /** A probe whose sampler never stops still detaches its log appender when closed. */
    @Test
    fun aProbeDetachesItsAppenderWhenTheSamplerFails() {
        val loggingContext = LogManager.getContext(false) as LoggerContext
        val category = "de.alexandermora.modsync.server.profile"

        fun listAppenders() =
            loggingContext.configuration.loggers[category]
                ?.appenders
                ?.keys
                ?.count { it.startsWith("profile-capture-") } ?: 0
        val before = listAppenders()
        val stuck =
            object : AbstractExecutorService() {
                override fun execute(command: Runnable) = Unit

                override fun shutdown() = Unit

                override fun shutdownNow() = emptyList<Runnable>()

                override fun isShutdown() = false

                override fun isTerminated() = false

                override fun awaitTermination(
                    timeout: Long,
                    unit: TimeUnit
                ) = true
            }
        val probe = ProfileLoadProbe(context, { emptyMap() }, { 0L to 0L }, stuck, true)
        assertEquals(before + 1, listAppenders())

        assertFailsWith<TimeoutException> { probe.close() }

        assertEquals(before, listAppenders(), "the appender stayed attached")
    }
}
