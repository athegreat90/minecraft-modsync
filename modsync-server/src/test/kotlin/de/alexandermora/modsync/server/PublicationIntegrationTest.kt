package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.ProviderEnvironment
import de.alexandermora.modsync.domain.PublicationPolicy
import de.alexandermora.modsync.domain.SideSupport
import de.alexandermora.modsync.protocol.FOREGROUND_BUDGET_MILLIS
import de.alexandermora.modsync.protocol.OverrideRequest
import de.alexandermora.modsync.protocol.ProviderBudget
import de.alexandermora.modsync.protocol.ProviderHttpError
import de.alexandermora.modsync.protocol.ProviderServerError
import de.alexandermora.modsync.protocol.ProviderUnavailable
import de.alexandermora.modsync.server.inventory.ClassificationOverride
import de.alexandermora.modsync.server.knowledge.ProjectOrigin
import de.alexandermora.modsync.server.knowledge.RememberedProject
import de.alexandermora.modsync.server.publication.AutoPublicationService
import de.alexandermora.modsync.server.publication.EnvironmentLookup
import de.alexandermora.modsync.server.publication.EnvironmentResolution
import de.alexandermora.modsync.server.usercreated.UserCreatedMatch
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.server.ResponseStatusException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Verifies automatic publication end to end against MariaDB with a fake manifest gateway and artifact resolver. */
class PublicationIntegrationTest : PublicationFixture() {
    /** An outage is recorded as its own outcome and publishes nothing. */
    @Test fun outageIsRecordedAsTemporary() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashA, 1))
        val manifests = FakeManifests()
        outage = true

        assertEquals(AutoPublicationService.TEMPORARILY_UNAVAILABLE, service(manifests).evaluate(scan))

        assertTrue(manifests.published.isEmpty())
        assertEquals(AutoPublicationService.TEMPORARILY_UNAVAILABLE, persistence.history(server, 1).single().outcome)
    }

    /** A verified hash is not asked externally again, so an outage does not affect it. */
    @Test fun verifiedHashIsNotAskedAgain() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashB, 1))
        knowledge.identities[hashB] = artifact("p", hashB)
        known.clear()
        outage = true
        val manifests = FakeManifests(Manifest(server, 1, "1.21.1", "neoforge", null, listOf(artifact("p", hashA, Classification.CLIENT_REQUIRED)), "t", "d"))

        assertEquals("PUBLISHED", evaluate(service(manifests), scan))
        assertTrue(asked.isEmpty())
    }

    /** With a partial hit only the other hash is asked, and both answers decide the publication. */
    @Test fun onlyUnverifiedHashesAreAsked() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashA, 1), ModEntry("q.jar", hashB, 1))
        knowledge.identities[hashA] = artifact("p", hashA)
        artifact("q", hashB)
        val trusted = listOf(artifact("p", "c".repeat(128), Classification.CLIENT_REQUIRED), artifact("q", "d".repeat(128), Classification.SERVER_ONLY))
        known.keys.retainAll(setOf(hashB))
        val manifests = FakeManifests(Manifest(server, 1, "1.21.1", "neoforge", null, trusted, "t", "d"))

        assertEquals("PUBLISHED", evaluate(service(manifests), scan))
        assertEquals(listOf(hashB), asked)
        assertEquals(
            listOf("p", "q"),
            manifests.published
                .single()
                .artifacts
                .map { it.projectId }
        )
    }

    /** A project the server decided keeps its classification for a new file, although no published manifest lists the project. */
    @Test fun decidedProjectIsInheritedWithoutAPublishedManifest() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p-2.0.jar", hashB, 1))
        artifact("p", hashB)
        tx.execute { projects.remember(server, listOf(RememberedProject("p", Classification.CLIENT_REQUIRED, ProjectOrigin.ADMIN, "test"))) }
        val manifests = FakeManifests()

        assertEquals("PUBLISHED", evaluate(service(manifests), scan))

        assertEquals(
            Classification.CLIENT_REQUIRED,
            manifests.published
                .single()
                .artifacts
                .single()
                .classification
        )
        assertEquals("AUTO", inventory.overridesFor(server).getValue(hashB).source)
    }

    /** One file that needs review does not cost the approvals of the files that could be classified. */
    @Test fun approvalsSurviveAFileThatNeedsReview() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashB, 1), ModEntry("new.jar", hashA, 1))
        artifact("p", hashB)
        artifact("new", hashA)
        tx.execute { projects.remember(server, listOf(RememberedProject("p", Classification.SERVER_ONLY, ProjectOrigin.ADMIN, "test"))) }
        val manifests = FakeManifests()

        assertEquals("REVIEW_REQUIRED", evaluate(service(manifests), scan))

        assertTrue(manifests.published.isEmpty())
        assertEquals(setOf(hashB), inventory.overridesFor(server).keys)
        assertEquals("Needs review: new.jar", persistence.history(server, 1).single().detail)
    }

    /** A provider outage is still retried when another file also needs review. */
    @Test fun anOutageIsRetriedAlthoughAnotherFileNeedsReview() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashA, 1), ModEntry("q.jar", hashB, 1))
        artifact("q", hashB)
        outage = true

        assertEquals(AutoPublicationService.TEMPORARILY_UNAVAILABLE, evaluate(service(FakeManifests()), scan))

        assertEquals("A mod provider was unavailable for: p.jar. It is retried automatically. Needs review: q.jar", persistence.history(server, 1).single().detail)
    }

    /** A server-only update publishes nothing, yet its verified identity and project are remembered. */
    @Test fun serverOnlyUpdateIsRememberedWithoutANewRevision() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p-2.jar", hashB, 1))
        artifact("p", hashB)
        val manifests = FakeManifests(Manifest(server, 1, "1.21.1", "neoforge", null, listOf(artifact("p", hashA, Classification.SERVER_ONLY)), "t", "d"))

        assertEquals("SKIPPED_NO_CHANGE", evaluate(service(manifests), scan))

        assertTrue(manifests.published.isEmpty())
        assertEquals(
            listOf(hashB),
            knowledge.verifiedRecords
                .single()
                .second
                .map { it.sha512 }
        )
        assertEquals(Classification.SERVER_ONLY, projects.forServer(server)["p"])
    }

    /** An administrator's approval of one file decides its whole project. */
    @Test fun anAdministratorsApprovalDecidesTheWholeProject() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashA, 1))
        artifact("p", hashA)
        tx.execute { inventory.classify("admin", server, OverrideRequest(hashA, Classification.BOTH_REQUIRED, "checked")) }

        assertEquals("PUBLISHED", evaluate(service(FakeManifests()), scan))

        assertEquals(Classification.BOTH_REQUIRED, projects.forServer(server)["p"])
    }

    /** Automatic approvals keep an administrator's decision and are dropped when their snapshot is outdated. */
    @Test fun automaticApprovalsNeverReplaceAnAdministratorOrOutdatedInventory() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashA, 1))
        tx.execute { inventory.classify("admin", server, OverrideRequest(hashA, Classification.SERVER_ONLY, "mine")) }
        val requests = listOf(OverrideRequest(hashA, Classification.BOTH_REQUIRED, "Automatically a"), OverrideRequest(hashB, Classification.BOTH_REQUIRED, "Automatically b"))

        assertEquals(1, tx.execute { inventory.approveAutomatically("system", server, scan, requests, "AUTO", false) })
        assertEquals(Classification.SERVER_ONLY.name, inventory.overridesFor(server).getValue(hashA).classification)
        assertEquals("ADMIN", inventory.overridesFor(server).getValue(hashA).source)
        assertEquals("AUTO", inventory.overridesFor(server).getValue(hashB).source)
        assertEquals(0, tx.execute { inventory.approveAutomatically("system", server, UUID.randomUUID().toString(), requests, "AUTO", true) })
        assertEquals(2, tx.execute { inventory.approveAutomatically("system", server, scan, requests, "USER_CREATED", true) })
    }

    /** An inferred decision never replaces an administrator's, and UNKNOWN is never remembered. */
    @Test fun inferredProjectDecisionsNeverReplaceAnAdministratorsAndUnknownIsNotRemembered() {
        val (server, _) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO)
        tx.execute { projects.remember(server, listOf(RememberedProject("p", Classification.SERVER_ONLY, ProjectOrigin.ADMIN, "a"))) }

        assertEquals(0, tx.execute { projects.remember(server, listOf(RememberedProject("p", Classification.BOTH_REQUIRED, ProjectOrigin.MANIFEST, "m"))) })
        assertEquals(0, tx.execute { projects.remember(server, listOf(RememberedProject("q", Classification.UNKNOWN, ProjectOrigin.ADMIN, "u"))) })
        assertEquals(Classification.SERVER_ONLY, projects.forServer(server)["p"])
        assertEquals(1, tx.execute { projects.remember(server, listOf(RememberedProject("p", Classification.BOTH_REQUIRED, ProjectOrigin.ADMIN, "b"))) })
        assertEquals(mapOf("p" to Classification.BOTH_REQUIRED), projects.forServer(server))
    }

    /** Shadow mode says what the knowledge base would inherit and changes nothing. */
    @Test fun shadowInheritanceIsOnlyRecorded() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("one.jar", hashA, 1), ModEntry("two.jar", hashB, 1))
        artifact("one", hashA)
        artifact("two", hashB)
        knowledge.projects["one"] = setOf(Classification.CLIENT_REQUIRED)
        knowledge.projects["two"] = setOf(Classification.SERVER_ONLY, Classification.BOTH_REQUIRED)
        val manifests = FakeManifests()

        assertEquals("REVIEW_REQUIRED", evaluate(service(manifests), scan))

        assertTrue(manifests.published.isEmpty())
        assertTrue(inventory.overridesFor(server).isEmpty())
        assertEquals(
            "Needs review: one.jar, two.jar. Shadow: one.jar would inherit CLIENT_REQUIRED; two.jar conflicting BOTH_REQUIRED, SERVER_ONLY",
            persistence.history(server, 1).single().detail
        )
    }

    /** Shadow notes never take room from the review list, however long it is. */
    @Test fun shadowNotesDoNotShortenTheReviewList() {
        val files = (10 until 50).map { ModEntry("some-mod-$it-1.21.1-neoforge.jar", it.toString().repeat(64), 1) }
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, *files.toTypedArray())
        files.forEach { artifact(it.fileName, it.sha512) }
        knowledge.projects[files.last().fileName] = setOf(Classification.CLIENT_REQUIRED)

        assertEquals("REVIEW_REQUIRED", evaluate(service(FakeManifests()), scan))

        val list = ("Needs review: " + files.joinToString(", ") { it.fileName }).take(1000)
        assertEquals("$list. Shadow: ${files.last().fileName} would inherit CLIENT_REQUIRED", persistence.history(server, 1).single().detail)
    }

    /** A failing shadow lookup costs only the note, never the review entry. */
    @Test fun failedShadowLookupKeepsTheReview() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("one.jar", hashA, 1))
        artifact("one", hashA)
        knowledge.classificationsFailure = IllegalStateException("database gone")

        assertEquals("REVIEW_REQUIRED", evaluate(service(FakeManifests()), scan))
        assertEquals("Needs review: one.jar", persistence.history(server, 1).single().detail)
    }

    /** Inheritance is a TRUSTED_AUTO idea, so other policies record no shadow note. */
    @Test fun noShadowOutsideTrustedAuto() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.REVIEW_UNKNOWN, ModEntry("one.jar", hashA, 1))
        artifact("one", hashA)
        knowledge.projects["one"] = setOf(Classification.CLIENT_REQUIRED)

        assertEquals("REVIEW_REQUIRED", evaluate(service(FakeManifests()), scan))
        assertEquals("Needs review: one.jar", persistence.history(server, 1).single().detail)
    }

    /** Creates a TRUSTED_AUTO server scanning p.jar, a known file whose provider declares where it runs, plus [others]; returns (serverId, scanId). */
    private fun declaredServer(vararg others: ModEntry): Pair<String, String> {
        declared["p"] = EnvironmentResolution.Declared(ProviderEnvironment(SideSupport.REQUIRED, SideSupport.OPTIONAL))
        artifact("p", hashA)
        return serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashA, 1), *others)
    }

    private fun auditRows() = db.queryForObject("SELECT COUNT(*) FROM audit_events WHERE actor = 'system:auto-publish'", Long::class.javaObjectType)!!

    /** The stored approvals as database rows: unlike the entities, rows compare by value. */
    private fun approvalRows(server: String) = db.queryForList("SELECT * FROM classification_overrides WHERE server_id = ?", server)

    /** Asserts an outage left no automatic decision behind: approvals (still [approvals]), projects, verified identities, manifests or audit rows. */
    private fun assertNothingDecided(server: String, manifests: FakeManifests, auditBefore: Long, approvals: List<Map<String, Any?>> = emptyList()) {
        assertEquals(approvals, approvalRows(server))
        assertTrue(projects.forServer(server).isEmpty())
        assertTrue(knowledge.verifiedRecords.isEmpty())
        assertTrue(manifests.published.isEmpty())
        assertEquals(auditBefore, auditRows())
    }

    /** An outage keeps automatic approvals out of the database, unlike an ordinary review, which keeps them. */
    @Test fun anOutageLeavesNoAutomaticDecisionBehind() {
        // The retry pass sweeps every server and stops at the first one still unavailable, so earlier tests' history must not precede this server.
        db.update("DELETE FROM publication_history")
        val (reviewed, reviewScan) = declaredServer(ModEntry("q.jar", hashB, 1))
        assertEquals("REVIEW_REQUIRED", evaluate(service(FakeManifests()), reviewScan))
        assertEquals(setOf(hashA), inventory.overridesFor(reviewed).keys)
        assertEquals(Classification.CLIENT_REQUIRED, projects.forServer(reviewed)["p"])

        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashA, 1), ModEntry("q.jar", hashB, 1))
        val manifests = FakeManifests()
        val service = service(manifests)
        val auditBefore = auditRows()
        outage = true

        assertEquals(AutoPublicationService.TEMPORARILY_UNAVAILABLE, evaluate(service, scan))
        assertNothingDecided(server, manifests, auditBefore)
        // Exactly one new attempt row of this server: the retry itself ran, rather than a stale row of another test being read.
        assertEquals(List(2) { AutoPublicationService.TEMPORARILY_UNAVAILABLE }, retryAfter(service, server, 6))
        assertEquals(setOf(scan), persistence.history(server, 20).map { it.scanId }.toSet())
        assertNothingDecided(server, manifests, auditBefore)
    }

    /** A provider timeout is never a confirmed miss: an approved manual artifact cannot carry over to publish a removal, until the miss is confirmed. */
    @Test fun timeoutCannotPublishRemovalUsingManualCarryover() = assertOutageIsRetriedOnTheSameScan(manualCarryover = true)

    /** Evaluates with [change] committed from its own transaction while the preview runs, and asserts nothing derived from the old state survived. */
    private fun assertDriftLeavesNothingStale(change: (String) -> Unit) {
        val (server, scan) = declaredServer()
        val manifests = FakeManifests()
        manifests.duringPreview = {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "the provider preview must run outside any transaction")
            if (manifests.pending.size == 1) change(server)
        }
        val auditBefore = auditRows()

        service(manifests).evaluate(scan)

        assertEquals(1, manifests.pending.size)
        assertNothingDecided(server, manifests, auditBefore)
        assertEquals(scan, inventory.server(server).snapshotId)
    }

    /** An administrator's policy change during the preview makes the candidate stale: nothing is approved, remembered or published from it. */
    @Test fun aPolicyRevisionBumpDuringThePreviewLeavesNothingStale() = assertDriftLeavesNothingStale { inventory.invalidatePolicy(it) }

    /** Switching to MANUAL during the preview, which bumps no revision, leaves nothing stale either. */
    @Test fun aManualPolicyDuringThePreviewLeavesNothingStale() = assertDriftLeavesNothingStale { persistence.setPolicy(it, PublicationPolicy.MANUAL) }

    /** A publication that fails after the approvals were settled leaves none of them in the database, as the service owns that atomicity. */
    @Test fun aFailedPublicationRollsBackTheSettledApprovals() {
        val (server, scan) = declaredServer()
        val manifests = FakeManifests().apply { publishFailure = IllegalStateException("publication failed") }
        val auditBefore = auditRows()

        assertFailsWith<IllegalStateException> { service(manifests).evaluate(scan) }

        assertTrue(inventory.overridesFor(server).isEmpty())
        assertTrue(projects.forServer(server).isEmpty())
        assertEquals(auditBefore, auditRows())
    }

    /** A provider outage wrapped by the preview is retried, not failed, and the retry publishes the same accepted scan once. */
    @Test fun aWrappedOutageDuringPreviewIsRetriedAndPublishesOnce() = assertOutageIsRetriedOnTheSameScan(manualCarryover = false)

    /** Both [manualCarryover] timeout and wrapped preview failure must leave r1 intact, then publish r2 once on the same scan. */
    private fun assertOutageIsRetriedOnTheSameScan(manualCarryover: Boolean) {
        // The retry pass stops at the first server still unavailable, so another test's outage history must not precede this server.
        db.update("DELETE FROM publication_history")
        val (server, scan) = declaredServer()
        val manual = if (manualCarryover) artifact("p", hashA, Classification.CLIENT_REQUIRED).copy(url = null) else null
        val manifests = FakeManifests(Manifest(server, 1, "1.21.1", "neoforge", null, listOfNotNull(manual, artifact("b", hashB, Classification.CLIENT_REQUIRED)), "t", "d"))
        if (manualCarryover) {
            tx.execute { inventory.classify("admin", server, OverrideRequest(hashA, Classification.CLIENT_REQUIRED, "manual")) }
            known.clear()
            outage = true
        } else {
            val cause = ProviderUnavailable("Modrinth temporarily unavailable", ProviderServerError("Modrinth HTTP 503", 503))
            manifests.previewFailure = ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Modrinth is temporarily unavailable", cause)
        }
        val approvals = approvalRows(server)
        assertEquals(if (manualCarryover) 1 else 0, approvals.size, "only the manual approval is stored before the outage")
        val service = service(manifests)
        val auditBefore = auditRows()

        assertEquals(AutoPublicationService.TEMPORARILY_UNAVAILABLE, evaluate(service, scan))

        if (manualCarryover) assertEquals(listOf(hashA), asked)
        assertNothingDecided(server, manifests, auditBefore, approvals)
        assertEquals(1L, persistence.history(server, 1).single().revision)
        assertEquals(1L, manifests.latest?.revision)
        outage = false
        manifests.previewFailure = null
        assertEquals(listOf("PUBLISHED", "TEMPORARILY_UNAVAILABLE"), retryAfter(service, server, 6))
        assertEquals(listOf("PUBLISHED", "TEMPORARILY_UNAVAILABLE"), retryAfter(service, server, 600))
        if (manualCarryover) assertEquals(listOf(hashA, hashA), asked)
        assertEquals(listOf(2L to hashA), manifests.published.map { it.revision to it.artifacts.single().sha512 })
        assertEquals(scan, inventory.server(server).snapshotId)
    }

    /** Resolution, environment lookup and preview share one provider budget; approvals are stored only after the preview succeeded. */
    @Test fun oneProviderBudgetSpansResolutionEnvironmentAndPreview() {
        val (server, scan) = declaredServer()
        val seen = mutableListOf<Long?>()
        duringLookup = { seen += ProviderBudget.remainingMillis() }
        upstream = EnvironmentLookup { ids -> ids.associateWith { declared.getValue(it) }.also { seen += ProviderBudget.remainingMillis() } }
        val manifests = FakeManifests()
        manifests.duringPreview = {
            seen += ProviderBudget.remainingMillis()
            assertTrue(inventory.overridesFor(server).isEmpty(), "approvals are only pending while the preview runs")
        }

        assertEquals("PUBLISHED", evaluate(service(manifests), scan))

        assertEquals(3, seen.size)
        val left = seen.map { assertNotNull(it, "every provider step runs under a budget") }
        assertTrue(left.all { it <= FOREGROUND_BUDGET_MILLIS } && left == left.sortedDescending(), "$left")
        assertEquals(setOf(hashA), manifests.pending.single().keys)
        assertEquals(ClassificationOverride.SOURCE_AUTO, inventory.overridesFor(server).getValue(hashA).source)
        assertEquals(inventory.server(server).policyRevision, manifests.published.single().policyRevision)
    }

    /** A provider that refuses a request while the manifest is previewed is retried like an outage, whatever else was decidable. */
    @Test fun aRefusedProviderRequestDuringPreviewIsRetriedWithoutDecisions() {
        val (server, scan) = declaredServer()
        val manifests = FakeManifests(duringPreview = { throw ProviderHttpError(403, "CurseForge HTTP 403") })
        val auditBefore = auditRows()

        assertEquals(AutoPublicationService.TEMPORARILY_UNAVAILABLE, evaluate(service(manifests), scan))

        assertNothingDecided(server, manifests, auditBefore)
        assertEquals("A mod provider was temporarily unavailable while the manifest was validated. It is retried automatically.", persistence.history(server, 1).single().detail)
        assertEquals(mapOf("p.jar" to "PENDING_PROVIDER"), persistence.unresolved(server, scan))
    }

    /** Creates a TRUSTED_AUTO server with an accepted one-file snapshot, by default with an empty history across all servers. */
    private fun acceptedServer(clearHistory: Boolean = true): Pair<String, String> {
        if (clearHistory) db.update("DELETE FROM publication_history")
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashA, 1))
        db.update("UPDATE minecraft_servers SET snapshot_id = ? WHERE id = ?", scan, server)
        return server to scan
    }

    /** Runs the retry pass as if [minutes] had passed, and returns the server's outcomes, newest first. */
    private fun retryAfter(service: AutoPublicationService, server: String, minutes: Long): List<String> {
        tx.execute { service.retryOutages(Instant.now().plus(Duration.ofMinutes(minutes))) }
        return persistence.history(server, 20).map { it.outcome }
    }

    /** An outage is retried on the accepted snapshot once its delay has passed, without a new scan. */
    @Test fun outageIsRetriedWhenDue() {
        val (server, scan) = acceptedServer()
        val manifests = FakeManifests(Manifest(server, 1, "1.21.1", "neoforge", null, listOf(artifact("p", hashB, Classification.CLIENT_REQUIRED)), "2026-01-01T00:00:00Z", "d"))
        known.clear()
        outage = true
        val service = service(manifests)
        evaluate(service, scan)

        assertEquals(listOf("TEMPORARILY_UNAVAILABLE"), retryAfter(service, server, 4))

        outage = false
        artifact("p", hashA)
        assertEquals(listOf("PUBLISHED", "TEMPORARILY_UNAVAILABLE"), retryAfter(service, server, 6))
        assertEquals(listOf("PUBLISHED", "TEMPORARILY_UNAVAILABLE"), retryAfter(service, server, 600))
    }

    /** A manifest an administrator published after the outage is never replaced by a retry. */
    @Test fun publicationSinceTheOutageIsNotReplaced() {
        val (server, scan) = acceptedServer()
        val manifests = FakeManifests()
        outage = true
        val service = service(manifests)
        evaluate(service, scan)
        outage = false
        manifests.latest = Manifest(server, 1, "1.21.1", "neoforge", null, listOf(artifact("p", hashA, Classification.CLIENT_REQUIRED)), Instant.now().toString(), "d")

        assertEquals(listOf("TEMPORARILY_UNAVAILABLE"), retryAfter(service, server, 600))
        assertTrue(manifests.published.isEmpty())
    }

    /** A manifest with one approved downloadable artifact, as a manual publication would leave it. */
    private fun publishedByHand(server: String, revision: Long) =
        Manifest(server, revision, "1.21.1", "neoforge", null, listOf(artifact("p", hashB, Classification.CLIENT_REQUIRED)), Instant.now().toString(), "d")

    /** A manual publication made while the failing attempt was still waiting is not replaced either. */
    @Test fun publicationDuringTheFailingAttemptIsNotReplaced() {
        val (server, scan) = acceptedServer()
        val manifests = FakeManifests()
        val service = service(manifests)
        val manual = publishedByHand(server, 1)
        outage = true
        duringLookup = { manifests.latest = manual }
        evaluate(service, scan)
        duringLookup = {}
        outage = false

        assertEquals(listOf("TEMPORARILY_UNAVAILABLE"), retryAfter(service, server, 600))
        assertTrue(manifests.published.isEmpty())
    }

    /** A manual publication made while the retry is resolving wins over the retry. */
    @Test fun publicationDuringTheRetryIsNotReplaced() {
        val (server, scan) = acceptedServer()
        val manifests = FakeManifests(publishedByHand(server, 1))
        val newer = publishedByHand(server, 2)
        known.clear()
        outage = true
        val service = service(manifests)
        evaluate(service, scan)
        outage = false
        artifact("p", hashA)
        duringLookup = { manifests.latest = newer }

        assertEquals(listOf("TEMPORARILY_UNAVAILABLE"), retryAfter(service, server, 6))
        assertTrue(manifests.published.isEmpty())
    }

    /** A retry that leaves no history row still waits longer before the next one. */
    @Test fun retryWithoutHistoryRowBacksOff() {
        val (server, scan) = acceptedServer()
        persistence.record(server, scan, PublicationPolicy.TRUSTED_AUTO, "TEMPORARILY_UNAVAILABLE", null, "x", "system")
        duringLookup = { error("unexpected") }
        val service = service(FakeManifests())

        retryAfter(service, server, 6)
        retryAfter(service, server, 7)
        assertEquals(1, asked.size)
        retryAfter(service, server, 17)
        assertEquals(2, asked.size)
    }

    /** Once one server shows Modrinth is still down, the pass ends instead of holding the publication thread. */
    @Test fun passStopsAtTheFirstServerStillUnavailable() {
        val servers = listOf(acceptedServer(), acceptedServer(clearHistory = false))
        servers.forEach { (server, scan) -> persistence.record(server, scan, PublicationPolicy.TRUSTED_AUTO, "TEMPORARILY_UNAVAILABLE", null, "x", "system") }
        outage = true
        val service = service(FakeManifests())

        tx.execute { service.retryOutages(Instant.now().plus(Duration.ofMinutes(6))) }
        assertEquals(1, asked.size)
        tx.execute { service.retryOutages(Instant.now().plus(Duration.ofMinutes(6))) }
        assertEquals(2, asked.size)
    }

    /** Only one retry pass is ever waiting for the publication thread. */
    @Test fun onlyOneRetryPassIsQueued() {
        val (_, scan) = acceptedServer()
        val release = CountDownLatch(1)
        duringLookup = { release.await() }
        val service = service(FakeManifests(), maintenance = true)
        outage = true
        service.onSnapshotCommitted(scan)

        assertTrue(service.scheduleOutageRetry())
        assertFalse(service.scheduleOutageRetry())

        release.countDown()
        service.shutdown()
    }

    /** Each further outage doubles the delay. */
    @Test fun repeatedOutagesBackOff() {
        val (server, scan) = acceptedServer()
        outage = true
        val service = service(FakeManifests())
        evaluate(service, scan)

        assertEquals(2, retryAfter(service, server, 6).size)
        assertEquals(2, retryAfter(service, server, 9).size)
        assertEquals(3, retryAfter(service, server, 11).size)
    }

    /** The delay never grows past an hour, and there is no giving up. */
    @Test fun retryDelayIsCappedAtAnHour() {
        val (server, scan) = acceptedServer()
        outage = true
        repeat(8) { persistence.record(server, scan, PublicationPolicy.TRUSTED_AUTO, "TEMPORARILY_UNAVAILABLE", null, "x", "system") }
        val service = service(FakeManifests())

        assertEquals(8, retryAfter(service, server, 59).size)
        assertEquals(9, retryAfter(service, server, 61).size)
    }

    /** Only a server whose newest attempt hit an outage is retried. */
    @Test fun otherOutcomesAreNotRetried() {
        val (server, scan) = acceptedServer()
        persistence.record(server, scan, PublicationPolicy.TRUSTED_AUTO, "TEMPORARILY_UNAVAILABLE", null, "x", "system")
        persistence.record(server, scan, PublicationPolicy.TRUSTED_AUTO, "REVIEW_REQUIRED", null, "y", "system")

        assertEquals(2, retryAfter(service(FakeManifests()), server, 600).size)
        assertTrue(asked.isEmpty())
    }

    /** Maintenance mode rejects state changes, so nothing is retried. */
    @Test fun nothingIsRetriedDuringMaintenance() {
        val (server, scan) = acceptedServer()
        persistence.record(server, scan, PublicationPolicy.TRUSTED_AUTO, "TEMPORARILY_UNAVAILABLE", null, "x", "system")

        assertEquals(1, retryAfter(service(FakeManifests(), maintenance = true), server, 600).size)
    }

    /** Every evaluation counts its outcome, how each file was resolved, and how long identification took. */
    @Test fun publicationsAreCounted() {
        val hashC = "c".repeat(128)
        val hashD = "e".repeat(128)
        val files = listOf(hashA, hashB, hashC, hashD).mapIndexed { index, hash -> ModEntry("$index.jar", hash, 1) }
        val (_, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, *files.toTypedArray())
        knowledge.identities[hashA] = artifact("p", hashA)
        artifact("q", hashB)
        known.remove(hashA)
        owned[hashD] = UserCreatedMatch(1, null, null)

        evaluate(service(FakeManifests()), scan)

        assertEquals(1.0, meters.counter("modsync.publication.outcomes", "outcome", "REVIEW_REQUIRED").count())
        listOf("verified", "identified", "not_found", "user_created").forEach {
            assertEquals(1.0, meters.counter("modsync.publication.files", "result", it).count(), it)
        }
        assertEquals(1, meters.timer("modsync.publication.resolution").count())
    }

    /** Files Modrinth could not answer are counted apart. */
    @Test fun unavailableFilesAreCounted() {
        val (_, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashA, 1))
        outage = true

        evaluate(service(FakeManifests()), scan)

        assertEquals(1.0, meters.counter("modsync.publication.files", "result", "unavailable").count())
        assertEquals(1.0, meters.counter("modsync.publication.outcomes", "outcome", "TEMPORARILY_UNAVAILABLE").count())
    }

    /** MANUAL servers are never evaluated or recorded. */
    @Test fun manualPolicyDoesNothing() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.MANUAL, ModEntry("p.jar", hashA, 1))
        assertNull(evaluate(service(FakeManifests()), scan))
        assertTrue(persistence.history(server, 10).isEmpty())
    }

    /** A trusted project's new version is approved by inheritance and published with provenance. */
    @Test fun trustedUpdateIsPublished() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashB, 1))
        artifact("p", hashB)
        val manifests = FakeManifests(Manifest(server, 1, "1.21.1", "neoforge", null, listOf(artifact("p", hashA, Classification.CLIENT_REQUIRED)), "t", "d"))
        assertEquals("PUBLISHED", evaluate(service(manifests), scan))
        assertEquals(2L, manifests.published.single().revision)
        // The replaced version is gone, so clients never end up with both.
        assertEquals(
            listOf(hashB),
            manifests.published
                .single()
                .artifacts
                .map { it.sha512 }
        )
        assertEquals(Classification.CLIENT_REQUIRED.name, inventory.overridesFor(server).getValue(hashB).classification)
        val record = persistence.history(server, 10).single()
        assertEquals("system:auto-publish", record.actor)
        assertEquals(2L, record.revision)
    }

    /** Unclassified new projects block publication and are queued for review. */
    @Test fun unknownProjectNeedsReview() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("new.jar", hashA, 1))
        artifact("new", hashA)
        val manifests = FakeManifests()
        assertEquals("REVIEW_REQUIRED", evaluate(service(manifests), scan))
        assertTrue(manifests.published.isEmpty())
        assertTrue(
            persistence
                .history(server, 10)
                .single()
                .detail
                .contains("new.jar")
        )
    }

    /** Re-evaluating unchanged client requirements never creates a duplicate revision. */
    @Test fun unchangedRequirementsAreSkipped() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashA, 1))
        val published = artifact("p", hashA, Classification.CLIENT_REQUIRED)
        val manifests = FakeManifests(Manifest(server, 4, "1.21.1", "neoforge", null, listOf(published), "t", "d"))
        assertEquals("SKIPPED_NO_CHANGE", evaluate(service(manifests), scan))
        assertTrue(manifests.published.isEmpty())
    }

    /** A rejected preview (dependency or compatibility conflict) becomes a review item, not a publication. */
    @Test fun previewConflictNeedsReview() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashB, 1))
        artifact("p", hashB)
        val manifests =
            FakeManifests(
                Manifest(server, 1, "1.21.1", "neoforge", null, listOf(artifact("p", hashA, Classification.CLIENT_REQUIRED)), "t", "d"),
                ResponseStatusException(HttpStatus.CONFLICT, "Manifest has unresolved dependencies")
            )
        assertEquals("REVIEW_REQUIRED", evaluate(service(manifests), scan))
        assertTrue(manifests.published.isEmpty())
        // A conflict of our own, unlike a provider failure, keeps the approvals as any review does.
        assertEquals(setOf(hashB), inventory.overridesFor(server).keys)
        assertTrue(
            persistence
                .history(server, 10)
                .single()
                .detail
                .contains("unresolved dependencies")
        )
    }

    /** Policy round-trips, rejects unknown servers and history is newest first. */
    @Test fun policyAndHistoryPersistence() {
        val (server, _) = serverWithSnapshot(PublicationPolicy.MANUAL)
        assertEquals(PublicationPolicy.MANUAL, persistence.policy(server))
        assertTrue(persistence.setPolicy(server, PublicationPolicy.REVIEW_UNKNOWN))
        assertEquals(PublicationPolicy.REVIEW_UNKNOWN, persistence.policy(server))
        assertEquals(false, persistence.setPolicy(UUID.randomUUID().toString(), PublicationPolicy.TRUSTED_AUTO))
        persistence.record(server, UUID.randomUUID().toString(), PublicationPolicy.REVIEW_UNKNOWN, "FIRST", null, "a", "x")
        persistence.record(server, UUID.randomUUID().toString(), PublicationPolicy.REVIEW_UNKNOWN, "SECOND", 3, "b", "x")
        assertEquals(listOf("SECOND", "FIRST"), persistence.history(server, 10).map { it.outcome })
    }
}
