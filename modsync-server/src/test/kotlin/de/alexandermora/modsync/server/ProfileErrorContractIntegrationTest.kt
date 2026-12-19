package de.alexandermora.modsync.server

import de.alexandermora.modsync.protocol.wire
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.SQLNonTransientConnectionException
import java.sql.SQLTransactionRollbackException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The HTTP answers a profile save gives when it cannot complete: 503 `PROFILE_SAVE_BUSY` with `Retry-After: 1` when it
 * kept colliding or waited too long for a lock, 503 `PROVIDER_UNAVAILABLE` when Modrinth cannot answer, and never a
 * database or provider detail in the body.
 *
 * This class's application alone waits at most 2 seconds for a row lock (a session variable on its JDBC URL), so a
 * real lock wait timeout can be provoked quickly; production settings are not changed.
 */
class ProfileErrorContractIntegrationTest : ProfileApiHarness() {
    override val jdbcParameters = "?sessionVariables=innodb_lock_wait_timeout=2"

    /** When every attempt deadlocks the save answers 503 with Retry-After and a stable code, and stores nothing. */
    @Test
    fun exhaustedRetriesAnswerBusy() {
        fault.set { throw deadlock() }
        val id = UUID.randomUUID().toString()

        val busy = put(alice, profile(id, "busy", listOf(artifact("busy"))))

        assertBusy(busy)
        assertEquals(3, auditCalls.get())
        assertNothingCommitted(id)
        assertEquals(1, lookups("busy"))
    }

    /** A lock wait timeout reported by the driver is not replayed: one attempt, then busy. */
    @Test
    fun aReportedLockWaitTimeoutIsNotRetried() {
        fault.set { throw CannotAcquireLockException("could not execute statement", SQLException("Lock wait timeout exceeded", "HY000", 1205)) }
        val id = UUID.randomUUID().toString()

        val busy = put(alice, profile(id, "timeout", listOf(artifact("timeout"))))

        assertBusy(busy)
        assertEquals(1, auditCalls.get())
        assertNothingCommitted(id)
    }

    /**
     * A real MariaDB lock wait timeout: another connection holds the profile row, the replacement's locking read gives
     * up after the 2-second limit, and the save answers busy at once, without a replay and without changing the row.
     */
    @Test
    fun aRealLockWaitTimeoutAnswersBusyWithoutReplay() {
        val id = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "held", emptyList())).status)
        DriverManager.getConnection(database.jdbcUrl, database.username, database.password).use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.executeQuery("SELECT id FROM personal_profiles WHERE id = '$id' FOR UPDATE").close() }
            lateinit var busy: Answer
            val started = System.nanoTime()
            val replayed = replays { busy = put(alice, profile(id, "blocked", emptyList())) }
            val waited = (System.nanoTime() - started) / 1_000_000
            holder.rollback()

            assertBusy(busy)
            assertEquals(emptyList(), replayed, "a lock wait timeout was replayed")
            assertTrue(waited in 1_500..15_000, "answered after $waited ms")
        }
        assertEquals(1, auditCalls.get(), "only the first save reached its audit event")
        assertStored(id, alice, emptyList(), name = "held")
    }

    /** A Modrinth outage is a typed 503 that stores nothing; once Modrinth answers again the same lookup succeeds. */
    @Test
    fun aModrinthOutageIsATypedServiceUnavailable() {
        val id = UUID.randomUUID().toString()
        val artifacts = listOf(artifact("flaky-provider"))
        providerDown.set(true)

        val outage = put(alice, profile(id, "down", artifacts))

        assertEquals(503, outage.status, outage.body)
        assertEquals("PROVIDER_UNAVAILABLE", failure(outage).code)
        assertNull(outage.retryAfter)
        assertNoInternals(outage)
        assertNothingCommitted(id)

        providerDown.set(false)
        val recovered = put(alice, profile(id, "down", artifacts))
        assertEquals(200, recovered.status, recovered.body)
        assertStored(id, alice, artifacts)
    }

    /**
     * A failure at commit time whose outcome is unknown (a lost connection, even with a deadlock chained to it) is not
     * replayed: one attempt, an error, nothing committed.
     */
    @Test
    fun aCommitWithAnUnknownOutcomeIsNotReplayed() {
        fault.set {
            failBeforeCommit(
                DataAccessResourceFailureException(
                    "commit failed",
                    SQLNonTransientConnectionException("Connection reset", "08S01").apply {
                        nextException = SQLTransactionRollbackException("Deadlock found when trying to get lock", "40001", 1213)
                    }
                )
            )
        }
        val id = UUID.randomUUID().toString()

        val failed = put(alice, profile(id, "ambiguous", emptyList()))

        assertEquals(500, failed.status, failed.body)
        assertEquals(1, auditCalls.get(), "an ambiguous commit was replayed")
        assertNoInternals(failed)
        assertNothingCommitted(id)
    }

    /** A deadlock reported at commit time is replayed, and the save is stored and audited once. */
    @Test
    fun aDeadlockAtCommitIsReplayed() {
        fault.set { call -> if (call == 1) failBeforeCommit(deadlock()) }
        val id = UUID.randomUUID().toString()

        val saved = put(alice, profile(id, "commit", emptyList()))

        assertEquals(200, saved.status, saved.body)
        assertEquals(2, auditCalls.get())
        assertStored(id, alice, emptyList())
        assertAuditedOnce(listOf(saved))
    }

    /** No refusal or error a save answers carries SQL, driver, provider or exception details. */
    @Test
    fun noAnswerLeaksInternals() {
        val id = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "mine", emptyList())).status)
        val answers = mutableListOf(put(bob, profile(id, "theirs", emptyList())), put(alice, profile(id, "x", emptyList()), path = "1-1-4000-8000-1"))
        fault.set { throw deadlock() }
        answers += put(alice, profile(UUID.randomUUID().toString(), "busy", emptyList()))
        fault.set { error("injected failure with SELECT * FROM personal_profiles") }
        answers += put(alice, profile(UUID.randomUUID().toString(), "error", emptyList()))
        fault.set(null)
        providerDown.set(true)
        answers += put(alice, profile(UUID.randomUUID().toString(), "down", listOf(artifact("leak-down"))))

        assertEquals(listOf(409, 400, 503, 500, 503), answers.map { it.status })
        answers.forEach(::assertNoInternals)
    }

    private fun assertBusy(answer: Answer) {
        assertEquals(503, answer.status, answer.body)
        assertEquals("1", answer.retryAfter)
        assertEquals("PROFILE_SAVE_BUSY", failure(answer).code)
        assertNoInternals(answer)
    }

    private fun assertNoInternals(answer: Answer) {
        listOf("sql", "jdbc", "mariadb", "deadlock", "lock wait", "exception", "personal_profile", "127.0.0.1", "http://", "1213", "1205", "08s01").forEach {
            assertFalse(answer.body.contains(it, ignoreCase = true), "'$it' leaked: ${answer.body}")
        }
    }

    /** Makes the current save's transaction fail when it commits, after every write of the attempt succeeded. */
    private fun failBeforeCommit(failure: RuntimeException) =
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun beforeCommit(readOnly: Boolean): Unit = throw failure
            }
        )

    /**
     * Ownership and artifact refusals answer 409 with Spring's standard error body (status, error, path), not the
     * typed `Failure` body of `PROFILE_PROJECT_ID_COLLISION`; both shapes are what the API documents for 409.
     */
    @Test
    fun anOwnershipRefusalAnswersTheStandardErrorBody() {
        val id = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "mine", emptyList())).status)

        val refused = put(bob, profile(id, "theirs", emptyList()))

        assertEquals(409, refused.status, refused.body)
        val body = wire.parseToJsonElement(refused.body).jsonObject
        assertEquals("409", body.getValue("status").jsonPrimitive.content)
        assertTrue("code" !in body, refused.body)
        assertTrue("error" in body && "path" in body, refused.body)
    }

    /** A project id outside Modrinth's ASCII form is refused with 400 before anything is stored. */
    @Test
    fun aNonAsciiProjectIdIsRefusedByTheProviderClient() {
        val id = UUID.randomUUID().toString()

        val refused = put(alice, profile(id, "accent", listOf(artifact("café"))))

        assertEquals(400, refused.status, refused.body)
        assertNothingCommitted(id)
    }

    /** A CurseForge project is refused by the local rules (409) before the Modrinth id validator could answer 400. */
    @Test
    fun aCurseForgeProjectIsRefusedBeforeTheProviderClient() {
        val id = UUID.randomUUID().toString()

        val refused = put(alice, profile(id, "curseforge", listOf(artifact("curseforge:7"))))

        assertEquals(409, refused.status, refused.body)
        assertNothingCommitted(id)
    }

    /** The path may spell the profile id in upper case, but the id in the body must be the lower-case form. */
    @Test
    fun anUpperCaseBodyIdIsRefused() {
        val id = UUID.randomUUID().toString()

        val refused = put(alice, profile(id.uppercase(), "upper", emptyList()), path = id.uppercase())
        val saved = put(alice, profile(id, "lower", emptyList()), path = id.uppercase())

        assertEquals(400, refused.status, refused.body)
        assertEquals(200, saved.status, saved.body)
        assertStored(id, alice, emptyList(), name = "lower")
    }
}
