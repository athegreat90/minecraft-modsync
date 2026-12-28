package de.alexandermora.modsync.server

import com.zaxxer.hikari.HikariDataSource
import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.PersonalProfile
import de.alexandermora.modsync.server.profile.ProfileService
import org.apache.logging.log4j.Level
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Saves personal profiles concurrently through the HTTP API and checks every row the saves leave behind: no lock or
 * connection held while Modrinth answers, no deadlock answered as an error, ownership kept, and one audit event per
 * stored save.
 *
 * The load measurement is [ProfileLoadBenchmark] (see `docs/performance/profile-save-concurrency.md`).
 */
class ProfileConcurrencyIntegrationTest : ProfileApiHarness() {
    /**
     * A save waiting for Modrinth holds no lock: another new profile is stored at once, and both saves succeed once
     * Modrinth answers. On an empty table every absent id shares one gap, so a gap lock taken before the provider call
     * would block the second save and then deadlock with it.
     */
    @Test
    fun aNewProfileWaitingForModrinthBlocksNoOtherSave() {
        val waiting = profile(UUID.randomUUID().toString(), "held", listOf(artifact("held-new")))
        val other = profile(UUID.randomUUID().toString(), "other", emptyList())
        val held = async(alice, waiting)
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the held save never reached Modrinth")

        val locks = lockingTransactions()
        val second = async(bob, other)
        val prompt = runCatching { second.get(5, TimeUnit.SECONDS) }
        release.countDown()
        val first = held.get(90, TimeUnit.SECONDS)
        val last = prompt.getOrNull() ?: second.get(90, TimeUnit.SECONDS)

        val outcome = "locks held during the provider call=$locks, second save prompt=${prompt.isSuccess}, statuses=${first.status}/${last.status}"
        assertEquals(0, locks, outcome)
        assertTrue(prompt.isSuccess, outcome)
        assertEquals(200, first.status, "$outcome ${first.body}")
        assertEquals(200, last.status, "$outcome ${last.body}")
        assertStored(waiting.id, alice, waiting.artifacts)
        assertStored(other.id, bob, emptyList())
        assertAuditedOnce(listOf(first, last))
    }

    /** Replacing an existing profile while Modrinth is slow does not stop another replacement of the same profile. */
    @Test
    fun anExistingProfileWaitingForModrinthBlocksNoOtherSave() {
        val id = UUID.randomUUID().toString()
        val start = put(alice, profile(id, "start", emptyList()))
        val slow = listOf(artifact("held-existing"))
        val held = async(alice, profile(id, "held", slow))
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the held save never reached Modrinth")

        val locks = lockingTransactions()
        val second = async(alice, profile(id, "quick", listOf(artifact("quick"))))
        val prompt = runCatching { second.get(5, TimeUnit.SECONDS) }
        release.countDown()
        val first = held.get(90, TimeUnit.SECONDS)
        val last = prompt.getOrNull() ?: second.get(90, TimeUnit.SECONDS)

        val outcome = "locks held during the provider call=$locks, second save prompt=${prompt.isSuccess}, statuses=${first.status}/${last.status}"
        assertEquals(0, locks, outcome)
        assertTrue(prompt.isSuccess, outcome)
        assertEquals(200, first.status, "$outcome ${first.body}")
        assertEquals(200, last.status, "$outcome ${last.body}")
        assertStored(id, alice, slow, name = "held")
        assertAuditedOnce(listOf(start, first, last))
    }

    /**
     * Saves blocked on Modrinth hold no database connection, even when there are as many of them as the pool has
     * connections: the pool stays idle and other requests are served at once.
     */
    @Test
    fun savesWaitingForModrinthHoldNoConnection() {
        val hikari = context.getBean(DataSource::class.java).unwrap(HikariDataSource::class.java)
        val slots = hikari.maximumPoolSize
        // The Modrinth client sends at most 4 requests at once; the rest wait in the client, also without a connection.
        entered = CountDownLatch(minOf(slots, 4))
        val held = (0 until slots).map { async(alice, profile(UUID.randomUUID().toString(), "held $it", listOf(artifact("held-pool-$it")))) }
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the held saves never reached Modrinth")

        Thread.sleep(200)
        val active = hikari.hikariPoolMXBean.activeConnections
        val started = System.nanoTime()
        val listed = call("GET", "/api/v1/personal", bob.token)
        val other = put(bob, profile(UUID.randomUUID().toString(), "meanwhile", emptyList()))
        val waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        release.countDown()
        val answers = held.map { it.get(90, TimeUnit.SECONDS) }

        assertEquals(0, active, "connections checked out while every save waited for Modrinth")
        assertEquals(200, listed.status)
        assertEquals(200, other.status, other.body)
        assertTrue(waited < 5000, "other requests waited $waited ms")
        assertEquals(List(slots) { 200 }, answers.map { it.status })
        assertAuditedOnce(answers + other)
    }

    /**
     * A deadlocked attempt is replayed in a fresh transaction; the save succeeds, is audited exactly once, and Modrinth
     * was asked once per artifact (counted on the client, so HTTP caching cannot hide a repeated validation).
     */
    @Test
    fun aDeadlockedAttemptIsRetriedAndAuditedOnce() {
        fault.set { call -> if (call == 1) throw deadlock() }
        val id = UUID.randomUUID().toString()
        val artifacts = listOf(artifact("retried"))

        val saved = put(alice, profile(id, "retried", artifacts))

        assertEquals(200, saved.status, saved.body)
        assertEquals(2, auditCalls.get())
        assertStored(id, alice, artifacts)
        assertAuditedOnce(listOf(saved))
        Mockito.verify(modrinth, Mockito.times(1)).project("retried")
        Mockito.verify(modrinth, Mockito.times(1)).artifacts(artifacts.map { it.sha512 })
        assertEquals(1, lookups("retried"), "the retry asked Modrinth again")
    }

    /** A profile owned by someone else is refused with 409 before Modrinth is asked, and keeps its owner. */
    @Test
    fun aKnownForeignOwnerIsRefusedWithoutAskingModrinth() {
        val id = UUID.randomUUID().toString()
        val mine = put(alice, profile(id, "mine", emptyList()))
        Mockito.clearInvocations(modrinth)

        val refused = put(bob, profile(id, "theirs", listOf(artifact("foreign"))))

        assertEquals(409, refused.status)
        Mockito.verifyNoInteractions(modrinth)
        assertEquals(0, lookups("foreign"))
        assertStored(id, alice, emptyList(), name = "mine")
        assertAuditedOnce(listOf(mine, refused))
    }

    /** Concurrent creates of distinct profiles by two players all succeed, with sequential and random ids. */
    @Test
    fun concurrentCreatesOfDistinctProfilesAllSucceed() {
        val artifacts = listOf(artifact("shared-a"), artifact("shared-b"), artifact("shared-c"))
        val answers = mutableListOf<Answer>()
        listOf(2, 5, 10, 20).forEach { writers ->
            listOf(true, false).forEach { sequential ->
                val stem = UUID.randomUUID().toString().take(8)
                val saves =
                    (0 until writers).map { n ->
                        val id = if (sequential) "$stem-0000-4000-8000-${"%012d".format(n)}" else UUID.randomUUID().toString()
                        (if (n % 2 == 0) alice else bob) to profile(id, "same name", artifacts)
                    }
                val results = concurrently(saves)
                assertEquals(List(writers) { 200 }, results.map { it.status }, results.joinToString { it.body.take(200) })
                saves.forEach { (owner, saved) -> assertStored(saved.id, owner, artifacts) }
                answers += results
            }
        }
        assertEquals(answers.size, count("SELECT COUNT(*) FROM personal_profiles"))
        assertAuditedOnce(answers)
    }

    /**
     * Two players racing to create the same profile: the first to commit owns it, every save of that player succeeds,
     * every save of the other gets 409, and ownership never moves.
     */
    @Test
    fun concurrentCreatesOfOneProfileKeepTheFirstOwner() {
        val answers = mutableListOf<Answer>()
        repeat(5) {
            val id = UUID.randomUUID().toString()
            val saves = (0 until 6).map { n -> (if (n % 2 == 0) alice else bob) to profile(id, "race $n", listOf(artifact("race-$n"))) }
            val results = concurrently(saves)

            val owner = if (sql { s -> s.executeQuery("SELECT user_id FROM personal_profiles WHERE id = '$id'").use { it.next() && it.getString(1) == alice.id } }) alice else bob
            saves.zip(results).forEach { (save, result) ->
                assertEquals(if (save.first == owner) 200 else 409, result.status, "${save.second.name}: ${result.body.take(200)}")
            }
            assertStored(id, owner, *saves.filter { it.first == owner }.map { it.second.artifacts }.toTypedArray())
            answers += results
        }
        assertAuditedOnce(answers)
    }

    /**
     * Two creates of one id that both passed the non-locking existence check: the second insert waits for the first
     * one's uncommitted row, fails with a real duplicate key once it commits, and is replayed against the committed
     * row: refused for another player, applied for the same one.
     */
    @Test
    fun aCreateThatLostTheInsertRaceIsReplayedAgainstTheWinner() {
        listOf(bob to 409, alice to 200).forEach { (second, expected) ->
            reset()
            val id = UUID.randomUUID().toString()
            fault.set { call ->
                if (call == 1) {
                    entered.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }
            }
            val first = async(alice, profile(id, "first", emptyList()))
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the first create never reached its audit event")
            lateinit var late: Answer
            val replayed =
                replays {
                    val pending = startBlockedOnProfileLock(id) { async(second, profile(id, "second", emptyList())) }
                    release.countDown()
                    late = pending.get(30, TimeUnit.SECONDS)
                }

            assertEquals(200, first.get(30, TimeUnit.SECONDS).status)
            assertEquals(expected, late.status, late.body)
            assertTrue(replayed.any { it.contains("ProfileIdTaken") }, "no duplicate-key replay was logged: $replayed")
            assertStored(id, alice, emptyList(), name = if (expected == 200) "second" else "first")
        }
    }

    /** Concurrent replacements of one profile by its owner all succeed and leave the artifacts of one whole payload. */
    @Test
    fun concurrentReplacementsOfOneProfileStayConsistent() {
        val id = UUID.randomUUID().toString()
        val start = put(alice, profile(id, "start", listOf(artifact("keep-0"))))
        val saves = (1..8).map { n -> alice to profile(id, "replace $n", (0..n % 3).map { artifact("keep-$it") }) }

        val results = concurrently(saves)

        assertEquals(List(8) { 200 }, results.map { it.status }, results.joinToString { it.body.take(200) })
        assertStored(id, alice, *saves.map { it.second.artifacts }.toTypedArray())
        assertAuditedOnce(results + start)
    }

    /**
     * Distinct existing profiles with adjacent ids are replaced at the same time, each payload adding and removing
     * artifacts on both sides of the neighbouring profiles' artifact keys (the range the artifact delete locks). Every
     * save must succeed and leave exactly its own payload; deadlocks MariaDB reports are replayed and counted.
     */
    @Test
    fun adjacentExistingProfilesReplacedTogetherStayConsistent() {
        val stem = UUID.randomUUID().toString().take(8)
        val owners = (0 until ADJACENT_PROFILES).map { if (it % 2 == 0) alice else bob }
        val ids = (0 until ADJACENT_PROFILES).map { "$stem-0000-4000-8000-${"%012d".format(it)}" }

        fun variant(
            profile: Int,
            round: Int
        ): List<Artifact> =
            when ((profile + round) % 3) {
                0 -> listOf(artifact("a", "$profile-$round"), artifact("m", "$profile-$round"), artifact("z", "$profile-$round"))
                1 -> emptyList()
                else -> listOf(artifact("m", "$profile-$round"), artifact("n", "$profile-$round"))
            }
        val answers = ids.mapIndexed { n, id -> put(owners[n], profile(id, "seed", listOf(artifact("m", "seed-$n"), artifact("n", "seed-$n")))) }.toMutableList()
        val deadlocksBefore = serverCounter("Innodb_deadlocks")
        val replayed =
            replays {
                repeat(ADJACENT_ROUNDS) { round ->
                    val saves = ids.mapIndexed { n, id -> owners[n] to profile(id, "round $round", variant(n, round)) }
                    val results = concurrently(saves)
                    assertEquals(List(ids.size) { 200 }, results.map { it.status }, "round $round: ${results.joinToString { "${it.status} ${it.body.take(120)}" }}")
                    saves.forEach { (owner, saved) -> assertStored(saved.id, owner, saved.artifacts, name = saved.name) }
                    answers += results
                }
            }
        val deadlocks = serverCounter("Innodb_deadlocks") - deadlocksBefore
        println("adjacent replacements: ${ADJACENT_ROUNDS * ADJACENT_PROFILES} saves, InnoDB deadlocks observed=$deadlocks, replays=${replayed.size}")
        assertAuditedOnce(answers)
    }

    /**
     * A replacement holding its locks does not block the replacement of the profile whose artifact keys sort right
     * after its own: its artifact rows are deleted by full primary key, so it never locks the gap before the
     * neighbour's first row. Deleting them by profile id locked that gap under REPEATABLE READ, so the neighbour's
     * insert waited, and adjacent replacements crossing that way deadlocked.
     */
    @Test
    fun aHeldReplacementDoesNotBlockItsNeighbour() {
        val stem = UUID.randomUUID().toString().take(8)
        val first = "$stem-0000-4000-8000-000000000001"
        val second = "$stem-0000-4000-8000-000000000002"
        val seed = listOf(artifact("m"), artifact("n"))
        listOf(first, second).forEach { assertEquals(200, put(alice, profile(it, "seed", seed)).status) }
        fault.set { call ->
            if (call == 3) {
                entered.countDown()
                release.await(30, TimeUnit.SECONDS)
            }
        }
        val held = async(alice, profile(first, "held", seed))
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the first replacement never reached its audit event")

        // Its new first key sorts before the neighbour boundary, so it is inserted into the gap a range delete would lock.
        val replacement = listOf(artifact("a"), artifact("m"))
        val neighbour = runCatching { async(alice, profile(second, "neighbour", replacement)).get(5, TimeUnit.SECONDS) }
        release.countDown()

        assertTrue(neighbour.isSuccess, "the neighbour's replacement waited for the held replacement's locks")
        assertEquals(200, neighbour.getOrThrow().status, neighbour.getOrThrow().body)
        assertEquals(200, held.get(30, TimeUnit.SECONDS).status)
        assertStored(first, alice, seed, name = "held")
        assertStored(second, alice, replacement, name = "neighbour")
    }

    /** The save runs its own short transactions and refuses to join one a caller has open. */
    @Test
    fun saveRefusesToJoinACallerTransaction() {
        val service = context.getBean(ProfileService::class.java)
        val transactions = TransactionTemplate(context.getBean(PlatformTransactionManager::class.java))
        val id = UUID.randomUUID().toString()

        transactions.executeWithoutResult {
            assertFailsWith<IllegalStateException> { service.save(alice.id, id, PersonalProfile(id, "nested", emptyList())) }
        }
        assertNothingCommitted(id)
    }

    /**
     * A replacement that waited for another one's row lock still writes every artifact row it lists, including rows
     * equal to ones the other replacement deleted: the rows are inserted, never merged against the transaction's
     * snapshot, which was taken before the lock was granted.
     */
    @Test
    fun aReplacementThatWaitedForTheLockWritesAllItsArtifacts() {
        val id = UUID.randomUUID().toString()
        val both = listOf(artifact("wait-a"), artifact("wait-b"))
        assertEquals(200, put(alice, profile(id, "both", both)).status)
        fault.set { call ->
            if (call == 2) {
                entered.countDown()
                release.await(30, TimeUnit.SECONDS)
            }
        }

        val messages =
            logged(PROFILE_LOGGER, Level.INFO) {
                val first = async(alice, profile(id, "one", both.take(1)))
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the first replacement never reached its audit event")
                val second = startBlockedOnProfileLock(id) { async(alice, profile(id, "both again", both)) }
                release.countDown()

                assertEquals(200, first.get(30, TimeUnit.SECONDS).status)
                assertEquals(200, second.get(30, TimeUnit.SECONDS).status)
            }
        assertStored(id, alice, both, name = "both again")
        // The second save's snapshot predates the first one's commit, so it still counts the row the first one deleted.
        assertEquals(1, messages.count { STALE in it }, messages.joinToString("\n"))
        assertTrue(messages.none { DRIFT in it || EXTRA in it }, messages.joinToString("\n"))
    }

    /**
     * A profile with an artifact row its payload does not list, replaced by two saves one after the other under the
     * row lock, ends with exactly the last save's rows: the first save removes the extra row and the second, whose
     * snapshot is older, still replaces everything.
     */
    @Test
    fun concurrentReplacementsOfADriftedProfileEndExact() {
        val id = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "drifted", listOf(artifact("drift-held-a")))).status)
        sql { it.executeUpdate("INSERT INTO personal_profile_mods (profile_id, project_id, payload) VALUES ('$id', 'drift-held-stale', '{}')") }
        fault.set { call ->
            if (call == 2) {
                entered.countDown()
                release.await(30, TimeUnit.SECONDS)
            }
        }
        val last = listOf(artifact("drift-held-c"), artifact("drift-held-d"), artifact("drift-held-e"))

        val messages =
            logged(PROFILE_LOGGER, Level.INFO) {
                val first = async(alice, profile(id, "first", listOf(artifact("drift-held-a"), artifact("drift-held-b"))))
                // The audit event comes after the row lock, so the first replacement now holds the profile row lock.
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the first replacement never reached its audit event")
                val second = startBlockedOnProfileLock(id) { async(alice, profile(id, "last", last)) }
                release.countDown()

                assertEquals(200, first.get(30, TimeUnit.SECONDS).status)
                assertEquals(200, second.get(30, TimeUnit.SECONDS).status)
            }
        assertStored(id, alice, last, name = "last")
        assertEquals(1, messages.count { EXTRA in it }, messages.joinToString("\n"))
        assertEquals(3, savedAudits())
    }

    /**
     * The lock-wait probe accepts only a save blocked on the named profile's row lock: while a replacement of one
     * profile waits for that profile's lock, a probe for another profile, whose row nobody holds, finds nothing.
     */
    @Test
    fun theLockWaitProbeIgnoresAWaitOnAnotherProfile() {
        val id = UUID.randomUUID().toString()
        val other = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "start", emptyList())).status)
        assertEquals(200, put(alice, profile(other, "other", emptyList())).status)
        fault.set { call ->
            if (call == 3) {
                entered.countDown()
                release.await(30, TimeUnit.SECONDS)
            }
        }

        val held = async(alice, profile(id, "held", emptyList()))
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the held replacement never reached its audit event")
        val waiting = startBlockedOnProfileLock(id) { async(alice, profile(id, "waiting", emptyList())) }
        try {
            val unrelated = assertFailsWith<IllegalStateException> { awaitLockWait(other, Duration.ofSeconds(1)) }
            assertTrue(unrelated.message.orEmpty().contains(other), unrelated.message)
            assertFalse(waiting.isDone, "the waiting replacement finished while the row lock was held")
        } finally {
            release.countDown()
        }

        assertEquals(200, held.get(30, TimeUnit.SECONDS).status)
        assertEquals(200, waiting.get(30, TimeUnit.SECONDS).status)
        assertStored(id, alice, emptyList(), name = "waiting")
        assertStored(other, alice, emptyList(), name = "other")
    }

    /** Replacements with different numbers of artifacts, released together, leave exactly one of them stored. */
    @Test
    fun concurrentReplacementsOfDifferentSizesLeaveOneExactly() {
        val id = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "start", List(3) { artifact("size-start-$it") })).status)
        val five = List(5) { artifact("size-five-$it") }
        val one = listOf(artifact("size-one"))

        val answers = concurrently(listOf(alice to profile(id, "five", five), alice to profile(id, "one", one)))

        assertEquals(listOf(200, 200), answers.map { it.status }, answers.joinToString { it.body })
        assertStored(id, alice, five, one)
        assertEquals(3, savedAudits())
    }

    /**
     * The statements Hibernate actually sends: a new profile is one plain INSERT with no locking read and no artifact
     * delete; an existing one is locked, updated and has its artifacts replaced.
     */
    @Test
    fun theWriteStatementsMatchTheProfileState() {
        val id = UUID.randomUUID().toString()
        val latest = listOf(artifact("sql-b"))

        val created = statements { assertEquals(200, put(alice, profile(id, "fresh", listOf(artifact("sql-a")))).status) }
        val replaced = statements { assertEquals(200, put(alice, profile(id, "again", latest)).status) }

        val profileInsert = Regex("insert into personal_profiles\\b")
        assertEquals(1, created.count { profileInsert.containsMatchIn(it) }, created.joinToString("\n"))
        assertTrue(created.none { it.contains("for update") || it.startsWith("delete") || it.startsWith("update") }, created.joinToString("\n"))
        assertTrue(created.any { it.startsWith("insert into personal_profile_mods") }, created.joinToString("\n"))
        assertTrue(replaced.any { it.contains("from personal_profiles") && it.contains("for update") }, replaced.joinToString("\n"))
        assertTrue(replaced.any { it.startsWith("update personal_profiles") }, replaced.joinToString("\n"))
        assertTrue(replaced.any { it.startsWith("delete") && it.contains("from personal_profile_mods") }, replaced.joinToString("\n"))
        assertTrue(replaced.none { profileInsert.containsMatchIn(it) }, replaced.joinToString("\n"))
        assertStored(id, alice, latest)
    }

    /** Hibernate deletes artifact rows with the multi-table form, which MariaDB counts as `Com_delete_multi`, not `Com_delete`. */
    @Test
    fun artifactDeletesAreCountedAsMultiTableDeletes() {
        val id = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "before", listOf(artifact("multi-a"), artifact("multi-b")))).status)
        val before = serverCounter("Com_delete_multi")

        assertEquals(200, put(alice, profile(id, "after", listOf(artifact("multi-c")))).status)

        assertTrue(serverCounter("Com_delete_multi") - before >= 1, "the artifact delete was not counted as Com_delete_multi")
    }

    /** SQL statements Hibernate sent for personal profiles while [block] ran, lower-cased on one line each. */
    private fun statements(block: () -> Unit): List<String> =
        logged("org.hibernate.SQL", Level.DEBUG, block)
            .map {
                it
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .lowercase()
            }.filter { it.contains("personal_profile") }

    private companion object {
        const val ADJACENT_PROFILES = 10
        const val ADJACENT_ROUNDS = 10
        const val PROFILE_LOGGER = "de.alexandermora.modsync.server.profile"
        const val STALE = "stale snapshot"
        const val DRIFT = "did not match the stored payload"
        const val EXTRA = "its payload did not list"
    }
}
