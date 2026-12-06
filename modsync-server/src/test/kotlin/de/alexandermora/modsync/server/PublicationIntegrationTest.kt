package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.PublicationPolicy
import de.alexandermora.modsync.protocol.OverrideRequest
import de.alexandermora.modsync.protocol.PublishRequest
import de.alexandermora.modsync.protocol.SnapshotBatch
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.server.common.AuditEventRepository
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.common.MaintenanceMode
import de.alexandermora.modsync.server.inventory.ClassificationOverrideRepository
import de.alexandermora.modsync.server.inventory.InventoryEntryRepository
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.inventory.InventorySnapshotRepository
import de.alexandermora.modsync.server.inventory.MinecraftServerRepository
import de.alexandermora.modsync.server.knowledge.ProjectClassificationRepository
import de.alexandermora.modsync.server.knowledge.ProjectOrigin
import de.alexandermora.modsync.server.knowledge.RememberedProject
import de.alexandermora.modsync.server.knowledge.StoredProjectClassifications
import de.alexandermora.modsync.server.publication.AutoPublicationService
import de.alexandermora.modsync.server.publication.ManifestGateway
import de.alexandermora.modsync.server.publication.PublicationPersistence
import de.alexandermora.modsync.server.publication.Resolution
import de.alexandermora.modsync.server.usercreated.UserCreatedMatch
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.serialization.encodeToString
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.orm.jpa.JpaTransactionManager
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean
import org.springframework.orm.jpa.SharedEntityManagerCreator
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.mariadb.MariaDBContainer
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Verifies automatic publication end to end against MariaDB with a fake manifest gateway and artifact resolver. */
@Testcontainers
class PublicationIntegrationTest {
    companion object {
        @Container @JvmField
        val database = MariaDBContainer("mariadb:11.4.14")
    }

    private lateinit var db: JdbcTemplate
    private lateinit var persistence: PublicationPersistence
    private lateinit var projects: StoredProjectClassifications
    private lateinit var inventory: InventoryService
    private val hashA = "a".repeat(128)
    private val hashB = "b".repeat(128)
    private val known = mutableMapOf<String, Artifact>()
    private var outage = false
    private var duringLookup: () -> Unit = {}
    private val knowledge = FakeKnowledge()
    private val asked = mutableListOf<String>()
    private val owned = mutableMapOf<String, UserCreatedMatch>()
    private val meters = SimpleMeterRegistry()

    /** Gateway recording publications and optionally failing preview. */
    private class FakeManifests(var latest: Manifest? = null, var previewFailure: ResponseStatusException? = null) : ManifestGateway {
        val published = mutableListOf<Manifest>()

        override fun latest(serverId: String) = latest

        override fun preview(serverId: String, request: PublishRequest): Manifest {
            previewFailure?.let { throw it }
            return Manifest(serverId, (latest?.revision ?: 0) + 1, "1.21.1", "neoforge", null, request.artifacts, "2026-01-01T00:00:00Z", "d")
        }

        override fun publish(actor: String, manifest: Manifest, scanId: String): Manifest {
            published += manifest
            latest = manifest
            return manifest
        }
    }

    /** Migrates the schema and builds real persistence and inventory services. */
    @BeforeEach fun prepare() {
        val source = DriverManagerDataSource(database.jdbcUrl, database.username, database.password)
        Flyway
            .configure()
            .dataSource(source)
            .load()
            .migrate()
        val emf =
            LocalContainerEntityManagerFactoryBean().apply {
                dataSource = source
                setPackagesToScan("de.alexandermora.modsync.server")
                jpaVendorAdapter = HibernateJpaVendorAdapter()
                setJpaPropertyMap(mapOf("hibernate.type.preferred_instant_jdbc_type" to "TIMESTAMP"))
                afterPropertiesSet()
            }
        val factory = JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(emf.`object`!!))
        db = JdbcTemplate(source)
        persistence = PublicationPersistence(db)
        projects = StoredProjectClassifications(factory.getRepository(ProjectClassificationRepository::class.java))
        inventory =
            InventoryService(
                factory.getRepository(MinecraftServerRepository::class.java),
                factory.getRepository(InventorySnapshotRepository::class.java),
                factory.getRepository(InventoryEntryRepository::class.java),
                factory.getRepository(ClassificationOverrideRepository::class.java),
                AuditService(factory.getRepository(AuditEventRepository::class.java))
            )
        known.clear()
        asked.clear()
        owned.clear()
        meters.clear()
        outage = false
        duringLookup = {}
        tx = TransactionTemplate(JpaTransactionManager(emf.`object`!!))
    }

    /** Builds an identified artifact. */
    private fun artifact(project: String, hash: String, classification: Classification = Classification.UNKNOWN) =
        Artifact(
            project,
            "v1",
            "$project.jar",
            hash,
            1,
            "https://cdn.modrinth.com/data/$project/x.jar",
            setOf("1.21.1"),
            setOf("neoforge"),
            classification
        ).also { known[hash] = it }

    /** Creates a server with a committed snapshot of [entries] and returns (serverId, scanId). */
    private fun serverWithSnapshot(policy: PublicationPolicy, vararg entries: ModEntry): Pair<String, String> {
        val host = UUID.randomUUID().toString()
        val agent = UUID.randomUUID().toString()
        val server = UUID.randomUUID().toString()
        val scan = UUID.randomUUID().toString()
        db.update("INSERT INTO minecraft_hosts (id, name) VALUES (?,?)", host, "h")
        db.update("INSERT INTO scanner_agents (id, host_id, created_at) VALUES (?,?,?)", agent, host, Timestamp.from(Instant.now()))
        db.update("INSERT INTO minecraft_servers (id, name, minecraft_version, loader, publication_policy) VALUES (?,?,?,?,?)", server, "s", "1.21.1", "neoforge", policy.name)
        db.update(
            "INSERT INTO inventory_snapshots (id, server_id, agent_id, generation, sequence, digest, entry_count, scanned_at, committed_at, payload) VALUES (?,?,?,?,?,?,?,?,?,?)",
            scan,
            server,
            agent,
            0,
            1,
            "d".repeat(128),
            entries.size,
            Timestamp.from(Instant.now()),
            Timestamp.from(Instant.now()),
            "{}"
        )
        db.update("INSERT INTO inventory_entries (snapshot_id, batch_index, payload) VALUES (?,?,?)", scan, 0, wire.encodeToString(SnapshotBatch(0, entries.toList())))
        // A commit makes the snapshot the server's accepted one, which automatic approvals are fenced on.
        db.update("UPDATE minecraft_servers SET snapshot_id = ? WHERE id = ?", scan, server)
        return server to scan
    }

    private lateinit var tx: TransactionTemplate

    /** Evaluates inside a transaction, as the Spring proxy provides for approvals in production. */
    private fun evaluate(service: AutoPublicationService, scan: String): String? = tx.execute { service.evaluate(scan) }

    /** Creates the service under test with the supplied manifests. */
    private fun service(manifests: FakeManifests, maintenance: Boolean = false) =
        AutoPublicationService(inventory, manifests, { hashes ->
            asked.addAll(hashes)
            duringLookup()
            hashes.associateWith { hash -> known[hash]?.let(Resolution::Identified) ?: if (outage) Resolution.TemporarilyUnavailable else Resolution.NotFound }
        }, persistence, { _, _ -> owned }, knowledge, projects, MaintenanceMode(maintenance), meters)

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

        assertEquals("Modrinth was unavailable for: p.jar. It is retried automatically. Needs review: q.jar", persistence.history(server, 1).single().detail)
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
