package de.alexandermora.modsync.server

import com.sun.net.httpserver.HttpServer
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.ModInfo
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.protocol.SnapshotBatch
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.server.suggestion.Advice
import de.alexandermora.modsync.server.suggestion.Suggestions
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val KEY = "fixture-only-advisor-key"
private val EXACT = "3".repeat(128)
private val GONE = "5".repeat(128)
private val FLAKY = "6".repeat(128)

/** One local HTTP server standing in for both Modrinth and the Claude API. */
private object Upstream {
    val searches = CopyOnWriteArrayList<String>()
    val adviceRequests = CopyOnWriteArrayList<Pair<String?, String>>()

    @Volatile var chosen = "mine"

    val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                val request = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
                val unavailable = "query=down" in exchange.requestURI.rawQuery.orEmpty()
                val path = exchange.requestURI.path
                var status = if (unavailable) 503 else 200
                val answer =
                    when {
                        path.endsWith("/messages") -> {
                            adviceRequests += exchange.requestHeaders.getFirst("Authorization") to request
                            val text = JsonPrimitive("""{"slug":"$chosen","reason":"Same mod id"}""")
                            """{"id":"msg_1","type":"message","role":"assistant","model":"claude-haiku-5-5","stop_reason":"end_turn","stop_sequence":null,"content":[{"type":"text","text":$text}],"usage":{"input_tokens":1,"output_tokens":1}}"""
                        }

                        path.endsWith("/version_files") && EXACT in request -> {
                            """{"$EXACT":${validVersion("ver1", "proj1", EXACT)}}"""
                        }

                        path.endsWith("/version_files") && GONE in request -> {
                            """{"$GONE":${validVersion("ver2", "gone", GONE)}}"""
                        }

                        path.endsWith("/version_files") && FLAKY in request -> {
                            """{"$FLAKY":${validVersion("ver3", "flaky", FLAKY)}}"""
                        }

                        path.endsWith("/project/proj1") -> {
                            """{"id":"proj1","slug":"exact-project","title":"Exact project","description":"The very file"}"""
                        }

                        path.endsWith("/project/gone") || path.endsWith("/project/flaky") -> {
                            status = if (path.endsWith("/gone")) 404 else 503
                            """{"error":"not_found"}"""
                        }

                        else -> {
                            searches += URLDecoder.decode(exchange.requestURI.rawQuery.orEmpty(), Charsets.UTF_8)
                            if ("query=odd" in exchange.requestURI.rawQuery.orEmpty()) {
                                """{"hits":[{"slug":"../bad","title":"Bad","description":""}]}"""
                            } else {
                                """{"hits":[{"slug":"other","title":"Other","description":"Not it"},{"slug":"mine","title":"Mine","description":"It"},{"slug":"../bad","title":"Bad","description":""}]}"""
                            }
                        }
                    }.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, answer.size.toLong())
                exchange.responseBody.use { it.write(answer) }
            }
            start()
        }

    private fun validVersion(id: String, project: String, hash: String) =
        """{"id":"$id","project_id":"$project","game_versions":[],"loaders":[],"dependencies":[],
        "files":[{"filename":"p.jar","size":1,"url":"https://cdn.modrinth.com/p.jar","hashes":{"sha512":"$hash"}}]}"""

    val url get() = "http://127.0.0.1:${server.address.port}"
}

/** Points the shared Modrinth client at the stub. */
class StubModrinth {
    @Bean @Primary
    fun stubbedModrinth() = Modrinth(URI("${Upstream.url}/v2/"))
}

/** Verifies Modrinth suggestions and the Claude advisor through the dashboard API against a running server and MariaDB. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SuggestionIntegrationTest {
    private val database = SharedMariaDb.forClass(SuggestionIntegrationTest::class.java)

    private val state: Path = Files.createTempDirectory("modsync-suggestion-test")
    private lateinit var context: ConfigurableApplicationContext
    private lateinit var db: JdbcTemplate
    private lateinit var admin: TestBrowser

    @BeforeAll fun start() {
        val passwordFile = state.resolve("bootstrap-password")
        Files.writeString(passwordFile, "fixture-only-bootstrap-password")
        context = boot(maintenance = false)
        db = context.getBean(JdbcTemplate::class.java)
        admin = signedIn(context)
    }

    private fun boot(maintenance: Boolean) =
        SpringApplicationBuilder(ServerApplication::class.java, StubModrinth::class.java).run(
            "--server.port=0",
            "--server.servlet.session.cookie.secure=false",
            "--spring.datasource.url=${database.jdbcUrl}",
            "--spring.datasource.username=${database.username}",
            "--spring.datasource.password=${database.password}",
            "--modsync.bootstrap-password-file=${state.resolve("bootstrap-password")}",
            "--modsync.maintenance=$maintenance",
            "--modsync.ai.api-key=$KEY",
            "--modsync.ai.base-url=${Upstream.url}",
            "--modsync.ai.daily-limit=2"
        )

    private fun signedIn(running: ConfigurableApplicationContext) =
        TestBrowser("http://127.0.0.1:${requireNotNull((running as WebServerApplicationContext).webServer).port}")
            .apply { signIn("admin", "fixture-only-bootstrap-password") }

    @AfterAll fun stop() {
        context.close()
        state.toFile().deleteRecursively()
        Upstream.server.stop(0)
    }

    private fun jar(hash: Char) =
        ModEntry("mine-$hash.jar", hash.toString().repeat(128), 10, listOf("mine"), mods = listOf(ModInfo("mine", "1.0")), metadata = mapOf("META-INF/neoforge.mods.toml" to "authors=\"fixture\""))

    private fun server(vararg entries: ModEntry): String {
        val host = UUID.randomUUID().toString()
        val server = UUID.randomUUID().toString()
        val scan = UUID.randomUUID().toString()
        val now = Timestamp.from(Instant.now())
        db.update("INSERT INTO minecraft_hosts (id, name) VALUES (?,?)", host, host)
        db.update("INSERT INTO scanner_agents (id, host_id, created_at) VALUES (?,?,?)", server, host, now)
        db.update("INSERT INTO minecraft_servers (id, name, minecraft_version, loader, publication_policy) VALUES (?,?,?,?,?)", server, server, "1.21.1", "neoforge", "MANUAL")
        db.update(
            "INSERT INTO inventory_snapshots (id, server_id, agent_id, generation, sequence, digest, entry_count, scanned_at, committed_at, payload) VALUES (?,?,?,?,?,?,?,?,?,?)",
            scan,
            server,
            server,
            0,
            1,
            "1".repeat(128),
            entries.size,
            now,
            now,
            "{}"
        )
        db.update("INSERT INTO inventory_entries (snapshot_id, batch_index, payload) VALUES (?,?,?)", scan, 0, wire.encodeToString(SnapshotBatch(0, entries.toList())))
        db.update("UPDATE minecraft_servers SET snapshot_id = ? WHERE id = ?", scan, server)
        return server
    }

    private fun path(server: String, entry: ModEntry) = "/ui/api/servers/$server/entries/${entry.sha512}/suggestions"

    private fun count(table: String) = db.queryForObject("SELECT COUNT(*) FROM $table", Int::class.java)

    @Test fun suggestsProjectsAndAsksClaudeOnlyOnRequestWithoutChangingAnything() {
        val first = jar('a')
        val second = jar('b')
        val third = jar('c')
        val server = server(first, second, third)
        val before = listOf("classification_overrides", "manifest_revisions", "publication_history", "public_mod_identity").map(::count)

        val found = admin.call("GET", path(server, first))
        assertEquals(200, found.statusCode(), found.body())
        val suggestions = wire.decodeFromString<Suggestions>(found.body())
        assertEquals(listOf("mine", "other"), suggestions.candidates.map { it.slug })
        assertEquals(listOf(true, false), suggestions.candidates.map { it.matchesModId })
        assertEquals(listOf(false, false), suggestions.candidates.map { it.exactFile })
        assertEquals("https://modrinth.com/mod/mine", suggestions.candidates.first().url)
        assertTrue(suggestions.advisorEnabled)
        assertTrue(Upstream.searches.any { "query=mine" in it && "versions:1.21.1" in it && "categories:neoforge" in it && "project_type:mod" in it }, "${Upstream.searches}")
        assertEquals(0, Upstream.adviceRequests.size, "searching must not call Claude")

        val advised = admin.call("POST", "${path(server, first)}/advice")
        assertEquals(200, advised.statusCode(), advised.body())
        assertEquals(Advice("mine", "Same mod id"), wire.decodeFromString<Advice>(advised.body()))
        assertFalse(KEY in advised.body() + found.body())
        val (key, sent) = Upstream.adviceRequests.single()
        assertEquals("Bearer $KEY", key)
        assertTrue("mine-a.jar" in sent && "authors=" in sent && "claude-haiku-5-5" in sent, sent)
        assertFalse("\"fallbacks\"" in sent, "the default model has no server-side fallback: $sent")
        assertFalse("\"tools\"" in sent, sent)
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM audit_events WHERE action = 'suggestion-advised'", Int::class.java))

        assertEquals(advised.body(), admin.call("POST", "${path(server, first)}/advice").body())
        assertEquals(1, Upstream.adviceRequests.size, "a remembered answer costs nothing")

        Upstream.chosen = "invented"
        val invented = admin.call("POST", "${path(server, second)}/advice")
        assertEquals(null, wire.decodeFromString<Advice>(invented.body()).slug, invented.body())

        val limited = admin.call("POST", "${path(server, third)}/advice")
        assertEquals(429, limited.statusCode(), limited.body())
        assertEquals(2, Upstream.adviceRequests.size)

        assertEquals(before, listOf("classification_overrides", "manifest_revisions", "publication_history", "public_mod_identity").map(::count))
    }

    @Test fun searchesByFileNameWhenTheJarDeclaresNoModId() {
        val bare = ModEntry("fancy-thing-1.2.3.jar", "7".repeat(128), 10, emptyList())
        val found = admin.call("GET", path(server(bare), bare))
        assertEquals(200, found.statusCode(), found.body())
        assertTrue(Upstream.searches.any { "query=fancy-thing&" in it }, "${Upstream.searches}")
    }

    @Test fun searchesByFileNameWhenTheModIdsFindNothing() {
        val local = jar('4').copy(modIds = listOf("odd"))
        val found = admin.call("GET", path(server(local), local))
        assertEquals(200, found.statusCode(), found.body())
        assertEquals(listOf("other", "mine"), wire.decodeFromString<Suggestions>(found.body()).candidates.map { it.slug })
    }

    @Test fun namesTheProjectOfAFileModrinthKnowsWithoutSearchingOrAskingClaude() {
        val known = jar('3')
        val server = server(known)
        val searched = Upstream.searches.size
        val asked = Upstream.adviceRequests.size
        val advisedBefore = count("audit_events WHERE action = 'suggestion-advised'")

        val found = admin.call("GET", path(server, known))
        assertEquals(200, found.statusCode(), found.body())
        val candidates = wire.decodeFromString<Suggestions>(found.body()).candidates
        assertEquals(listOf("exact-project"), candidates.map { it.slug })
        assertEquals(listOf(true), candidates.map { it.exactFile })
        assertEquals("https://modrinth.com/mod/exact-project", candidates.single().url)
        assertEquals(searched, Upstream.searches.size, "an exact match needs no search")

        val advised = admin.call("POST", "${path(server, known)}/advice")
        assertEquals(200, advised.statusCode(), advised.body())
        assertEquals("exact-project", wire.decodeFromString<Advice>(advised.body()).slug)
        assertEquals(asked, Upstream.adviceRequests.size, "nothing to guess, nothing billed")
        assertEquals(advisedBefore, count("audit_events WHERE action = 'suggestion-advised'"))
    }

    @Test fun searchesInsteadWhenTheIdentifiedProjectCannotBeRead() {
        // The project of an identified file answers 404, or keeps failing: neither may turn into a 500.
        val gone = jar('5')
        val flaky = jar('6')
        val server = server(gone, flaky)
        for (file in listOf(gone, flaky)) {
            val found = admin.call("GET", path(server, file))
            assertEquals(200, found.statusCode(), found.body())
            val candidates = wire.decodeFromString<Suggestions>(found.body()).candidates
            assertEquals(listOf("mine", "other"), candidates.map { it.slug })
            assertEquals(listOf(false, false), candidates.map { it.exactFile })
        }
    }

    @Test fun keepsTheResultsOfTheSearchesThatWorked() {
        val partly = jar('8').copy(modIds = listOf("down", "mine"))
        val wholly = jar('9').copy(modIds = listOf("down-too"))
        val unusable = jar('1').copy(modIds = listOf("down", "odd"))
        val server = server(partly, wholly, unusable)
        val found = admin.call("GET", path(server, partly))
        assertEquals(200, found.statusCode(), found.body())
        assertEquals(listOf("mine", "other"), wire.decodeFromString<Suggestions>(found.body()).candidates.map { it.slug })
        val failed = admin.call("GET", path(server, wholly))
        assertEquals(503, failed.statusCode(), failed.body())
        assertTrue("MODRINTH_UNAVAILABLE" in failed.body(), failed.body())
        assertEquals(503, admin.call("GET", path(server, unusable)).statusCode(), "no usable hit is not 'no such project'")
    }

    @Test fun refusesAdviceDuringMaintenance() {
        val file = jar('0')
        val server = server(file)
        boot(maintenance = true).use { frozen ->
            val sent = Upstream.adviceRequests.size
            val refused = signedIn(frozen).call("POST", "${path(server, file)}/advice")
            assertEquals(409, refused.statusCode(), refused.body())
            assertEquals(sent, Upstream.adviceRequests.size)
        }
    }

    @Test fun refusesFilesThatNeedNoSuggestion() {
        val verified = jar('d')
        val mine = jar('e')
        val server = server(verified, mine)
        db.update(
            "INSERT INTO public_mod_identity (sha512, server_id, project_id, version_id, classification, provenance, artifact, verified_at) VALUES (?,?,?,?,?,?,?,?)",
            verified.sha512,
            server,
            "proj",
            "ver",
            "SERVER_ONLY",
            "test",
            "{}",
            Timestamp.from(Instant.now())
        )
        assertEquals(409, admin.call("GET", path(server, verified)).statusCode())
        assertEquals(409, admin.call("POST", "${path(server, verified)}/advice").statusCode())
        val registered = admin.call("POST", "/ui/api/user-created-mods", """{"serverId":"$server","sha512":"${mine.sha512}","displayName":"Mine"}""")
        assertEquals(200, registered.statusCode(), registered.body())
        assertEquals(409, admin.call("GET", path(server, mine)).statusCode())
        assertEquals(404, admin.call("GET", path(server, jar('f'))).statusCode())
    }
}
