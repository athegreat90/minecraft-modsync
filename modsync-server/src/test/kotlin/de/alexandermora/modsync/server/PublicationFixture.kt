package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.PublicationPolicy
import de.alexandermora.modsync.protocol.PublishRequest
import de.alexandermora.modsync.protocol.SnapshotBatch
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.server.common.AuditEventRepository
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.common.MaintenanceMode
import de.alexandermora.modsync.server.inventory.ClassificationOverride
import de.alexandermora.modsync.server.inventory.ClassificationOverrideRepository
import de.alexandermora.modsync.server.inventory.InventoryEntryRepository
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.inventory.InventorySnapshotRepository
import de.alexandermora.modsync.server.inventory.MinecraftServerRepository
import de.alexandermora.modsync.server.knowledge.ProjectClassificationRepository
import de.alexandermora.modsync.server.knowledge.StoredProjectClassifications
import de.alexandermora.modsync.server.publication.AutoPublicationService
import de.alexandermora.modsync.server.publication.EnvironmentResolution
import de.alexandermora.modsync.server.publication.ManifestGateway
import de.alexandermora.modsync.server.publication.PublicationPersistence
import de.alexandermora.modsync.server.publication.PublicationReads
import de.alexandermora.modsync.server.publication.Resolution
import de.alexandermora.modsync.server.usercreated.UserCreatedMatch
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.serialization.encodeToString
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeEach
import org.springframework.aop.framework.ProxyFactory
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.orm.jpa.JpaTransactionManager
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean
import org.springframework.orm.jpa.SharedEntityManagerCreator
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/** Gateway recording publications, running [duringPreview] first on every preview and optionally failing it. */
class FakeManifests(var latest: Manifest? = null, var previewFailure: ResponseStatusException? = null, var duringPreview: () -> Unit = {}) : ManifestGateway {
    val published = mutableListOf<Manifest>()

    /** Failure thrown by [publish] before anything is recorded, to simulate a publication that breaks after approvals were settled. */
    var publishFailure: RuntimeException? = null

    /** The approvals each automatic preview counted as pending. */
    val pending = mutableListOf<Map<String, ClassificationOverride>>()

    override fun latest(serverId: String) = latest

    override fun preview(serverId: String, request: PublishRequest, pending: Map<String, ClassificationOverride>): Manifest {
        this.pending += pending
        duringPreview()
        previewFailure?.let { throw it }
        return Manifest(serverId, (latest?.revision ?: 0) + 1, "1.21.1", "neoforge", null, request.artifacts, "2026-01-01T00:00:00Z", "d")
    }

    override fun publish(actor: String, manifest: Manifest, scanId: String): Manifest {
        publishFailure?.let { throw it }
        published += manifest
        latest = manifest
        return manifest
    }
}

/** Shared MariaDB fixture of the automatic publication integration tests: real persistence and inventory, fake provider and manifests. */
abstract class PublicationFixture {
    protected val database by lazy { SharedMariaDb.forClass(this::class.java) }

    protected lateinit var db: JdbcTemplate
    protected lateinit var persistence: PublicationPersistence
    protected lateinit var projects: StoredProjectClassifications
    protected lateinit var inventory: InventoryService
    protected val hashA = "a".repeat(128)
    protected val hashB = "b".repeat(128)
    protected val known = mutableMapOf<String, Artifact>()
    protected var outage = false
    protected var duringLookup: () -> Unit = {}
    protected val knowledge = FakeKnowledge()
    protected val asked = mutableListOf<String>()
    protected val declared = mutableMapOf<String, EnvironmentResolution>()
    protected val environmentsAsked = mutableListOf<String>()
    protected val observedByClients = mutableSetOf<String>()
    protected val owned = mutableMapOf<String, UserCreatedMatch>()
    protected val meters = SimpleMeterRegistry()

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
        persistence = PublicationPersistence(db, factory.getRepository(PublicationReads::class.java))
        projects = StoredProjectClassifications(factory.getRepository(ProjectClassificationRepository::class.java))
        val target =
            InventoryService(
                factory.getRepository(MinecraftServerRepository::class.java),
                factory.getRepository(InventorySnapshotRepository::class.java),
                factory.getRepository(InventoryEntryRepository::class.java),
                factory.getRepository(ClassificationOverrideRepository::class.java),
                AuditService(factory.getRepository(AuditEventRepository::class.java))
            )
        // The proxy Spring puts around the service in production, so its @Transactional methods work off the test thread too.
        inventory =
            ProxyFactory(target)
                .apply {
                    isProxyTargetClass = true
                    addAdvice(TransactionInterceptor(JpaTransactionManager(emf.`object`!!), AnnotationTransactionAttributeSource()))
                }.proxy as InventoryService
        known.clear()
        asked.clear()
        declared.clear()
        environmentsAsked.clear()
        observedByClients.clear()
        owned.clear()
        meters.clear()
        outage = false
        duringLookup = {}
        tx = TransactionTemplate(JpaTransactionManager(emf.`object`!!))
    }

    /** Builds an identified artifact. */
    protected fun artifact(project: String, hash: String, classification: Classification = Classification.UNKNOWN) =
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
    protected fun serverWithSnapshot(policy: PublicationPolicy, vararg entries: ModEntry): Pair<String, String> {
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

    protected lateinit var tx: TransactionTemplate

    /** Evaluates inside a transaction, as the Spring proxy provides for approvals in production. */
    protected fun evaluate(service: AutoPublicationService, scan: String): String? = tx.execute { service.evaluate(scan) }

    protected var upstream: de.alexandermora.modsync.server.publication.EnvironmentLookup? = null

    /** Creates the service under test with the supplied manifests. */
    protected fun service(manifests: FakeManifests, maintenance: Boolean = false) =
        AutoPublicationService(inventory, manifests, { files ->
            val hashes = files.map { it.sha512 }
            asked.addAll(hashes)
            duringLookup()
            hashes.associateWith { hash -> known[hash]?.let(Resolution::Identified) ?: if (outage) Resolution.TemporarilyUnavailable else Resolution.NotFound }
        }, persistence, { _, _ -> owned }, knowledge, projects, { ids ->
            environmentsAsked.addAll(ids)
            upstream?.lookup(ids) ?: ids.associateWith { declared[it] ?: EnvironmentResolution.Undeclared }
        }, { _, hashes -> hashes.filter { it in observedByClients }.toSet() }, MaintenanceMode(maintenance), meters)
}
