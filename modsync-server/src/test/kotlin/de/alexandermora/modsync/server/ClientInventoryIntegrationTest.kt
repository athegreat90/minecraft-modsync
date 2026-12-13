package de.alexandermora.modsync.server

import de.alexandermora.modsync.protocol.ClientInventoryReport
import de.alexandermora.modsync.protocol.ClientModEntry
import de.alexandermora.modsync.server.clientinventory.ClientInstance
import de.alexandermora.modsync.server.clientinventory.ClientInstanceInventory
import de.alexandermora.modsync.server.clientinventory.ClientInstanceMod
import de.alexandermora.modsync.server.clientinventory.ClientInstanceModId
import de.alexandermora.modsync.server.clientinventory.ClientInventoryPersistence
import de.alexandermora.modsync.server.clientinventory.ClientInventoryReads
import de.alexandermora.modsync.server.clientinventory.ClientInventoryService
import de.alexandermora.modsync.server.common.AuditEventRepository
import de.alexandermora.modsync.server.common.AuditService
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.orm.jpa.JpaTransactionManager
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean
import org.springframework.orm.jpa.SharedEntityManagerCreator
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter
import org.springframework.web.server.ResponseStatusException
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Verifies client inventory persistence, idempotency, staleness handling and ownership against MariaDB. */
class ClientInventoryIntegrationTest {
    private val database = SharedMariaDb.forClass(ClientInventoryIntegrationTest::class.java)

    private lateinit var db: JdbcTemplate
    private lateinit var service: ClientInventoryService
    private lateinit var persistence: ClientInventoryPersistence
    private lateinit var entities: jakarta.persistence.EntityManagerFactory
    private val hashA = "a".repeat(128)
    private val hashB = "b".repeat(128)

    /** Migrates the schema and wires the service with real persistence. */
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
        val audit = AuditService(factory.getRepository(AuditEventRepository::class.java))
        entities = emf.`object`!!
        persistence = ClientInventoryPersistence(db, factory.getRepository(ClientInventoryReads::class.java))
        service = ClientInventoryService(persistence, audit) { changed += it }
        transactions = JpaTransactionManager(emf.`object`!!)
    }

    private lateinit var transactions: JpaTransactionManager
    private val changed = mutableListOf<String>()

    private fun server(): String =
        UUID.randomUUID().toString().also { db.update("INSERT INTO minecraft_servers (id, name, minecraft_version, loader, publication_policy) VALUES (?,?,?,?,?)", it, "s", "1.21.1", "neoforge", "TRUSTED_AUTO") }

    /** The server is told only when the files the instance installed itself changed; ModSync's own installs and retries do not count. */
    @Test fun clientEvidenceChangesAreAnnounced() {
        val device = device()
        val instance = UUID.randomUUID().toString()
        val server = server()
        val mods = listOf(ClientModEntry(hashA, "a.jar"))
        inTx { service.report(device, report(instance, 1, *mods.toTypedArray()).copy(serverId = server)) }
        assertEquals(listOf(server), changed)
        // The same files again, plus one ModSync installed itself.
        inTx { service.report(device, report(instance, 2, ClientModEntry(hashA, "a.jar"), ClientModEntry(hashB, "b.jar", managed = true)).copy(serverId = server)) }
        assertEquals(listOf(server), changed)
        // A stale retry changes nothing.
        inTx { service.report(device, report(instance, 2, ClientModEntry(hashB, "b.jar")).copy(serverId = server)) }
        assertEquals(listOf(server), changed)
        inTx { service.report(device, report(instance, 3, ClientModEntry(hashB, "b.jar")).copy(serverId = server)) }
        assertEquals(listOf(server, server), changed)
    }

    /** A report that selected no server has nobody to tell. */
    @Test fun aReportWithoutAServerAnnouncesNothing() {
        inTx { service.report(device(), report(UUID.randomUUID().toString(), 1, ClientModEntry(hashA, "a.jar"))) }
        assertTrue(changed.isEmpty())
    }

    /** Every report leaves a line naming the instance, sequence and counts, never a file name; a retry is logged as such. */
    @ExtendWith(OutputCaptureExtension::class)
    @Test
    fun reportsAreLoggedWithoutFileNames(output: CapturedOutput) {
        val device = device()
        val instance = UUID.randomUUID().toString()
        inTx { service.report(device, report(instance, 1, ClientModEntry(hashA, "secret-pack.jar"))) }
        assertTrue("Client report accepted: instance main ($instance) sequence 1, activity IDLE, 1 mods" in output.all, output.all)
        inTx { service.report(device, report(instance, 1, ClientModEntry(hashA, "secret-pack.jar"))) }
        assertTrue("Client report ignored: instance main ($instance) sequence 1 is not newer than 1" in output.all, output.all)
        assertFalse("secret-pack" in output.all, output.all)
    }

    /** The report that ends a long silence says how long the client was away, so the server log shows when it went offline. */
    @ExtendWith(OutputCaptureExtension::class)
    @Test
    fun aReportAfterALongSilenceIsLogged(output: CapturedOutput) {
        val device = device()
        val instance = UUID.randomUUID().toString()
        inTx { service.report(device, report(instance, 1)) }
        db.update("UPDATE client_instance_inventory SET verified_at = verified_at - INTERVAL 3 HOUR WHERE instance_id = ?", instance)
        inTx { service.report(device, report(instance, 2)) }
        assertTrue("Client back online: instance main ($instance) was silent for 180 min" in output.all, output.all)
    }

    /** The read-only mappings hydrate the rows the JDBC writes stored, column by column. */
    @Test fun readOnlyMappingsHydrateStoredRows() {
        val device = device()
        val server = server()
        val instance = UUID.randomUUID().toString()
        inTx { service.report(device, report(instance, 3, ClientModEntry(hashB, "b.jar", "proj", "ver", true)).copy(serverId = server, appliedRevision = 9, instanceName = "Mapped")) }

        val em = entities.createEntityManager()
        try {
            val inventory = requireNotNull(em.find(ClientInstanceInventory::class.java, instance))
            assertEquals(server, inventory.serverId)
            assertEquals(3L, inventory.sequence)
            assertEquals(9L, inventory.appliedRevision)
            assertEquals("neoforge", inventory.loader)
            assertEquals(device, requireNotNull(em.find(ClientInstance::class.java, instance)).deviceId)
            assertEquals("Mapped", requireNotNull(em.find(ClientInstance::class.java, instance)).name)
            val mod = requireNotNull(em.find(ClientInstanceMod::class.java, ClientInstanceModId(instance, hashB)))
            assertEquals(listOf("b.jar", "proj", "ver", true), listOf(mod.fileName, mod.projectId, mod.versionId, mod.managed))
        } finally {
            em.close()
        }
        assertEquals(ClientInstanceModId(instance, hashA), ClientInstanceModId(instance, hashA))
        assertEquals(ClientInstanceModId(instance, hashA).hashCode(), ClientInstanceModId(instance, hashA).hashCode())
        assertNotEquals(ClientInstanceModId(instance, hashA), ClientInstanceModId(instance, hashB))
    }

    /** A second report for the same instance has to wait for the first one, or two reports could interleave their delete-and-insert. */
    @Test fun theInstanceRowIsLockedUntilTheTransactionEnds() {
        val device = device()
        val instance = UUID.randomUUID().toString()
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first =
                pool.submit(
                    Callable {
                        inTx {
                            persistence.registerAndLock(instance, device, "main").also {
                                holding.countDown()
                                release.await(20, TimeUnit.SECONDS)
                            }
                        }
                    }
                )
            assertTrue(holding.await(20, TimeUnit.SECONDS))
            val second = pool.submit(Callable { inTx { persistence.registerAndLock(instance, device, "main") }.also { finished.set(true) } })

            Thread.sleep(1000)
            assertFalse(finished.get(), "the second transaction must wait for the lock")
            release.countDown()
            assertEquals(device, first.get(20, TimeUnit.SECONDS))
            assertEquals(device, second.get(20, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    /** What a report stored is read back per server, ordered by instance name, with the mods grouped per instance. */
    @Test fun storedInventoriesAreReadBackByServerInOrder() {
        val device = device()
        val server = server()
        val zeta = UUID.randomUUID().toString()
        val alpha = UUID.randomUUID().toString()
        val own = ClientModEntry(hashA, "a.jar")
        val installed = ClientModEntry(hashB, "b.jar", "proj", "ver", true)
        inTx { service.report(device, report(zeta, 7, own, installed).copy(serverId = server, instanceName = "Zeta")) }
        inTx { service.report(device, report(alpha, 1, own).copy(serverId = server, instanceName = "Alpha")) }

        assertEquals(listOf("Alpha", "Zeta"), persistence.instancesForServer(server).map { it.name })
        assertEquals(setOf(hashA), persistence.unmanagedHashes(zeta))
        val mods = persistence.modsForServer(server)
        assertEquals(setOf(alpha, zeta), mods.keys)
        assertEquals(installed, mods.getValue(zeta).single { it.sha512 == hashB })
        assertEquals(7L, persistence.sequence(zeta))
        assertNull(persistence.sequence(UUID.randomUUID().toString()))
        assertNotNull(persistence.verifiedAt(zeta))
        assertNull(persistence.verifiedAt(UUID.randomUUID().toString()))
        assertTrue(persistence.serverExists(server))
        assertFalse(persistence.serverExists(UUID.randomUUID().toString()))
    }

    /** Creates a user with one device and returns the device UUID. */
    private fun device(): String {
        val user = UUID.randomUUID().toString()
        val device = UUID.randomUUID().toString()
        db.update("INSERT INTO users (id, username, password_hash, role) VALUES (?,?,?,?)", user, "u-$user", "x", "CLIENT")
        db.update("INSERT INTO client_devices (id, user_id) VALUES (?,?)", user.let { device }, user)
        return device
    }

    /** Builds a report for [instance] with the supplied sequence and mods. */
    private fun report(instance: String, sequence: Long, vararg mods: ClientModEntry) =
        ClientInventoryReport(
            instanceId = instance,
            instanceName = "main",
            minecraftVersion = "1.21.1",
            loader = "neoforge",
            sequence = sequence,
            mods = mods.toList()
        )

    /** Runs the service inside a transaction, as the proxy would in production. */
    private fun <T> inTx(block: () -> T): T =
        org.springframework.transaction.support
            .TransactionTemplate(transactions)
            .execute { block() }!!

    /** The selected personal profile is persisted, and non-UUID profile ids are rejected. */
    @Test fun profileIdIsPersisted() {
        val device = device()
        val instance = UUID.randomUUID().toString()
        val profile = UUID.randomUUID().toString()
        inTx { service.report(device, report(instance, 1, ClientModEntry(hashA, "a.jar")).copy(profileId = profile)) }
        assertEquals(profile, db.queryForObject("SELECT profile_id FROM client_instance_inventory WHERE instance_id = ?", String::class.java, instance))
        assertFailsWith<IllegalArgumentException> { inTx { service.report(device, report(instance, 2, ClientModEntry(hashA, "a.jar")).copy(profileId = "nope")) } }
    }

    /** A first report is stored with its mods and acknowledged. */
    @Test fun storesInventory() {
        val device = device()
        val instance = UUID.randomUUID().toString()
        val ack = inTx { service.report(device, report(instance, 1, ClientModEntry(hashA, "a.jar", "p1", "v1", true))) }
        assertTrue(ack.accepted)
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM client_instance_mods WHERE instance_id = ?", Int::class.java, instance))
    }

    /** Equal sequence is an idempotent retry; lower sequence cannot overwrite newer data. */
    @Test fun retryIsIdempotentAndStaleIsRejected() {
        val device = device()
        val instance = UUID.randomUUID().toString()
        inTx { service.report(device, report(instance, 5, ClientModEntry(hashA, "a.jar"))) }
        assertTrue(inTx { service.report(device, report(instance, 5, ClientModEntry(hashB, "b.jar"))) }.accepted)
        val stale = inTx { service.report(device, report(instance, 4, ClientModEntry(hashB, "b.jar"))) }
        assertFalse(stale.accepted)
        assertEquals(5L, stale.sequence)
        assertEquals(listOf(hashA), db.queryForList("SELECT sha512 FROM client_instance_mods WHERE instance_id = ?", String::class.java, instance))
    }

    /** A newer sequence replaces the previous mod set. */
    @Test fun newerSequenceReplaces() {
        val device = device()
        val instance = UUID.randomUUID().toString()
        inTx { service.report(device, report(instance, 1, ClientModEntry(hashA, "a.jar"))) }
        inTx { service.report(device, report(instance, 2, ClientModEntry(hashB, "b.jar"))) }
        assertEquals(listOf(hashB), db.queryForList("SELECT sha512 FROM client_instance_mods WHERE instance_id = ?", String::class.java, instance))
    }

    /** One device may own several instances independently. */
    @Test fun multipleInstancesPerDevice() {
        val device = device()
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        inTx { service.report(device, report(first, 1, ClientModEntry(hashA, "a.jar"))) }
        inTx { service.report(device, report(second, 1, ClientModEntry(hashB, "b.jar"))) }
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM client_instances WHERE device_id = ?", Int::class.java, device))
    }

    /** Another device cannot read or overwrite an instance it does not own. */
    @Test fun foreignDeviceIsRejected() {
        val owner = device()
        val intruder = device()
        val instance = UUID.randomUUID().toString()
        inTx { service.report(owner, report(instance, 1, ClientModEntry(hashA, "a.jar"))) }
        val failure = assertFailsWith<ResponseStatusException> { inTx { service.report(intruder, report(instance, 9, ClientModEntry(hashB, "b.jar"))) } }
        assertEquals(404, failure.statusCode.value())
    }

    /** Path-like file names and malformed hashes are rejected before persistence. */
    @Test fun invalidEntriesAreRejected() {
        val device = device()
        val instance = UUID.randomUUID().toString()
        assertFailsWith<IllegalArgumentException> { inTx { service.report(device, report(instance, 1, ClientModEntry(hashA, "../evil.jar"))) } }
        assertFailsWith<IllegalArgumentException> { inTx { service.report(device, report(instance, 1, ClientModEntry("short", "a.jar"))) } }
        assertFailsWith<IllegalArgumentException> { inTx { service.report(device, report(instance, 1, ClientModEntry(hashA, "a.jar"), ClientModEntry(hashA, "b.jar"))) } }
    }

    /** Unknown servers are rejected. */
    @Test fun unknownServerIsRejected() {
        val device = device()
        val bad = report(UUID.randomUUID().toString(), 1).copy(serverId = UUID.randomUUID().toString())
        assertFailsWith<ResponseStatusException> { inTx { service.report(device, bad) } }
    }

    /** The reason is cleaned before it is stored (no control characters, one line, 300 characters) and the next report replaces it. */
    @Test fun detailIsSanitizedStoredAndReplaced() {
        val device = device()
        val instance = UUID.randomUUID().toString()
        val dirty = "  Needs\u0000 your\r\naction\t" + "x".repeat(500)
        inTx { service.report(device, report(instance, 1).copy(detail = dirty)) }
        val stored = db.queryForObject("SELECT activity_detail FROM client_instance_inventory WHERE instance_id = ?", String::class.java, instance)!!
        assertEquals(300, stored.length)
        assertTrue(stored.startsWith("Needs your action xxx"), stored)
        assertTrue(stored.none { it.isISOControl() })
        inTx { service.report(device, report(instance, 2)) }
        assertEquals(null, db.queryForObject("SELECT activity_detail FROM client_instance_inventory WHERE instance_id = ?", String::class.java, instance))
        inTx { service.report(device, report(instance, 3).copy(detail = " \u0007 ")) }
        assertEquals(null, db.queryForObject("SELECT activity_detail FROM client_instance_inventory WHERE instance_id = ?", String::class.java, instance))
    }
}
