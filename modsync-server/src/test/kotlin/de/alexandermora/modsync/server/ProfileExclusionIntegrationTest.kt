package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The administrator's user-created mods never leave the server through a personal profile: checked before Modrinth
 * is contacted, again right before each batch of hashes is sent (the bodies the fake Modrinth received are inspected),
 * and once more before the profile is written. A refused save commits nothing.
 */
class ProfileExclusionIntegrationTest : ProfileApiHarness() {
    /** A hash already registered as user-created is refused before anything is sent to Modrinth. */
    @Test
    fun anAlreadyRegisteredHashNeverReachesModrinth() {
        val id = UUID.randomUUID().toString()
        val own = artifact("own-known")
        registerUserCreated(own.sha512)

        val refused = put(alice, profile(id, "own", listOf(artifact("public-known"), own)))

        assertRefusedAsUserCreated(refused, id)
        Mockito.verifyNoInteractions(modrinth)
        assertEquals(0, lookups("public-known") + lookups("own-known"))
        assertEquals(emptyList(), identifyBodies.toList())
    }

    /** A file registered while an earlier project lookup is blocked is refused before its hash is sent. */
    @Test
    fun aRegistrationDuringABlockedProjectLookupKeepsTheHashLocal() {
        val id = UUID.randomUUID().toString()
        val own = artifact("own-late")

        val pending = async(alice, profile(id, "late", listOf(artifact("held-late"), own)))
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the save never reached Modrinth")
        registerUserCreated(own.sha512)
        release.countDown()
        val refused = pending.get(60, TimeUnit.SECONDS)

        assertRefusedAsUserCreated(refused, id)
        assertFalse(own.sha512 in identifiedHashes(), "the user-created hash was sent to Modrinth")
    }

    /** Enabling a disabled registration while a project lookup is blocked works the same way. */
    @Test
    fun enablingARegistrationDuringABlockedProjectLookupKeepsTheHashLocal() {
        val id = UUID.randomUUID().toString()
        val own = artifact("own-enabled")
        val registration = registerUserCreated(own.sha512, enabled = false)

        val pending = async(alice, profile(id, "enabled", listOf(artifact("held-enabled"), own)))
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the save never reached Modrinth")
        enableUserCreated(registration)
        release.countDown()
        val refused = pending.get(60, TimeUnit.SECONDS)

        assertRefusedAsUserCreated(refused, id)
        assertFalse(own.sha512 in identifiedHashes(), "the user-created hash was sent to Modrinth")
    }

    /**
     * A file registered while the first batch of hashes is being identified is refused before the second batch,
     * which holds it, is sent.
     */
    @Test
    fun aRegistrationBetweenTwoBatchesKeepsTheSecondBatchLocal() {
        val id = UUID.randomUUID().toString()
        val artifacts = (0 until 101).map { artifact("batch-$it") }
        val own = artifacts.last()
        identifyHook.set { request -> if (request == 1) registerUserCreated(own.sha512) }

        val refused = put(alice, profile(id, "batches", artifacts))

        assertRefusedAsUserCreated(refused, id)
        assertEquals(1, identifyBodies.size, "the second batch was sent")
        assertEquals(artifacts.take(100).map { it.sha512 }.toSet(), identifiedHashes())
    }

    /** Hashes go to Modrinth in batches of at most 100: 100 artifacts in one request, 101 and 200 in two. */
    @Test
    fun hashesAreIdentifiedInBatchesOfAtMostOneHundred() {
        listOf(100 to listOf(100), 101 to listOf(100, 1), 200 to listOf(100, 100)).forEach { (size, batches) ->
            reset()
            val id = UUID.randomUUID().toString()
            val artifacts = (0 until size).map { artifact("size-$size-$it") }

            val saved = put(alice, profile(id, "size $size", artifacts))

            assertEquals(200, saved.status, saved.body)
            assertEquals(batches, identifyBodies.map { body -> artifacts.count { body.contains(it.sha512) } }, "batches of $size artifacts")
            assertEquals(artifacts.map { it.sha512 }.toSet(), identifiedHashes())
            assertStored(id, alice, artifacts)
        }
    }

    /** A hash listed twice is identified once and stored twice in the payload, as before. */
    @Test
    fun aDuplicateHashIsIdentifiedOnce() {
        val id = UUID.randomUUID().toString()
        val twice = artifact("twice")

        val saved = put(alice, profile(id, "twice", listOf(twice, twice)))

        assertEquals(200, saved.status, saved.body)
        assertEquals(listOf(1), identifyBodies.map { body -> Regex(twice.sha512).findAll(body).count() })
        assertStored(id, alice, listOf(twice, twice))
    }

    /** A file Modrinth does not know is refused as before (not stored, nothing committed). */
    @Test
    fun aHashMissingFromTheProviderAnswerIsRefused() {
        val id = UUID.randomUUID().toString()
        val unknown = Artifact("known-project", "v-known-project", "unknown.jar", sha512("unknown-file"), 1, null, setOf("1.21.1"), setOf("neoforge"), Classification.CLIENT_ONLY)

        val refused = put(alice, profile(id, "unknown", listOf(artifact("known-other"), unknown)))

        assertEquals(500, refused.status, refused.body)
        assertTrue(unknown.sha512 in identifiedHashes())
        assertNothingCommitted(id)
    }

    /** A file Modrinth attributes to another project than requested is refused with 409. */
    @Test
    fun aProjectMismatchIsRefused() {
        val id = UUID.randomUUID().toString()
        val claimed = artifact("real-owner").copy(projectId = "claimed-project")

        val refused = put(alice, profile(id, "mismatch", listOf(claimed)))

        assertEquals(409, refused.status, refused.body)
        assertTrue(claimed.sha512 in identifiedHashes(), "the mismatch is only known from Modrinth's answer")
        assertNothingCommitted(id)
    }

    /** Asserts a 409 refusal of a user-created file that committed nothing. */
    private fun assertRefusedAsUserCreated(
        answer: Answer,
        id: String
    ) {
        assertEquals(409, answer.status, answer.body)
        assertNothingCommitted(id)
        assertEquals(0, savedAudits())
    }

    /**
     * A file registered while the last batch holding it is already being identified cannot be kept from Modrinth,
     * but the write transaction refuses it: nothing is stored.
     */
    @Test
    fun aRegistrationDuringTheLastBatchIsRefusedAtTheWrite() {
        val id = UUID.randomUUID().toString()
        val artifacts = (0 until 101).map { artifact("last-$it") }
        val own = artifacts.last()
        identifyHook.set { request -> if (request == 2) registerUserCreated(own.sha512) }

        val refused = put(alice, profile(id, "last batch", artifacts))

        assertRefusedAsUserCreated(refused, id)
        assertEquals(2, identifyBodies.size)
        assertTrue(own.sha512 in identifiedHashes(), "the hash was already on its way when it was registered")
    }

    /** A file registered after a write attempt failed with a deadlock is refused by the replay: nothing is stored. */
    @Test
    fun aRegistrationBeforeAReplayIsRefusedByTheReplay() {
        val id = UUID.randomUUID().toString()
        val own = artifact("before-replay")
        fault.set { call ->
            if (call == 1) {
                registerUserCreated(own.sha512)
                throw deadlock()
            }
        }

        val refused = put(alice, profile(id, "replayed", listOf(own)))

        assertRefusedAsUserCreated(refused, id)
    }

    /**
     * Documented limit: a registration committed while a replacement waits for its profile's row lock is not seen by
     * that attempt, whose snapshot predates the registration; the replacement is stored.
     */
    @Test
    fun aRegistrationDuringTheRowLockWaitIsNotSeenByThatAttempt() {
        val id = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "first", emptyList())).status)
        val own = artifact("lock-wait")
        fault.set { call ->
            if (call == 2) {
                entered.countDown()
                release.await(30, TimeUnit.SECONDS)
            }
        }

        val held = async(alice, profile(id, "held", emptyList()))
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the first replacement never reached its audit event")
        val waiting = startBlockedOnProfileLock(id) { async(alice, profile(id, "waiting", listOf(own))) }
        registerUserCreated(own.sha512)
        release.countDown()

        assertEquals(200, held.get(30, TimeUnit.SECONDS).status)
        assertEquals(200, waiting.get(30, TimeUnit.SECONDS).status, "the attempt's snapshot predates the registration")
        assertStored(id, alice, listOf(own), name = "waiting")
    }
}
