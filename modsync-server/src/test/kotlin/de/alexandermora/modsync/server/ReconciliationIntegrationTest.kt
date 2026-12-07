package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.PublicationPolicy
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Verifies that reviews settle by themselves once an administrator or the clients supply what was missing. */
class ReconciliationIntegrationTest : PublicationFixture() {
    private fun approve(server: String, hash: String, classification: Classification = Classification.CLIENT_REQUIRED) {
        db.update("INSERT INTO classification_overrides (server_id, sha512, classification, reason, source) VALUES (?,?,?,?,'ADMIN')", server, hash, classification.name, "mine")
    }

    private fun newest(server: String) = persistence.history(server, 1).firstOrNull()?.outcome

    /** Waits for the publication thread to record [outcome] as the newest attempt of [server]. */
    private fun awaitOutcome(server: String, outcome: String) {
        val deadline = System.currentTimeMillis() + 15_000
        while (newest(server) != outcome && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals(outcome, newest(server))
    }

    private fun twoFilesOfOneProject(policy: PublicationPolicy = PublicationPolicy.TRUSTED_AUTO): Pair<String, String> {
        artifact("p", hashA)
        artifact("p", hashB)
        return serverWithSnapshot(policy, ModEntry("p-1.jar", hashA, 1), ModEntry("p-2.jar", hashB, 1))
    }

    /** An administrator's approval of one file settles the other files of its project in the same pass. */
    @Test fun anApprovalDecidesTheOtherFilesOfItsProjectAtOnce() {
        val (server, scan) = twoFilesOfOneProject()
        approve(server, hashA, Classification.CLIENT_OPTIONAL)
        val manifests = FakeManifests()

        assertEquals("PUBLISHED", evaluate(service(manifests), scan))

        assertEquals(
            setOf(Classification.CLIENT_OPTIONAL),
            manifests.published
                .single()
                .artifacts
                .map { it.classification }
                .toSet()
        )
        assertEquals("ADMIN", db.queryForObject("SELECT origin FROM project_classification WHERE server_id = ? AND project_id = 'p'", String::class.java, server))
        assertEquals("AUTO", inventory.overridesFor(server).getValue(hashB).source)
    }

    /** A waiting review is evaluated again on request, and a burst of requests is merged. */
    @Test fun requestedReevaluationSettlesAWaitingReview() {
        val (server, scan) = twoFilesOfOneProject()
        val service = service(FakeManifests())
        assertEquals("REVIEW_REQUIRED", evaluate(service, scan))

        approve(server, hashA)
        service.requestReevaluation(server)
        service.requestReevaluation(server)
        service.requestReevaluation(server)

        awaitOutcome(server, "PUBLISHED")
        Thread.sleep(300)
        assertEquals(1, persistence.history(server, 10).count { it.outcome == "PUBLISHED" })
    }

    /** At startup every server whose newest attempt waits for review is evaluated again; maintenance holds it back. */
    @Test fun startupReconcilesServersAwaitingReview() {
        val (server, scan) = twoFilesOfOneProject()
        assertEquals("REVIEW_REQUIRED", evaluate(service(FakeManifests()), scan))
        approve(server, hashA)

        service(FakeManifests(), maintenance = true).reconcileAtStartup()
        Thread.sleep(500)
        assertEquals("REVIEW_REQUIRED", newest(server))

        service(FakeManifests()).reconcileAtStartup()
        awaitOutcome(server, "PUBLISHED")
    }

    /** New client evidence re-evaluates only a TRUSTED_AUTO server that is waiting for review, not one that already published. */
    @Test fun clientEvidenceReevaluatesOnlyAServerAwaitingReview() {
        artifact("p", hashA)
        artifact("q", hashB)
        val (waiting, waitingScan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashA, 1))
        val (done, doneScan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("q.jar", hashB, 1))
        approve(done, hashB)
        val service = service(FakeManifests())
        assertEquals("REVIEW_REQUIRED", evaluate(service, waitingScan))
        assertEquals("PUBLISHED", evaluate(service, doneScan))
        observedByClients += hashA

        // The publication thread runs requests in order, so once the waiting server is settled the other one was not queued.
        service.onClientEvidenceChanged(done)
        service.onClientEvidenceChanged(waiting)
        awaitOutcome(waiting, "PUBLISHED")

        assertEquals(1, persistence.history(done, 10).size)
    }

    /** An evaluation records which files it left open and why, for the snapshot it judged only. */
    @Test fun anEvaluationRecordsWhichFilesItLeftOpen() {
        val (server, scan) = twoFilesOfOneProject()
        assertEquals(null, persistence.unresolved(server, scan))

        assertEquals("REVIEW_REQUIRED", evaluate(service(FakeManifests()), scan))
        assertEquals(mapOf("p-1.jar" to "NEEDS_REVIEW", "p-2.jar" to "NEEDS_REVIEW"), persistence.unresolved(server, scan))
        assertEquals(null, persistence.unresolved(server, "another-snapshot"))

        approve(server, hashA)
        assertEquals("PUBLISHED", evaluate(service(FakeManifests()), scan))
        assertEquals(emptyMap(), persistence.unresolved(server, scan))
    }

    /** A file Modrinth could not be asked about is pending, not waiting for a person. */
    @Test fun aProviderOutageLeavesTheFilePending() {
        val (server, scan) = twoFilesOfOneProject()
        outage = true
        known.clear()

        assertEquals("TEMPORARILY_UNAVAILABLE", evaluate(service(FakeManifests()), scan))

        assertEquals(mapOf("p-1.jar" to "PENDING_PROVIDER", "p-2.jar" to "PENDING_PROVIDER"), persistence.unresolved(server, scan))
    }
}
