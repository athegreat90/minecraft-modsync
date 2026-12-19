package de.alexandermora.modsync.server

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.assertEquals

/**
 * Observes which InnoDB locks the artifact statements of a profile replacement take, and compares the range delete the
 * save uses with deletes and updates by exact primary key. Runs only with `MODSYNC_PROFILE_LOCKS=1`; writes its
 * findings to the directory in `MODSYNC_PROFILE_LOCKS_OUT` (default `build/profile-locks`).
 *
 * Every statement runs on plain JDBC connections in REPEATABLE READ, the application's isolation, against the per-class
 * test schema; nothing of the application's save code is involved, so the result describes MariaDB, not Hibernate.
 */
@EnabledIfEnvironmentVariable(named = "MODSYNC_PROFILE_LOCKS", matches = "1")
class ProfileLockDiagnostics : ProfileApiHarness() {
    private val out = File(System.getenv("MODSYNC_PROFILE_LOCKS_OUT") ?: "build/profile-locks").apply { mkdirs() }

    /** How the previous artifact rows of a replaced profile are removed. */
    enum class Strategy {
        /** `DELETE ... WHERE profile_id = ?`, as the save does today. */
        RANGE,

        /** Kept projects updated, removed ones deleted, both by full primary key; new ones inserted. */
        EXACT,

        /** Every previous row deleted by full primary key in one statement; all rows of the new set inserted. */
        EXACT_DELETE,

        /**
         * As [EXACT_DELETE], then a non-locking count of the profile's remaining rows in the transaction's snapshot
         * (taken before the parent lock, as the save's first reads do); rows left over fall back to [RANGE].
         */
        EXACT_SNAP,

        /** As [EXACT_SNAP], but the count is a locking read (`LOCK IN SHARE MODE`), which scans the profile's range. */
        EXACT_LOCKCOUNT
    }

    /**
     * One replacement holds its locks while the neighbouring profile inserts a key into the gap between them: records
     * whether the insert waits, and on which lock, for both strategies.
     */
    @Test
    fun gapEvidence() {
        val report = StringBuilder()
        sql("root") { it.execute("SET GLOBAL innodb_status_output_locks = ON") }
        Strategy.entries.forEach { strategy ->
            val (first, second) = adjacentPair()
            seed(first, listOf("m", "n"))
            seed(second, listOf("m", "n"))
            connection().use { holder ->
                connection().use { neighbour ->
                    lockParent(holder, first)
                    remove(holder, strategy, first, previous = listOf("m", "n"), next = listOf("n"))
                    val heldLocks = innodbStatus().substringAfter("TRANSACTIONS", "").lines().filter { "lock" in it.lowercase() && ("RECORD" in it || "TABLE" in it || "index" in it) }
                    lockParent(neighbour, second)
                    val insert = pool.submit<Unit> { insertChild(neighbour, second, "a") }
                    val waited = waits(insert)
                    val waitRows = if (waited) lockWaits() else emptyList()
                    report.appendLine("== $strategy: neighbour insert (second,'a') into the gap before (second,'m') ${if (waited) "WAITED" else "did not wait"}")
                    waitRows.forEach { report.appendLine("   wait: $it") }
                    heldLocks.take(40).forEach { report.appendLine("   held by the replacement: ${it.trim()}") }
                    holder.rollback()
                    runCatching { insert.get(10, TimeUnit.SECONDS) }.onFailure { report.appendLine("   insert ended with ${it.cause?.javaClass?.simpleName ?: it.javaClass.simpleName}") }
                    neighbour.rollback()
                }
            }
        }
        sql("root") { it.execute("SET GLOBAL innodb_status_output_locks = OFF") }
        File(out, "gap-evidence.txt").writeText(report.toString())
        println(report)
    }

    /**
     * Two neighbouring replacements interleaved statement by statement so each inserts into the gap the other locked:
     * records whether MariaDB reports a deadlock, and its own report of it, for both strategies.
     */
    @Test
    fun crossedReplacements() {
        val report = StringBuilder()
        Strategy.entries.forEach { strategy ->
            val (first, second) = adjacentPair()
            seed(first, listOf("m", "n"))
            seed(second, listOf("m", "n"))
            val deadlocksBefore = deadlocks()
            connection().use { a ->
                connection().use { b ->
                    lockParent(a, first)
                    lockParent(b, second)
                    remove(a, strategy, first, previous = listOf("m", "n"), next = listOf("m"))
                    val bRemove = pool.submit<Unit> { remove(b, strategy, second, previous = listOf("m", "n"), next = listOf("m")) }
                    val bRemoveWaited = waits(bRemove)
                    val aInsert = pool.submit<Unit> { insertChild(a, first, "z") }
                    val aInsertWaited = waits(aInsert)
                    val bInsert = if (bRemove.isDone) pool.submit<Unit> { insertChild(b, second, "a") } else null
                    val outcomes =
                        listOf("b remove" to bRemove, "a insert" to aInsert, "b insert" to bInsert).map { (name, task) ->
                            name to (task?.let { outcome(it) } ?: "not started (b still waiting)")
                        }
                    report.appendLine("== $strategy: b remove waited=$bRemoveWaited, a insert waited=$aInsertWaited")
                    outcomes.forEach { (name, result) -> report.appendLine("   $name: $result") }
                    val deadlocked = deadlocks() - deadlocksBefore
                    report.appendLine("   InnoDB deadlocks: $deadlocked")
                    if (deadlocked > 0) {
                        report.appendLine(innodbStatus().substringAfter("LATEST DETECTED DEADLOCK", "").substringBefore("TRANSACTIONS").prependIndent("   | "))
                    }
                    runCatching { a.rollback() }
                    runCatching { b.rollback() }
                }
            }
        }
        File(out, "crossed-replacements.txt").writeText(report.toString())
        println(report)
    }

    /**
     * Rounds of concurrent replacements of [PROFILES] adjacent profiles, the strategy rotating per round, each
     * transaction committed or rolled back as a deadlock victim (not replayed here): counts deadlocks, lock waits and
     * time per strategy, and checks after every round that each profile holds exactly its own rows.
     */
    @Test
    fun alternatingRounds() {
        val rounds = System.getenv("MODSYNC_PROFILE_LOCKS_ROUNDS")?.toInt() ?: 90
        val random = Random(System.getenv("MODSYNC_PROFILE_LOCKS_SEED")?.toLong() ?: 20261218L)
        val stats = Strategy.entries.associateWith { Stats() }
        val ids = (0 until PROFILES).map { "${UUID.randomUUID().toString().take(8)}-0000-4000-8000-${"%012d".format(it)}" }
        val current = ids.associateWith { listOf("m", "n") }.toMutableMap()
        ids.forEach { seed(it, current.getValue(it)) }
        val waitsBefore =
            sql("root") { st ->
                st.executeQuery("SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_waits'").use {
                    it.next()
                    it.getLong(2)
                }
            }
        repeat(rounds) { round ->
            val strategy = Strategy.entries[round % Strategy.entries.size]
            val next = ids.associateWith { VARIANTS[random.nextInt(VARIANTS.size)] }
            val barrier = CyclicBarrier(ids.size)
            val deadlocksBefore = deadlocks()
            val rowWaitsBefore = rowLockWaits()
            val begin = System.nanoTime()
            val committed =
                ids
                    .map { id ->
                        pool.submit<Boolean> {
                            connection().use { c ->
                                barrier.await(10, TimeUnit.SECONDS)
                                try {
                                    snapshot(c, id)
                                    lockParent(c, id)
                                    val kept = remove(c, strategy, id, current.getValue(id), next.getValue(id))
                                    next.getValue(id).filter { it !in kept }.forEach { insertChild(c, id, it) }
                                    c.commit()
                                    true
                                } catch (failure: SQLException) {
                                    c.rollback()
                                    if (failure.errorCode != DEADLOCK) throw failure
                                    false
                                }
                            }
                        }
                    }.map { it.get(60, TimeUnit.SECONDS) }
            val stat = stats.getValue(strategy)
            stat.fallbacks += fallbacks.getAndSet(0)
            stat.rounds++
            stat.saves += ids.size
            stat.victims += committed.count { !it }
            stat.deadlocks += deadlocks() - deadlocksBefore
            stat.rowLockWaits += rowLockWaits() - rowWaitsBefore
            stat.nanos += System.nanoTime() - begin
            ids.forEachIndexed { n, id -> if (committed[n]) current[id] = next.getValue(id) }
            ids.forEach { id -> assertEquals(current.getValue(id).sorted(), children(id), "round $round $strategy: rows of $id") }
        }
        val report =
            buildString {
                appendLine("rounds=$rounds profiles=$PROFILES (strategy rotating per round, transactions not replayed)")
                stats.forEach { (strategy, s) ->
                    appendLine(
                        "$strategy: rounds=${s.rounds} saves=${s.saves} victims=${s.victims} deadlocks=${s.deadlocks} " +
                            "deadlocks/100 saves=${"%.2f".format(100.0 * s.deadlocks / s.saves)} rowLockWaits=${s.rowLockWaits} fallbacks=${s.fallbacks} " +
                            "msPerRound=${"%.1f".format(s.nanos / 1e6 / s.rounds)}"
                    )
                }
                appendLine("Innodb_row_lock_waits total delta=${rowLockWaits() - waitsBefore}")
                appendLine("shared-lock syntax: LOCK IN SHARE MODE=${accepts("LOCK IN SHARE MODE")} FOR SHARE=${accepts("FOR SHARE")}")
                appendLine(
                    "server=" +
                        sql { st ->
                            st.executeQuery("SELECT VERSION()").use {
                                it.next()
                                it.getString(1)
                            }
                        }
                )
            }
        File(out, "alternating-rounds.txt").writeText(report)
        println(report)
    }

    /** Whether the server accepts a locking read ending in [clause]. */
    private fun accepts(clause: String): Boolean =
        runCatching { connection().use { c -> c.createStatement().use { it.executeQuery("SELECT id FROM personal_profiles LIMIT 1 $clause").close() } } }.isSuccess

    /** Fallbacks to a range delete taken in the current round, by any profile. */
    private val fallbacks = AtomicInteger()

    private class Stats {
        var fallbacks = 0
        var rounds = 0
        var saves = 0
        var victims = 0
        var deadlocks = 0L
        var rowLockWaits = 0L
        var nanos = 0L
    }

    /** Two profile ids that sort next to each other. */
    private fun adjacentPair(): Pair<String, String> {
        val stem = UUID.randomUUID().toString().take(8)
        return "$stem-0000-4000-8000-000000000001" to "$stem-0000-4000-8000-000000000002"
    }

    private fun seed(
        id: String,
        projects: List<String>
    ) = connection().use { c ->
        c.prepareStatement("INSERT INTO personal_profiles (id, user_id, name, payload) VALUES (?, ?, 'seed', '{}')").use {
            it.setString(1, id)
            it.setString(2, alice.id)
            it.executeUpdate()
        }
        projects.forEach { insertChild(c, id, it) }
        c.commit()
    }

    private fun connection(): Connection =
        DriverManager.getConnection(database.jdbcUrl, database.username, database.password).apply {
            autoCommit = false
            transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            createStatement().use { it.execute("SET SESSION innodb_lock_wait_timeout = 8") }
        }

    private fun lockParent(
        c: Connection,
        id: String
    ) = c.prepareStatement("SELECT id FROM personal_profiles WHERE id = ? FOR UPDATE").use {
        it.setString(1, id)
        it.executeQuery().use { rows -> check(rows.next()) }
    }

    /**
     * Removes the rows of [previous] that [next] does not keep, by [strategy], and returns the projects whose rows were
     * kept (empty for [Strategy.RANGE], which deletes them all).
     */
    private fun remove(
        c: Connection,
        strategy: Strategy,
        id: String,
        previous: List<String>,
        next: List<String>
    ): Set<String> =
        when (strategy) {
            Strategy.RANGE -> {
                c.prepareStatement("DELETE FROM personal_profile_mods WHERE profile_id = ?").use {
                    it.setString(1, id)
                    it.executeUpdate()
                }
                emptySet()
            }

            Strategy.EXACT -> {
                val kept = previous.filter { it in next }.toSet()
                kept.forEach { project ->
                    c.prepareStatement("UPDATE personal_profile_mods SET payload = '{\"v\":2}' WHERE profile_id = ? AND project_id = ?").use {
                        it.setString(1, id)
                        it.setString(2, project)
                        check(it.executeUpdate() == 1)
                    }
                }
                val removed = previous.filter { it !in next }
                if (removed.isNotEmpty()) {
                    c.prepareStatement("DELETE FROM personal_profile_mods WHERE profile_id = ? AND project_id IN (${removed.joinToString { "?" }})").use {
                        it.setString(1, id)
                        removed.forEachIndexed { n, project -> it.setString(n + 2, project) }
                        check(it.executeUpdate() == removed.size)
                    }
                }
                kept
            }

            Strategy.EXACT_SNAP, Strategy.EXACT_LOCKCOUNT -> {
                remove(c, Strategy.EXACT_DELETE, id, previous, next)
                val locking = if (strategy == Strategy.EXACT_LOCKCOUNT) " LOCK IN SHARE MODE" else ""
                val left =
                    c.prepareStatement("SELECT COUNT(*) FROM personal_profile_mods WHERE profile_id = ?$locking").use {
                        it.setString(1, id)
                        it.executeQuery().use { rows ->
                            rows.next()
                            rows.getInt(1)
                        }
                    }
                if (left > 0) {
                    fallbacks.incrementAndGet()
                    remove(c, Strategy.RANGE, id, previous, next)
                }
                emptySet()
            }

            Strategy.EXACT_DELETE -> {
                if (previous.isNotEmpty()) {
                    c.prepareStatement("DELETE FROM personal_profile_mods WHERE profile_id = ? AND project_id IN (${previous.joinToString { "?" }})").use {
                        it.setString(1, id)
                        previous.forEachIndexed { n, project -> it.setString(n + 2, project) }
                        check(it.executeUpdate() == previous.size)
                    }
                }
                emptySet()
            }
        }

    /** A plain consistent read, so the transaction's snapshot is taken here, before the parent lock. */
    private fun snapshot(
        c: Connection,
        id: String
    ) = c.prepareStatement("SELECT COUNT(*) FROM personal_profiles WHERE id = ?").use {
        it.setString(1, id)
        it.executeQuery().use { rows -> check(rows.next()) }
    }

    private fun insertChild(
        c: Connection,
        id: String,
        project: String
    ) = c.prepareStatement("INSERT INTO personal_profile_mods (profile_id, project_id, payload) VALUES (?, ?, '{}')").use {
        it.setString(1, id)
        it.setString(2, project)
        it.executeUpdate()
    }

    private fun children(id: String): List<String> =
        sql { st -> st.executeQuery("SELECT project_id FROM personal_profile_mods WHERE profile_id = '$id' ORDER BY project_id").use { buildList { while (it.next()) add(it.getString(1)) } } }

    /** Whether [task] is still blocked after a second: a lock wait. */
    private fun waits(task: Future<*>): Boolean =
        try {
            task.get(1, TimeUnit.SECONDS)
            false
        } catch (_: TimeoutException) {
            true
        } catch (_: Exception) {
            false
        }

    private fun outcome(task: Future<*>): String =
        runCatching { task.get(15, TimeUnit.SECONDS) }.fold(
            { "completed" },
            { failure ->
                val sql = generateSequence(failure) { it.cause }.filterIsInstance<SQLException>().firstOrNull()
                sql?.let { "failed with MariaDB error ${it.errorCode}" } ?: "failed with ${failure.javaClass.simpleName}"
            }
        )

    /** The waiting and the blocking lock of every current lock wait, as InnoDB describes them. */
    private fun lockWaits(): List<String> =
        sql("root") { st ->
            st
                .executeQuery(
                    "SELECT r.lock_mode, r.lock_type, r.lock_index, r.lock_data, b.lock_mode, b.lock_index, b.lock_data " +
                        "FROM information_schema.INNODB_LOCK_WAITS w " +
                        "JOIN information_schema.INNODB_LOCKS r ON r.lock_id = w.requested_lock_id " +
                        "JOIN information_schema.INNODB_LOCKS b ON b.lock_id = w.blocking_lock_id"
                ).use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(
                                "requested ${rows.getString(1)} ${rows.getString(2)} on ${rows.getString(3)} key ${rows.getString(4)}; " +
                                    "blocked by ${rows.getString(5)} on ${rows.getString(6)} key ${rows.getString(7)}"
                            )
                        }
                    }
                }
        }

    private fun innodbStatus(): String =
        sql("root") { st ->
            st.executeQuery("SHOW ENGINE INNODB STATUS").use {
                it.next()
                it.getString(3)
            }
        }

    private fun deadlocks(): Long =
        sql("root") { st ->
            st.executeQuery("SHOW GLOBAL STATUS LIKE 'Innodb_deadlocks'").use {
                it.next()
                it.getLong(2)
            }
        }

    private fun rowLockWaits(): Long =
        sql("root") { st ->
            st.executeQuery("SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_waits'").use {
                it.next()
                it.getLong(2)
            }
        }

    private companion object {
        const val DEADLOCK = 1213
        const val PROFILES = 10

        /** The replacement payloads of the adjacent end-to-end test: keys on both sides of the neighbours' keys, or none. */
        val VARIANTS = listOf(listOf("a", "m", "z"), emptyList(), listOf("m", "n"))
    }
}
