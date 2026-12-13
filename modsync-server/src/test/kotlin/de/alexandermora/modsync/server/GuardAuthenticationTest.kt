package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.sha512
import de.alexandermora.modsync.server.agent.ScannerAgentRepository
import de.alexandermora.modsync.server.auth.ClientDeviceRepository
import de.alexandermora.modsync.server.auth.CredentialRepository
import de.alexandermora.modsync.server.auth.Guard
import jakarta.servlet.FilterChain
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean
import org.springframework.orm.jpa.SharedEntityManagerCreator
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter
import org.springframework.security.core.context.SecurityContextHolder
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which bearer tokens the request guard authenticates, against a real database. */
class GuardAuthenticationTest {
    private val database = SharedMariaDb.forClass(GuardAuthenticationTest::class.java)
    private lateinit var db: JdbcTemplate
    private lateinit var guard: Guard

    @BeforeEach fun prepare() {
        val source = DriverManagerDataSource(database.jdbcUrl, database.username, database.password)
        Flyway
            .configure()
            .dataSource(source)
            .load()
            .migrate()
        db = JdbcTemplate(source)
        listOf("credentials", "client_devices", "users", "scanner_agents", "minecraft_hosts").forEach { db.update("DELETE FROM $it") }
        val emf =
            LocalContainerEntityManagerFactoryBean().apply {
                dataSource = source
                setPackagesToScan("de.alexandermora.modsync.server")
                jpaVendorAdapter = HibernateJpaVendorAdapter()
                setJpaPropertyMap(mapOf("hibernate.type.preferred_instant_jdbc_type" to "TIMESTAMP"))
                afterPropertiesSet()
            }
        val factory = JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(emf.`object`!!))
        guard =
            Guard(
                factory.getRepository(CredentialRepository::class.java),
                factory.getRepository(ScannerAgentRepository::class.java),
                factory.getRepository(ClientDeviceRepository::class.java),
                false
            )
    }

    @AfterEach fun clear() = SecurityContextHolder.clearContext()

    private fun credential(
        subject: String,
        role: String,
        device: String? = null,
        kind: String = "access",
        expires: Instant = Instant.now().plusSeconds(3600)
    ): String {
        val token = UUID.randomUUID().toString()
        db.update(
            "INSERT INTO credentials (token_hash, subject_id, role, device_id, expires_at, kind) VALUES (?,?,?,?,?,?)",
            sha512(token.toByteArray()),
            subject,
            role,
            device,
            Timestamp.from(expires),
            kind
        )
        return token
    }

    private fun agent(revoked: Boolean = false): String {
        val host = UUID.randomUUID().toString()
        db.update("INSERT INTO minecraft_hosts (id, name) VALUES (?,?)", host, "h")
        val id = UUID.randomUUID().toString()
        db.update("INSERT INTO scanner_agents (id, host_id, revoked, created_at) VALUES (?,?,?,CURRENT_TIMESTAMP(6))", id, host, revoked)
        return id
    }

    private fun device(
        enabled: Boolean = true,
        revoked: Boolean = false
    ): Pair<String, String> {
        val user = UUID.randomUUID().toString()
        db.update("INSERT INTO users (id, username, password_hash, role, enabled) VALUES (?,?,?,?,?)", user, "u-$user", "x", "CLIENT", enabled)
        val device = UUID.randomUUID().toString()
        db.update("INSERT INTO client_devices (id, user_id, revoked) VALUES (?,?,?)", device, user, revoked)
        return user to device
    }

    /** What the request saw as its authenticated principal and device, or null for an anonymous request. */
    private fun authenticate(token: String?): Pair<String, String?>? {
        SecurityContextHolder.clearContext()
        var seen: Pair<String, String?>? = null
        val request = MockHttpServletRequest("GET", "/anything")
        token?.let { request.addHeader("Authorization", "Bearer $it") }
        val chain =
            FilterChain { req, _ ->
                SecurityContextHolder.getContext().authentication?.let {
                    seen = "${it.name}:${it.authorities.first().authority}" to (req as MockHttpServletRequest).getAttribute("deviceId") as String?
                }
            }
        guard.doFilter(request, MockHttpServletResponse(), chain)
        return seen
    }

    @Test fun anAgentTokenAuthenticatesUntilTheAgentIsRevoked() {
        val live = agent()
        val revoked = agent(revoked = true)

        assertEquals("$live:ROLE_AGENT" to null, authenticate(credential(live, "AGENT")))
        assertNull(authenticate(credential(revoked, "AGENT")))
        assertNull(authenticate(credential(UUID.randomUUID().toString(), "AGENT")), "an agent that does not exist")
    }

    @Test fun aClientTokenNeedsALiveDeviceOfAnEnabledUser() {
        val (user, device) = device()
        val (disabledUser, disabledDevice) = device(enabled = false)
        val (revokedUser, revokedDevice) = device(revoked = true)

        assertEquals("$user:ROLE_CLIENT" to device, authenticate(credential(user, "CLIENT", device)))
        assertNull(authenticate(credential(disabledUser, "CLIENT", disabledDevice)), "the user is disabled")
        assertNull(authenticate(credential(revokedUser, "CLIENT", revokedDevice)), "the device is revoked")
        assertNull(authenticate(credential(user, "CLIENT")), "a client token without a device")
        assertNull(authenticate(credential(user, "CLIENT", UUID.randomUUID().toString())), "an unknown device")
    }

    @Test fun onlyAnUnexpiredAccessTokenIsAccepted() {
        val id = agent()

        assertNull(authenticate(credential(id, "AGENT", expires = Instant.now().minusSeconds(1))), "expired")
        assertNull(authenticate(credential(id, "AGENT", kind = "refresh")), "a refresh token is not an access token")
        assertNull(authenticate(UUID.randomUUID().toString()), "an unknown token")
        assertNull(authenticate(null), "no token")
    }
}
