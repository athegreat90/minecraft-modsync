package de.alexandermora.modsync.server

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.zaxxer.hikari.HikariDataSource
import io.micrometer.core.instrument.MeterRegistry
import jakarta.persistence.EntityManagerFactory
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.hibernate.SessionFactory
import org.slf4j.LoggerFactory
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.transaction.ConfigurableTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener
import java.lang.management.ManagementFactory
import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.LongAdder
import javax.sql.DataSource

/** MariaDB status counters a scenario reports as deltas: round trips, statement kinds and InnoDB lock activity. */
val SERVER_COUNTERS =
    listOf(
        "Questions",
        "Com_select",
        "Com_insert",
        "Com_update",
        "Com_delete",
        "Com_delete_multi",
        "Com_commit",
        "Com_rollback",
        "Com_set_option",
        "Innodb_deadlocks",
        "Innodb_row_lock_waits",
        "Innodb_row_lock_time"
    )

/**
 * Times the transactions the application's transaction manager runs (test-only, registered once per application):
 * how many, how many read-only, total begin-to-end time and total commit time.
 */
class TransactionTimer : TransactionExecutionListener {
    private val began = ThreadLocal<Long>()
    private val committing = ThreadLocal<Long>()
    val transactions = LongAdder()
    val readOnly = LongAdder()
    val rollbacks = LongAdder()
    val transactionNanos = LongAdder()
    val commitNanos = LongAdder()

    override fun afterBegin(
        transaction: TransactionExecution,
        beginFailure: Throwable?
    ) {
        if (beginFailure != null || !transaction.isNewTransaction) return
        began.set(System.nanoTime())
        transactions.increment()
        if (transaction.isReadOnly) readOnly.increment()
    }

    override fun beforeCommit(transaction: TransactionExecution) {
        if (transaction.isNewTransaction) committing.set(System.nanoTime())
    }

    override fun afterCommit(
        transaction: TransactionExecution,
        commitFailure: Throwable?
    ) {
        if (!transaction.isNewTransaction) return
        val now = System.nanoTime()
        committing.get()?.let { commitNanos.add(now - it) }
        finish(now)
    }

    override fun afterRollback(
        transaction: TransactionExecution,
        rollbackFailure: Throwable?
    ) {
        if (!transaction.isNewTransaction) return
        rollbacks.increment()
        finish(System.nanoTime())
    }

    private fun finish(now: Long) {
        began.get()?.let { transactionNanos.add(now - it) }
        began.remove()
        committing.remove()
    }

    /** The current totals, for deltas. */
    fun snapshot() = listOf(transactions.sum(), readOnly.sum(), rollbacks.sum(), transactionNanos.sum(), commitNanos.sum())

    companion object {
        /** The timer registered on [context]'s transaction manager, registering it the first time. */
        fun of(context: ConfigurableApplicationContext): TransactionTimer {
            val manager = context.getBean(PlatformTransactionManager::class.java) as ConfigurableTransactionManager
            return manager.transactionExecutionListeners.filterIsInstance<TransactionTimer>().firstOrNull() ?: TransactionTimer().also(manager::addListener)
        }
    }
}

/**
 * What the application, the JVM and MariaDB did during one scenario, reported as deltas: connection acquisition and
 * usage (Hikari through Micrometer), pool peaks (sampled every 2 ms when [sample] is set), transactions, Hibernate
 * statements, MariaDB counters, provider time, replays, CPU, allocation and GC.
 *
 * Closing it always stops the sampler and detaches the log appender, also when the scenario failed.
 */
class ProfileLoadProbe(
    private val context: ConfigurableApplicationContext,
    private val serverStatus: () -> Map<String, Long>,
    private val provider: () -> Pair<Long, Long>,
    threads: ExecutorService,
    private val sample: Boolean
) : AutoCloseable {
    private val registry = context.getBean(MeterRegistry::class.java)
    private val hikari = context.getBean(DataSource::class.java).unwrap(HikariDataSource::class.java)
    private val timer = TransactionTimer.of(context)
    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    private val threadsBean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val before = serverStatus()
    private val transactionsBefore = timer.snapshot()
    private val acquireBefore = timerTotals("hikaricp.connections.acquire")
    private val usageBefore = timerTotals("hikaricp.connections.usage")
    private val statementsBefore = statements()
    private val providerBefore = provider()
    private val cpuBefore = os.processCpuTime
    private val allocatedBefore = threadsBean.totalThreadAllocatedBytes
    private val gcBefore = gc()
    private val peakActive = AtomicInteger()
    private val peakWaiting = AtomicInteger()
    private val sampling = AtomicBoolean(sample)
    private val sampler =
        threads.submit {
            while (sampling.get()) {
                peakActive.accumulateAndGet(hikari.hikariPoolMXBean.activeConnections, ::maxOf)
                peakWaiting.accumulateAndGet(hikari.hikariPoolMXBean.threadsAwaitingConnection, ::maxOf)
                Thread.sleep(2)
            }
        }

    // Attached last, so a constructor that fails earlier leaves no appender behind.
    private val replays = ListAppender<ILoggingEvent>().apply { start() }
    private val profileLogger = (LoggerFactory.getLogger("de.alexandermora.modsync.server.profile") as Logger).also { it.addAppender(replays) }

    /** Adds every delta to [report]; [saved] is the number of successful saves, for per-save ratios. */
    fun report(
        report: JsonObjectBuilder,
        saved: Int
    ) {
        stopSampling()
        val after = serverStatus()

        fun perSave(value: Double) = if (saved == 0) -1.0 else value / saved
        SERVER_COUNTERS.forEach { name -> report.put("db_$name", (after[name] ?: 0) - (before[name] ?: 0)) }
        report.put("questionsPerSave", perSave(((after["Questions"] ?: 0) - (before["Questions"] ?: 0)).toDouble()))
        val (transactions, readOnly, rollbacks, transactionNanos, commitNanos) = timer.snapshot().zip(transactionsBefore) { a, b -> a - b }
        report.put("transactions", transactions)
        report.put("readOnlyTransactions", readOnly)
        report.put("rolledBackTransactions", rollbacks)
        report.put("transactionsPerSave", perSave(transactions.toDouble()))
        report.put("transactionMillisMean", if (transactions == 0L) -1.0 else transactionNanos / 1e6 / transactions)
        report.put("commitMillisMean", if (transactions == 0L) -1.0 else commitNanos / 1e6 / transactions)
        val acquire = timerTotals("hikaricp.connections.acquire")
        val usage = timerTotals("hikaricp.connections.usage")
        report.put("connectionAcquisitions", acquire.first - acquireBefore.first)
        report.put("acquisitionsPerSave", perSave((acquire.first - acquireBefore.first).toDouble()))
        report.put("acquisitionMillisTotal", acquire.second - acquireBefore.second)
        report.put("acquisitionMillisMean", mean(acquire, acquireBefore))
        report.put("connectionUsageMillisMean", mean(usage, usageBefore))
        report.put("poolSize", hikari.maximumPoolSize)
        report.put("peakActiveConnections", if (sample) peakActive.get() else -1)
        report.put("peakThreadsAwaitingConnection", if (sample) peakWaiting.get() else -1)
        report.put("hibernateStatementsPerSave", perSave((statements() - statementsBefore).toDouble()))
        val (providerNanos, providerRequests) = provider().let { (n, r) -> (n - providerBefore.first) to (r - providerBefore.second) }
        report.put("providerRequests", providerRequests)
        report.put("providerMillisTotal", providerNanos / 1e6)
        val messages = replays.list.map { it.formattedMessage }
        report.put("replays", messages.count { it.contains("replaying") })
        report.put("driftFallbacks", messages.count { it.contains("did not match the stored payload") || it.contains("its payload did not list") || it.contains("does not decode") })
        report.put("staleFallbacks", messages.count { it.contains("stale snapshot") })
        report.put("cpuMillis", (os.processCpuTime - cpuBefore) / 1e6)
        report.put("allocatedMegabytes", (threadsBean.totalThreadAllocatedBytes - allocatedBefore) / 1e6)
        val (collections, gcMillis) = gc().let { (c, t) -> (c - gcBefore.first) to (t - gcBefore.second) }
        report.put("gcCollections", collections)
        report.put("gcMillis", gcMillis)
        report.put("heapUsedMegabytes", ManagementFactory.getMemoryMXBean().heapMemoryUsage.used / 1e6)
    }

    override fun close() {
        try {
            stopSampling()
        } finally {
            profileLogger.detachAppender(replays)
        }
    }

    private fun stopSampling() {
        sampling.set(false)
        sampler.get(10, TimeUnit.SECONDS)
    }

    /** Count and total milliseconds of a Micrometer timer, or zeros when the meter is not registered. */
    private fun timerTotals(name: String): Pair<Long, Double> = registry.find(name).timer()?.let { it.count() to it.totalTime(TimeUnit.MILLISECONDS) } ?: (0L to 0.0)

    private fun mean(
        now: Pair<Long, Double>,
        then: Pair<Long, Double>
    ) = (now.first - then.first).let { n -> if (n == 0L) -1.0 else (now.second - then.second) / n }

    private fun statements(): Long =
        context
            .getBean(EntityManagerFactory::class.java)
            .unwrap(SessionFactory::class.java)
            .statistics.prepareStatementCount

    private fun gc(): Pair<Long, Long> = ManagementFactory.getGarbageCollectorMXBeans().let { beans -> beans.sumOf { maxOf(0, it.collectionCount) } to beans.sumOf { maxOf(0, it.collectionTime) } }
}

/**
 * The run's conditions, recorded with the results (no host names or paths).
 *
 * @param query Answers a one-value SQL query on the test database.
 */
fun runEnvironment(
    started: Instant,
    seed: Long,
    requests: Int,
    hikari: HikariDataSource,
    hibernateStatistics: Boolean,
    query: (String) -> String
) = buildJsonObject {
    val runtime = ManagementFactory.getRuntimeMXBean()
    put("started", started.toString())
    put("seed", seed)
    put("requests", requests)
    put("java", System.getProperty("java.version"))
    put("vm", runtime.vmName)
    put("jvmFlags", JsonArray(runtime.inputArguments.filter { it.startsWith("-X") }.map(::JsonPrimitive)))
    put("processors", Runtime.getRuntime().availableProcessors())
    put("maxHeapMegabytes", Runtime.getRuntime().maxMemory() / 1_000_000)
    put("poolSize", hikari.maximumPoolSize)
    put("connectionTimeoutMillis", hikari.connectionTimeout)
    put("database", query("SELECT VERSION()"))
    put("isolation", query("SELECT @@transaction_isolation"))
    put("hibernateStatistics", hibernateStatistics)
}
