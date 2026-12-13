package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.PublicationPolicy
import de.alexandermora.modsync.server.publication.ReviewState
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the publication persistence reads back: policies, the newest attempt of each server and the history. */
class PublicationPersistenceTest : PublicationFixture() {
    private fun server(policy: PublicationPolicy) = serverWithSnapshot(policy).first

    @Test fun policiesAreReadPerServerAndAbsentForAnUnknownOne() {
        val manual = server(PublicationPolicy.MANUAL)
        val automatic = server(PublicationPolicy.entries.first { it != PublicationPolicy.MANUAL })

        assertEquals(PublicationPolicy.MANUAL, persistence.policy(manual))
        assertEquals(PublicationPolicy.entries.first { it != PublicationPolicy.MANUAL }, persistence.policy(automatic))
        assertNull(persistence.policy(UUID.randomUUID().toString()))
        assertEquals(PublicationPolicy.MANUAL, persistence.policies()[manual])
        assertEquals(persistence.policy(automatic), persistence.policies()[automatic])
    }

    @Test fun theNewestAttemptDecidesTheOutcomeTheOpenFilesAndTheServerList() {
        val (first, olderScan) = serverWithSnapshot(PublicationPolicy.MANUAL)
        val (second, onlyScan) = serverWithSnapshot(PublicationPolicy.MANUAL)
        val newerScan = UUID.randomUUID().toString()
        persistence.record(first, olderScan, PublicationPolicy.MANUAL, "PUBLISHED", 4, "done", "system")
        persistence.record(first, newerScan, PublicationPolicy.MANUAL, "REVIEW_REQUIRED", null, "open", "system", "shadow note", mapOf("a.jar" to ReviewState.NEEDS_REVIEW))
        persistence.record(second, onlyScan, PublicationPolicy.MANUAL, "REVIEW_REQUIRED", null, "open", "system")

        assertEquals("REVIEW_REQUIRED", persistence.newestOutcome(first))
        assertNull(persistence.newestOutcome(UUID.randomUUID().toString()))
        val review = persistence.serversWithNewest("REVIEW_REQUIRED")
        assertTrue(first in review && second in review)
        assertFalse(first in persistence.serversWithNewest("PUBLISHED"), "an older PUBLISHED attempt must not count")

        assertEquals(mapOf("a.jar" to ReviewState.NEEDS_REVIEW), persistence.unresolved(first, newerScan))
        assertNull(persistence.unresolved(first, olderScan), "the newest attempt concerns another snapshot")
        assertEquals(emptyMap(), persistence.unresolved(second, onlyScan))
        assertNull(persistence.unresolved(UUID.randomUUID().toString(), onlyScan))

        assertEquals(listOf("REVIEW_REQUIRED", "PUBLISHED"), persistence.history(first, 10).map { it.outcome })
        assertEquals("open. Shadow: shadow note", persistence.history(first, 1).single().detail)
        assertEquals(4L, persistence.history(first, 10).last().revision)
    }
}
