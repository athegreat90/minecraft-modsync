package de.alexandermora.modsync.server

import de.alexandermora.modsync.protocol.ServerRegistration
import de.alexandermora.modsync.protocol.UserRegistration
import de.alexandermora.modsync.server.auth.AuthService
import de.alexandermora.modsync.server.inventory.InventoryService
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Mod update API against the real application and database: migration, session, CSRF and error statuses. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ModUpdateIntegrationTest {
    private val database = SharedMariaDb.forClass(ModUpdateIntegrationTest::class.java)
    private val state: Path = Files.createTempDirectory("modsync-modupdate-test")
    private lateinit var context: ConfigurableApplicationContext
    private lateinit var base: String
    private lateinit var server: String
    private val adminPassword = "fixture-only-bootstrap-password"

    @BeforeAll fun start() {
        val passwordFile = state.resolve("bootstrap-password")
        Files.writeString(passwordFile, adminPassword)
        context =
            SpringApplicationBuilder(ServerApplication::class.java).run(
                "--server.port=0",
                "--server.servlet.session.cookie.secure=false",
                "--spring.datasource.url=${database.jdbcUrl}",
                "--spring.datasource.username=${database.username}",
                "--spring.datasource.password=${database.password}",
                "--modsync.bootstrap-password-file=$passwordFile",
                "--modsync.maintenance=false"
            )
        base = "http://127.0.0.1:${requireNotNull((context as WebServerApplicationContext).webServer).port}"
        server = context.getBean(InventoryService::class.java).registerServer("test", ServerRegistration("updates", "1.21.1"))
    }

    @AfterAll fun stop() {
        context.close()
        state.toFile().deleteRecursively()
    }

    private fun signedIn(): Pair<TestBrowser, String> {
        val browser = TestBrowser(base)
        browser.signIn("admin", adminPassword)
        browser.json("GET", "/ui/api/session")
        return browser to requireNotNull(browser.cookie("XSRF-TOKEN"))
    }

    @Test fun anonymousCallsAreUnauthorized() {
        assertEquals(401, TestBrowser(base).json("GET", "/ui/api/servers/$server/mod-updates").statusCode())
    }

    @Test fun aServerWithoutACheckHasNoResults() {
        val (browser, _) = signedIn()

        val response = browser.json("GET", "/ui/api/servers/$server/mod-updates")

        assertEquals(200, response.statusCode())
        assertTrue(response.body().contains("\"entries\":[]"), response.body())
        assertEquals(404, browser.json("GET", "/ui/api/servers/${UUID.randomUUID()}/mod-updates").statusCode())
    }

    @Test fun aCheckNeedsTheCsrfTokenAndAnInventory() {
        val (browser, token) = signedIn()
        val path = "/ui/api/servers/$server/mod-updates/check"

        assertEquals(403, browser.json("POST", path, "{}").statusCode())
        assertEquals(409, browser.json("POST", path, "{}", xsrf = token).statusCode())
    }

    @Test fun onlyAdministratorsMayUseTheUpdateApi() {
        val name = "player" + UUID.randomUUID().toString().take(8)
        val password = "a-sufficiently-long-password"
        context.getBean(AuthService::class.java).createUser("test", UserRegistration(name, password))
        val client = TestBrowser(base)
        client.signIn(name, password)
        val root = "/ui/api/servers/$server/mod-updates"
        val job = UUID.randomUUID()

        val reads = listOf(root, "$root/jobs")
        val writes =
            listOf(
                "POST" to "$root/check",
                "POST" to "$root/plans",
                "PUT" to "$root/enabled",
                "POST" to "$root/jobs",
                "POST" to "$root/jobs/$job/rollback",
                "POST" to "$root/jobs/$job/cancel",
                "POST" to "$root/jobs/$job/close"
            )

        reads.forEach { assertEquals(403, client.call("GET", it).statusCode(), it) }
        writes.forEach { (method, path) -> assertEquals(403, client.call(method, path, "{}").statusCode(), path) }
    }
}
