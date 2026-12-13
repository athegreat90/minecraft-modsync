package de.alexandermora.modsync.server

import de.alexandermora.modsync.curseforge.CurseForge
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.server.agent.ScannerAgentRepository
import de.alexandermora.modsync.server.auth.ClientDeviceRepository
import de.alexandermora.modsync.server.config.CurseForgeProvider
import de.alexandermora.modsync.server.inventory.MinecraftServerRepository
import de.alexandermora.modsync.server.observability.Observability
import de.alexandermora.modsync.server.usercreated.UserCreatedRepository
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean
import org.springframework.orm.jpa.SharedEntityManagerCreator
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The inventory health gauges against a real database: what each one counts and what it leaves out. */
class ObservabilityGaugesTest {
    private val database = SharedMariaDb.forClass(ObservabilityGaugesTest::class.java)
    private lateinit var db: JdbcTemplate
    private lateinit var factory: JpaRepositoryFactory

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
        factory = JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(emf.`object`!!))
        db = JdbcTemplate(source)
        listOf("user_created_mods", "minecraft_servers", "client_devices", "users", "scanner_agents", "minecraft_hosts").forEach { db.update("DELETE FROM $it") }
    }

    private fun gauge(meters: SimpleMeterRegistry, name: String) = meters.get(name).gauge().value()

    private fun server(inventoryAgo: String?) =
        db.update(
            "INSERT INTO minecraft_servers (id, name, minecraft_version, loader, inventory_at) VALUES (?,?,?,?," +
                (inventoryAgo?.let { "CURRENT_TIMESTAMP(6) - INTERVAL $it" } ?: "NULL") + ")",
            UUID.randomUUID().toString(),
            "s",
            "1.21.1",
            "neoforge"
        )

    @Test fun gaugesCountWhatIsActiveAndAgeTheOldestInventory() {
        val host = UUID.randomUUID().toString()
        db.update("INSERT INTO minecraft_hosts (id, name) VALUES (?,?)", host, "h")
        listOf(false, true, false).forEach { db.update("INSERT INTO scanner_agents (id, host_id, revoked, created_at) VALUES (?,?,?,CURRENT_TIMESTAMP(6))", UUID.randomUUID().toString(), host, it) }
        val user = UUID.randomUUID().toString()
        db.update("INSERT INTO users (id, username, password_hash, role) VALUES (?,?,?,?)", user, "u", "x", "CLIENT")
        listOf(false, true).forEach { db.update("INSERT INTO client_devices (id, user_id, revoked) VALUES (?,?,?)", UUID.randomUUID().toString(), user, it) }
        server("10 MINUTE")
        server("20 MINUTE")
        server(null)
        listOf(true, true, false).forEach {
            db.update(
                "INSERT INTO user_created_mods (scope_key, identity_key, loader, display_name, enabled, created_by, updated_by, created_at, updated_at) " +
                    "VALUES ('global', ?, 'neoforge', 'm', ?, 'a', 'a', CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))",
                UUID
                    .randomUUID()
                    .toString()
                    .replace("-", "")
                    .padEnd(64, '0'),
                it
            )
        }
        val meters = SimpleMeterRegistry()

        observability(meters).refresh()

        assertEquals(2.0, gauge(meters, "modsync.agents.registered"))
        assertEquals(1.0, gauge(meters, "modsync.devices.registered"))
        assertEquals(2.0, gauge(meters, "modsync.inventory.stale"), "older than 15 minutes, or never reported")
        assertEquals(2.0, gauge(meters, "modsync.usercreated.registered"))
        val age = gauge(meters, "modsync.inventory.oldest.age.seconds")
        assertTrue(age in 1200.0..1260.0, "the oldest reported inventory is 20 minutes old, was $age")
    }

    @Test fun anEmptyDatabaseReportsZeroEverywhere() {
        val meters = SimpleMeterRegistry()

        observability(meters).refresh()

        listOf("modsync.agents.registered", "modsync.devices.registered", "modsync.inventory.stale", "modsync.usercreated.registered", "modsync.inventory.oldest.age.seconds")
            .forEach { assertEquals(0.0, gauge(meters, it), it) }
    }

    private fun observability(meters: SimpleMeterRegistry) =
        Observability(
            factory.getRepository(ScannerAgentRepository::class.java),
            factory.getRepository(ClientDeviceRepository::class.java),
            factory.getRepository(MinecraftServerRepository::class.java),
            factory.getRepository(UserCreatedRepository::class.java),
            meters,
            Modrinth(),
            CurseForgeProvider(CurseForge("fixture-only-key"))
        )
}
