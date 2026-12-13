package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.PersonalProfile
import de.alexandermora.modsync.protocol.Credentials
import de.alexandermora.modsync.protocol.Login
import de.alexandermora.modsync.protocol.wire
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ServerStartupIntegrationTest {
    private val database = SharedMariaDb.forClass(ServerStartupIntegrationTest::class.java)

    @TempDir lateinit var state: Path

    @Test fun `a start after the first one creates no second administrator and needs no password file`() {
        val password = state.resolve("bootstrap-password")
        Files.writeString(password, "fixture-only-bootstrap-password")

        fun start(file: String) =
            SpringApplicationBuilder(ServerApplication::class.java).run(
                "--server.port=0",
                "--spring.datasource.url=${database.jdbcUrl}",
                "--spring.datasource.username=${database.username}",
                "--spring.datasource.password=${database.password}",
                "--modsync.bootstrap-password-file=$file"
            )
        start("$password").close()
        start("").use { context ->
            val db = context.getBean(JdbcTemplate::class.java)
            assertEquals(1L, db.queryForObject("SELECT COUNT(*) FROM users WHERE username='admin'", Long::class.java))
            assertEquals(1L, db.queryForObject("SELECT COUNT(*) FROM system_settings WHERE name='control_plane_id'", Long::class.java))
        }
    }

    @Test fun `fresh backend runs Flyway before bootstrap`() {
        val password = state.resolve("bootstrap-password")
        Files.writeString(password, "fixture-only-bootstrap-password")
        SpringApplicationBuilder(ServerApplication::class.java)
            .run(
                "--server.port=0",
                "--spring.datasource.url=${database.jdbcUrl}",
                "--spring.datasource.username=${database.username}",
                "--spring.datasource.password=${database.password}",
                "--modsync.bootstrap-password-file=$password"
            ).use { context ->
                val db = context.getBean(JdbcTemplate::class.java)
                assertEquals(1L, db.queryForObject("SELECT COUNT(*) FROM users WHERE username='admin'", Long::class.java))
                assertEquals(1L, db.queryForObject("SELECT COUNT(*) FROM system_settings WHERE name='control_plane_id'", Long::class.java))
                assertTrue(
                    context
                        .getBean(Flyway::class.java)
                        .info()
                        .applied()
                        .isNotEmpty()
                )
                val base = "http://127.0.0.1:${requireNotNull((context as WebServerApplicationContext).webServer).port}/api/v1"
                val http = HttpClient.newHttpClient()

                fun request(path: String, method: String, body: String, token: String? = null): String {
                    val builder =
                        HttpRequest
                            .newBuilder(URI("$base/$path"))
                            .header("Content-Type", "application/json")
                            .header("X-ModSync-Protocol", "1")
                            .header("X-ModSync-Version", "0.2.0")
                            .method(method, HttpRequest.BodyPublishers.ofString(body))
                    if (token != null) builder.header("Authorization", "Bearer $token")
                    val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
                    assertEquals(200, response.statusCode(), "$method $path")
                    assertTrue(response.body().isNotBlank(), "$method $path returned an empty body")
                    return response.body()
                }
                val credentials = wire.decodeFromString<Credentials>(request("auth/login", "POST", wire.encodeToString(Login("admin", "fixture-only-bootstrap-password", UUID.randomUUID().toString()))))
                val profile = PersonalProfile(UUID.randomUUID().toString(), "Response regression", emptyList())
                val saved = wire.decodeFromString<PersonalProfile>(request("personal/${profile.id}", "PUT", wire.encodeToString(profile), credentials.token))
                assertEquals(profile, saved)
                assertTrue(request("info", "GET", "").contains("\"protocol\":1"), "defaults must be encoded by the wire format")
            }
    }
}
