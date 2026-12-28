package de.alexandermora.modsync.server

import org.apache.logging.log4j.Level
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.LoggerContext
import org.slf4j.LoggerFactory
import org.slf4j.spi.SLF4JServiceProvider
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class ServerLoggingTest {
    @Test
    fun serverHasOneProviderWithoutReverseBridgesOrVendorTestUtilities() {
        val loader = javaClass.classLoader
        val providers =
            ServiceLoader
                .load(SLF4JServiceProvider::class.java, loader)
                .stream()
                .map { it.type().name }
                .toList()
        assertEquals(listOf("org.apache.logging.slf4j.SLF4JServiceProvider"), providers)
        assertNull(loader.getResource("org/apache/logging/slf4j/SLF4JLoggerContextFactory.class"))
        assertNull(loader.getResource("org/slf4j/bridge/SLF4JBridgeHandler.class"))
        assertNull(loader.getResource("ch/qos/logback/core/testUtil/EnvUtilForTests.class"))
    }

    @Test
    fun childMessagesAreFormattedFilteredAndDetachedOnFailure() {
        val category = "qa.capture.profile"
        val child = LoggerFactory.getLogger("$category.worker")
        val context = LogManager.getContext(false) as LoggerContext
        val before = context.configuration.getLoggerConfig(category)
        val beforeLevel = before.level
        val failure = IllegalStateException("test failure")
        val thrown =
            assertFailsWith<IllegalStateException> {
                ProfileLogCapture(category, Level.INFO).use { capture ->
                    child.debug("not included")
                    child.info("replaying {}", 42)
                    LoggerFactory.getLogger("qa.capture.other").warn("unrelated")
                    assertEquals(listOf("replaying 42"), capture.messages())
                    throw failure
                }
            }
        assertSame(failure, thrown)
        assertSame(before, context.configuration.getLoggerConfig(category))
        assertEquals(beforeLevel, before.level)
    }

    @Test
    fun restoresTheExactLoggerAndItsLevelAfterNestedCapture() {
        val category = "qa.capture.level"
        val logger = LoggerFactory.getLogger(category)
        ProfileLogCapture(category, Level.WARN).use { outer ->
            ProfileLogCapture(category, Level.DEBUG).use { inner ->
                logger.debug("inside")
                assertEquals(listOf("inside"), inner.messages())
            }
            logger.info("filtered")
            logger.warn("outside")
            assertEquals(listOf("outside"), outer.messages())
            assertEquals(false, logger.isInfoEnabled)
        }
    }
}
