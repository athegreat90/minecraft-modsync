package de.alexandermora.modsync.server

import org.apache.logging.log4j.Level
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.appender.AbstractAppender
import org.apache.logging.log4j.core.config.LoggerConfig
import org.apache.logging.log4j.core.config.Property
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/** Keep child logger events, never retain mutable Log4j events or change the root level. */
internal class ProfileLogCapture(
    private val category: String,
    private val threshold: Level? = null
) : AutoCloseable {
    private val context = LogManager.getContext(false) as LoggerContext
    private val configuration = context.configuration
    private val original = configuration.loggers[category]
    private val previousLevel = original?.explicitLevel
    private val target = original ?: LoggerConfig(category, configuration.getLoggerConfig(category).level, true)
    private val captured = ConcurrentLinkedQueue<String>()
    private val sink =
        object : AbstractAppender("profile-capture-${UUID.randomUUID()}", null, null, false, Property.EMPTY_ARRAY) {
            override fun append(event: LogEvent) {
                captured.add(event.message.formattedMessage)
            }
        }

    init {
        sink.start()
        if (threshold != null) target.level = threshold
        target.addAppender(sink, threshold, null)
        if (original == null) configuration.addLogger(category, target)
        context.updateLoggers()
    }

    fun messages(): List<String> = captured.toList()

    override fun close() {
        try {
            target.removeAppender(sink.name)
            if (original == null) {
                configuration.removeLogger(category)
            } else if (threshold != null) {
                original.level = previousLevel
            }
            context.updateLoggers()
        } finally {
            sink.stop()
        }
    }
}
