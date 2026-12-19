package de.alexandermora.modsync.server

import de.alexandermora.modsync.modrinth.ModrinthUnavailable
import de.alexandermora.modsync.server.common.Conflict
import de.alexandermora.modsync.server.profile.MAX_BACKOFF_MILLIS
import de.alexandermora.modsync.server.profile.MIN_BACKOFF_MILLIS
import de.alexandermora.modsync.server.profile.PROJECT_ID_COLLISION
import de.alexandermora.modsync.server.profile.ProfileIdTaken
import de.alexandermora.modsync.server.profile.SAVE_ATTEMPTS
import de.alexandermora.modsync.server.profile.SaveFailure
import de.alexandermora.modsync.server.profile.backoffMillis
import de.alexandermora.modsync.server.profile.busy
import de.alexandermora.modsync.server.profile.classify
import de.alexandermora.modsync.server.profile.retryable
import de.alexandermora.modsync.server.profile.retrying
import jakarta.persistence.RollbackException
import org.hibernate.exception.ConstraintViolationException
import org.hibernate.exception.LockAcquisitionException
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.orm.jpa.JpaSystemException
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import java.sql.SQLException
import java.sql.SQLIntegrityConstraintViolationException
import java.sql.SQLNonTransientConnectionException
import java.sql.SQLTransactionRollbackException
import java.sql.SQLTransientConnectionException
import java.time.Duration
import java.util.concurrent.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Verifies which failed profile writes are replayed, how often, and how long the pauses between them are. */
class ProfileRetryTest {
    private val deadlock = SQLTransactionRollbackException("Deadlock found when trying to get lock", "40001", 1213)

    private fun deadlock() = SQLTransactionRollbackException("Deadlock found when trying to get lock", "40001", 1213)

    private val lockWaitTimeout = SQLException("Lock wait timeout exceeded", "HY000", 1205)

    /** Deadlock victims are replayed however Spring, Hibernate or the transaction manager wrap them, also at commit. */
    @Test
    fun deadlocksAreRetryable() {
        assertTrue(retryable(CannotAcquireLockException("could not execute statement", deadlock)))
        assertTrue(retryable(LockAcquisitionException("could not execute statement", deadlock, "insert")))
        assertTrue(retryable(TransactionSystemException("Could not commit JPA transaction", RollbackException("commit failed", deadlock))))
        val certification = SQLException("WSREP detected deadlock/conflict and aborted the transaction", "40001", 1213)
        assertTrue(retryable(JpaSystemException(RuntimeException(certification))))
        assertTrue(retryable(DataAccessResourceFailureException("rollback", SQLException("serialization failure", "40001", 0))))
        assertTrue(busy(CannotAcquireLockException("x", deadlock)))
    }

    /** Only the duplicate key of the new profile's own insert is replayed, never another constraint violation. */
    @Test
    fun onlyTheProfileInsertCollisionIsRetryable() {
        val duplicate = SQLIntegrityConstraintViolationException("Duplicate entry for key 'PRIMARY'", "23000", 1062)
        assertTrue(retryable(ProfileIdTaken(duplicate)))
        assertFalse(retryable(DataIntegrityViolationException("duplicate", duplicate)))
        val foreignKey = SQLIntegrityConstraintViolationException("Cannot add or update a child row", "23000", 1452)
        assertFalse(retryable(DataIntegrityViolationException("foreign key", foreignKey)))
        assertFalse(busy(DataIntegrityViolationException("foreign key", foreignKey)))
    }

    /** A lock wait timeout already waited long; it is not replayed but still answered as busy. */
    @Test
    fun lockWaitTimeoutsAreBusyButNotRetried() {
        val timeout = CannotAcquireLockException("could not execute statement", lockWaitTimeout)
        assertFalse(retryable(timeout))
        assertTrue(busy(timeout))
        val reportedAsSerialization = CannotAcquireLockException("x", SQLException("Lock wait timeout exceeded", "40001", 1205))
        assertFalse(retryable(reportedAsSerialization))
        assertTrue(busy(reportedAsSerialization))
    }

    /** Lost connections (unknown commit outcome), refusals, provider failures and bugs are never replayed or busy. */
    @Test
    fun everythingElseIsNeitherRetriedNorBusy() {
        val failures =
            listOf(
                DataAccessResourceFailureException("connection lost", SQLNonTransientConnectionException("Connection reset", "08S01")),
                ResponseStatusException(HttpStatus.CONFLICT, "Profile ownership mismatch"),
                IllegalArgumentException("invalid"),
                ModrinthUnavailable("Modrinth temporarily unavailable"),
                IllegalStateException("bug")
            )
        failures.forEach { failure ->
            assertFalse(retryable(failure), failure.toString())
            assertFalse(busy(failure), failure.toString())
        }
    }

    /** A constraint violation anywhere in the graph wins over a deadlock next to it: 1452 + 1213, child 1062 + 40001. */
    @Test
    fun constraintViolationsWinOverDeadlocks() {
        val foreignKeyThenDeadlock = SQLIntegrityConstraintViolationException("Cannot add or update a child row", "23000", 1452).apply { nextException = deadlock() }
        val childDuplicateOverSerialization = SQLIntegrityConstraintViolationException("Duplicate entry for key 'PRIMARY'", "23000", 1062, deadlock())
        val notNullWrappingDeadlock = SQLException("Column 'payload' cannot be null", "23000", 1048, deadlock())
        listOf(
            DataIntegrityViolationException("foreign key", foreignKeyThenDeadlock),
            DataIntegrityViolationException("child duplicate", childDuplicateOverSerialization),
            DataIntegrityViolationException("not null", notNullWrappingDeadlock),
            ProfileIdTaken(SQLIntegrityConstraintViolationException("Cannot add or update a child row", "23000", 1452))
        ).forEach { failure ->
            assertFalse(retryable(failure), failure.toString())
            assertFalse(busy(failure), failure.toString())
        }
    }

    /** An unknown outcome (lost connection, 08xxx) is never replayed, even when a deadlock is chained to it. */
    @Test
    fun unknownOutcomesWinOverDeadlocks() {
        val failures =
            listOf(
                DataAccessResourceFailureException("connection lost", SQLNonTransientConnectionException("Connection reset", "08S01", 0, deadlock())),
                JpaSystemException(RuntimeException(SQLException("Connection failure during transaction", "08007").apply { nextException = deadlock() })),
                CannotAcquireLockException("x", deadlock()).apply { addSuppressed(SQLTransientConnectionException("Connection is not available", "08001")) },
                TransactionSystemException("Could not commit JPA transaction", RollbackException("commit failed", SQLException("Server has gone away", "HY000", 2006, deadlock()))),
                ProfileIdTaken(SQLIntegrityConstraintViolationException("Duplicate entry", "23000", 1062).apply { nextException = SQLNonTransientConnectionException("reset", "08S01") })
            )
        failures.forEach { failure ->
            assertFalse(retryable(failure), failure.toString())
            assertFalse(busy(failure), failure.toString())
        }
    }

    /** A lock wait timeout next to a serialization failure is busy, never replayed. */
    @Test
    fun aLockWaitTimeoutWinsOverASerializationFailure() {
        val failure = CannotAcquireLockException("x", SQLException("Lock wait timeout exceeded", "HY000", 1205).apply { nextException = deadlock() })
        assertFalse(retryable(failure))
        assertTrue(busy(failure))
    }

    /** Cancellation, interruption and errors carrying a deadlock are thrown unchanged, never replayed. */
    @Test
    fun cancellationAndInterruptionAreNeverReplayed() {
        val failures =
            listOf(
                CancellationException("cancelled").apply { initCause(deadlock()) },
                RuntimeException(InterruptedException("interrupted").apply { initCause(deadlock()) }),
                AssertionError("bug", deadlock())
            )
        failures.forEach { failure ->
            assertFalse(retryable(failure), failure.toString())
            assertFalse(busy(failure), failure.toString())
            var attempts = 0
            val thrown =
                runCatching {
                    retrying({ 20 }, { }) {
                        attempts++
                        throw failure
                    }
                }.exceptionOrNull()
            assertSame(failure, thrown)
            assertEquals(1, attempts)
        }
    }

    /** The new profile's own duplicate key is replayed, also when Hibernate reports it. */
    @Test
    fun theExpectedParentCollisionIsReplayed() {
        val duplicate = SQLIntegrityConstraintViolationException("Duplicate entry for key 'PRIMARY'", "23000", 1062)
        assertTrue(retryable(ProfileIdTaken(ConstraintViolationException("could not execute statement", duplicate, "insert into personal_profiles", "PRIMARY"))))
        assertTrue(busy(ProfileIdTaken(duplicate)))
    }

    /** A project id collision is final: never replayed and never "busy", also when a deadlock appears next to it. */
    @Test
    fun aProjectIdCollisionIsNeverReplayed() {
        val duplicate = SQLIntegrityConstraintViolationException("Duplicate entry for key 'PRIMARY'", "23000", 1062)
        val collision = Conflict(PROJECT_ID_COLLISION, "collision", ConstraintViolationException("could not execute statement", duplicate, "insert", "PRIMARY"))
        assertFalse(retryable(collision))
        assertFalse(busy(collision))
        assertFalse(retryable(collision.apply { addSuppressed(deadlock()) }))
        var attempts = 0
        assertSame(
            collision,
            runCatching {
                retrying(delay = { 0L }, sleep = {}) {
                    attempts++
                    throw collision
                }
            }.exceptionOrNull()
        )
        assertEquals(1, attempts)
    }

    /** A failure graph with cycles through causes or suppressed failures is classified without looping. */
    @Test
    fun cyclicFailureGraphsTerminate() {
        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            val outer = RuntimeException("outer")
            val inner = RuntimeException("inner", deadlock())
            outer.initCause(inner)
            inner.addSuppressed(outer)
            assertTrue(retryable(outer))
            val first = RuntimeException("first")
            val second = RuntimeException("second", first)
            first.initCause(second)
            assertFalse(retryable(first))
            assertFalse(busy(first))
        }
    }

    /** A first success is returned without pausing. */
    @Test
    fun aSuccessRunsOnce() {
        val pauses = mutableListOf<Long>()
        var attempts = 0

        val result =
            retrying({ 50 }, { pauses += it }) {
                attempts++
                "saved"
            }

        assertEquals("saved", result)
        assertEquals(1, attempts)
        assertEquals(emptyList(), pauses)
    }

    /** A deadlocked attempt is replayed after one pause of the chosen length. */
    @Test
    fun aDeadlockIsReplayedAfterAPause() {
        val pauses = mutableListOf<Long>()
        var attempts = 0

        val result =
            retrying({ 77 }, { pauses += it }) {
                attempts++
                if (attempts == 1) throw CannotAcquireLockException("x", deadlock)
                "saved"
            }

        assertEquals("saved", result)
        assertEquals(2, attempts)
        assertEquals(listOf(77L), pauses)
    }

    /** At most three attempts run, with a pause between attempts and none after the last; the last failure is thrown. */
    @Test
    fun attemptsAreCappedAtThree() {
        val pauses = mutableListOf<Long>()
        val failures = mutableListOf<RuntimeException>()

        val thrown =
            runCatching {
                retrying({ 20 }, { pauses += it }) {
                    throw CannotAcquireLockException("attempt ${failures.size + 1}", deadlock).also { failures += it }
                }
            }.exceptionOrNull()

        assertEquals(3, SAVE_ATTEMPTS)
        assertEquals(SAVE_ATTEMPTS, failures.size)
        assertEquals(listOf(20L, 20L), pauses)
        assertSame(failures.last(), thrown)
    }

    /** A failure that is not retryable is thrown unchanged at once. */
    @Test
    fun otherFailuresAreNotReplayed() {
        val refusal = ResponseStatusException(HttpStatus.CONFLICT, "Profile ownership mismatch")
        val timeout = CannotAcquireLockException("x", lockWaitTimeout)
        listOf(refusal, timeout).forEach { failure ->
            val pauses = mutableListOf<Long>()
            var attempts = 0

            val thrown =
                runCatching {
                    retrying({ 20 }, { pauses += it }) {
                        attempts++
                        throw failure
                    }
                }.exceptionOrNull()

            assertSame(failure, thrown)
            assertEquals(1, attempts)
            assertEquals(emptyList(), pauses)
        }
    }

    /** An interrupt during a pause stops the replays, keeps the interrupt flag and throws the failure. */
    @Test
    fun anInterruptStopsTheReplays() {
        var attempts = 0
        val failure = CannotAcquireLockException("x", deadlock)

        val thrown =
            try {
                runCatching {
                    retrying({ 20 }, { throw InterruptedException() }) {
                        attempts++
                        throw failure
                    }
                }.exceptionOrNull()
            } finally {
                assertTrue(Thread.interrupted(), "the interrupt flag was lost")
            }

        assertSame(failure, thrown)
        assertEquals(1, attempts)
        assertTrue(failure.suppressed.single() is InterruptedException)
    }

    /** Pauses are drawn uniformly from 20 to 120 ms, both ends included. */
    @Test
    fun pausesSpanTwentyToOneHundredTwentyMilliseconds() {
        val bounds = mutableListOf<Pair<Long, Long>>()

        fun pick(choose: (Long, Long) -> Long) =
            backoffMillis(
                object : Random() {
                    override fun nextBits(bitCount: Int) = 0

                    override fun nextLong(
                        from: Long,
                        until: Long
                    ): Long = choose(from, until).also { bounds += from to until }
                }
            )

        assertEquals(20L, MIN_BACKOFF_MILLIS)
        assertEquals(120L, MAX_BACKOFF_MILLIS)
        assertEquals(MIN_BACKOFF_MILLIS, pick { from, _ -> from })
        assertEquals(MAX_BACKOFF_MILLIS, pick { _, until -> until - 1 })
        assertEquals(List(2) { 20L to 121L }, bounds)
    }

    /**
     * Fails the way Spring's [TransactionTemplate] reports a rollback that itself failed: the rollback's
     * [TransactionSystemException] is thrown, carrying the attempt's own failure as its application exception.
     */
    private fun failedRollback(original: Throwable): TransactionSystemException {
        val manager =
            object : AbstractPlatformTransactionManager() {
                override fun doGetTransaction() = Any()

                override fun doBegin(
                    transaction: Any,
                    definition: TransactionDefinition
                ) = Unit

                override fun doCommit(status: DefaultTransactionStatus) = Unit

                override fun doRollback(status: DefaultTransactionStatus): Unit = throw TransactionSystemException("Could not roll back JPA transaction")
            }
        val thrown = runCatching { TransactionTemplate(manager).executeWithoutResult { _: TransactionStatus -> throw original } }.exceptionOrNull()
        return thrown as TransactionSystemException
    }

    /**
     * A rollback that failed leaves the attempt's outcome unknown, so it is never replayed and never answered "busy",
     * whatever replayable failure it hides: a deadlock, a serialization failure or the new profile's duplicate key,
     * also nested in other wrappers, suppressed or mixed with other failures.
     */
    @Test
    fun aFailedRollbackIsNeverReplayed() {
        val hidden =
            listOf(
                CannotAcquireLockException("could not execute statement", deadlock()),
                DataAccessResourceFailureException("x", SQLException("serialization failure", "40001", 0)),
                ProfileIdTaken(DataIntegrityViolationException("dup", SQLIntegrityConstraintViolationException("Duplicate entry", "23000", 1062)))
            )
        hidden.forEach { original ->
            val rollback = failedRollback(original)
            assertSame(original, rollback.applicationException, "Spring keeps the attempt's failure on the rollback failure")
            val shapes =
                listOf(
                    rollback,
                    JpaSystemException(RuntimeException(rollback)),
                    RuntimeException("outer").apply { addSuppressed(rollback) },
                    CannotAcquireLockException("mixed", deadlock()).apply { addSuppressed(rollback) },
                    CancellationException("cancelled").apply { initCause(rollback) }
                )
            shapes.forEach { failure ->
                assertEquals(SaveFailure.FAIL, classify(failure), "$original in ${failure.javaClass.simpleName}")
                assertFalse(retryable(failure))
                assertFalse(busy(failure))
                var attempts = 0
                var pauses = 0
                val thrown =
                    runCatching {
                        retrying(delay = { 1 }, sleep = { pauses++ }) {
                            attempts++
                            throw failure
                        }
                    }.exceptionOrNull()
                assertSame(failure, thrown)
                assertEquals(1, attempts)
                assertEquals(0, pauses, "no backoff before a terminal failure")
            }
        }
    }

    /** A commit-time failure is not a failed rollback: a confirmed deadlock reported at commit is still replayed. */
    @Test
    fun aDeadlockAtCommitIsStillReplayed() {
        val commit = TransactionSystemException("Could not commit JPA transaction", RollbackException("commit failed", deadlock()))
        assertEquals(null, commit.applicationException)
        assertEquals(SaveFailure.REPLAY, classify(commit))
        var attempts = 0
        val result = retrying(delay = { 1 }, sleep = {}) { if (++attempts < 2) throw commit else "saved" }
        assertEquals("saved", result)
        assertEquals(2, attempts)
    }
}
