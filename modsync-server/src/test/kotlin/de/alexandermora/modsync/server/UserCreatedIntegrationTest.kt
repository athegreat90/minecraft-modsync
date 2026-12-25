package de.alexandermora.modsync.server

import com.sun.net.httpserver.HttpServer
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.ModInfo
import de.alexandermora.modsync.domain.PublicationPolicy
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.protocol.SnapshotBatch
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.server.manifest.ManifestService
import de.alexandermora.modsync.server.publication.AutoPublicationService
import de.alexandermora.modsync.server.usercreated.UserCreatedMod
import de.alexandermora.modsync.server.usercreated.UserCreatedService
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.config.BeanDefinitionCustomizer
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.function.Supplier
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Verifies the user-created registry through its dashboard API against a running server and MariaDB; only Modrinth is a local stand-in. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserCreatedIntegrationTest {
    private val database = SharedMariaDb.forClass(UserCreatedIntegrationTest::class.java)

    private val state: Path = Files.createTempDirectory("modsync-usercreated-test")
    private lateinit var context: ConfigurableApplicationContext
    private lateinit var db: JdbcTemplate
    private lateinit var admin: TestBrowser
    private lateinit var base: String
    private val adminPassword = "fixture-only-bootstrap-password"

    /** The hashes named by each identification request the Modrinth stand-in received. */
    private val lookups = ConcurrentLinkedQueue<List<String>>()

    /** A loopback Modrinth that answers every identification with a confirmed omission. */
    private val upstream: HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val identification = exchange.requestMethod == "POST" && exchange.requestURI.path == "/version_files"
                if (identification) {
                    val request = Json.parseToJsonElement(exchange.requestBody.readAllBytes().decodeToString()).jsonObject
                    lookups.add(request.getValue("hashes").jsonArray.map { it.jsonPrimitive.content })
                }
                val answer = "{}".toByteArray()
                exchange.sendResponseHeaders(if (identification) 200 else 404, answer.size.toLong())
                exchange.responseBody.use { it.write(answer) }
            }
            start()
        }

    @BeforeAll fun start() {
        val passwordFile = state.resolve("bootstrap-password")
        Files.writeString(passwordFile, adminPassword)
        val modrinth = Modrinth(URI("http://127.0.0.1:${upstream.address.port}/"))
        context =
            SpringApplicationBuilder(ServerApplication::class.java)
                .initializers(
                    ApplicationContextInitializer<GenericApplicationContext> { ctx ->
                        ctx.registerBean("isolatedModrinth", Modrinth::class.java, Supplier { modrinth }, BeanDefinitionCustomizer { it.isPrimary = true })
                    }
                ).run(
                    "--server.port=0",
                    "--server.servlet.session.cookie.secure=false",
                    "--spring.datasource.url=${database.jdbcUrl}",
                    "--spring.datasource.username=${database.username}",
                    "--spring.datasource.password=${database.password}",
                    "--modsync.bootstrap-password-file=$passwordFile",
                    "--modsync.maintenance=false"
                )
        base = "http://127.0.0.1:${requireNotNull((context as WebServerApplicationContext).webServer).port}"
        db = context.getBean(JdbcTemplate::class.java)
        admin = TestBrowser(base)
        admin.signIn("admin", adminPassword)
    }

    @AfterAll fun stop() {
        try {
            if (::context.isInitialized) context.close()
        } finally {
            upstream.stop(0)
            state.toFile().deleteRecursively()
        }
    }

    private fun jar(hash: Char, vararg ids: String, name: String = "${ids.first()}-1.jar") =
        ModEntry(name, hash.toString().repeat(128), 10, ids.toList(), mods = ids.map { ModInfo(it, "1.0", "[1.21.1]") })

    private fun server(): String {
        val host = UUID.randomUUID().toString()
        val server = UUID.randomUUID().toString()
        db.update("INSERT INTO minecraft_hosts (id, name) VALUES (?,?)", host, host)
        db.update("INSERT INTO scanner_agents (id, host_id, created_at) VALUES (?,?,?)", server, host, Timestamp.from(Instant.now()))
        db.update(
            "INSERT INTO minecraft_servers (id, name, minecraft_version, loader, publication_policy) VALUES (?,?,?,?,?)",
            server,
            server,
            "1.21.1",
            "neoforge",
            PublicationPolicy.TRUSTED_AUTO.name
        )
        return server
    }

    private fun accept(server: String, sequence: Int, vararg entries: ModEntry): String {
        val scan = UUID.randomUUID().toString()
        val now = Timestamp.from(Instant.now())
        db.update(
            "INSERT INTO inventory_snapshots (id, server_id, agent_id, generation, sequence, digest, entry_count, scanned_at, committed_at, payload) VALUES (?,?,?,?,?,?,?,?,?,?)",
            scan,
            server,
            server,
            0,
            sequence,
            sequence.toString().repeat(128).take(128),
            entries.size,
            now,
            now,
            "{}"
        )
        db.update("INSERT INTO inventory_entries (snapshot_id, batch_index, payload) VALUES (?,?,?)", scan, 0, wire.encodeToString(SnapshotBatch(0, entries.toList())))
        db.update("UPDATE minecraft_servers SET snapshot_id = ? WHERE id = ?", scan, server)
        return scan
    }

    private fun register(server: String, entry: ModEntry, extra: String = "") =
        admin.call("POST", "/ui/api/user-created-mods", """{"serverId":"$server","sha512":"${entry.sha512}","displayName":"Mine"$extra}""")

    private fun approvals(server: String, entry: ModEntry): List<String?> =
        db.queryForList("SELECT classification FROM classification_overrides WHERE server_id = ? AND sha512 = ?", String::class.java, server, entry.sha512)

    private fun awaitRevision(server: String, revision: Long) {
        repeat(100) {
            if (db.queryForObject("SELECT revision FROM minecraft_servers WHERE id = ?", Long::class.java, server) == revision) return
            Thread.sleep(100)
        }
        error("revision $revision was not published")
    }

    private fun awaitOutcome(server: String): String {
        repeat(100) {
            db.queryForList("SELECT outcome FROM publication_history WHERE server_id = ? ORDER BY id DESC LIMIT 1", String::class.java, server).firstOrNull()?.let { return it }
            Thread.sleep(100)
        }
        error("no publication outcome")
    }

    @Test fun aRegisteredModIsPublishedWithoutExternalLookupAndSurvivesARebuild() {
        val server = server()
        val first = jar('a', "mine")
        accept(server, 1, first)

        val created = register(server, first, ""","classification":"BOTH_REQUIRED"""")
        assertEquals(200, created.statusCode(), created.body())
        val mod = wire.decodeFromString<UserCreatedMod>(created.body())
        assertEquals(listOf("mine"), mod.modIds)
        assertEquals("PUBLISHED", awaitOutcome(server))

        val rebuilt = jar('b', "mine", name = "renamed-2.jar")
        val scan = accept(server, 2, rebuilt)
        assertEquals("PUBLISHED", context.getBean(AutoPublicationService::class.java).evaluate(scan))

        val artifact =
            context
                .getBean(ManifestService::class.java)
                .manifest(server, null)
                .artifacts
                .single()
        assertEquals("user-created:${mod.id}", artifact.projectId)
        assertEquals(rebuilt.sha512, artifact.sha512)
        assertEquals(null, artifact.url)
        assertEquals(rebuilt.sha512, context.getBean(UserCreatedService::class.java).get(mod.id).lastSeenSha512)
        assertTrue(lookups.none { first.sha512 in it || rebuilt.sha512 in it })
    }

    @Test fun registrationIsIdempotentGuardsModIdsAndCanBeDisabledAndRemoved() {
        val server = server()
        val mine = jar('c', "solo")
        val overlapping = jar('d', "solo", "extra")
        accept(server, 1, mine, overlapping)
        val registry = context.getBean(UserCreatedService::class.java)

        val mod = wire.decodeFromString<UserCreatedMod>(register(server, mine).body())
        assertEquals("REVIEW_REQUIRED", awaitOutcome(server))
        // Only the unregistered file is looked up; the registered file's private hash never leaves the server.
        assertEquals(setOf(listOf(overlapping.sha512)), lookups.filter { overlapping.sha512 in it }.toSet())
        assertTrue(lookups.none { mine.sha512 in it })
        assertEquals(mod.id, wire.decodeFromString<UserCreatedMod>(register(server, mine).body()).id)
        val overlap = register(server, overlapping)
        assertEquals(409, overlap.statusCode(), overlap.body())
        assertEquals(409, register(server, jar('e', "absent")).statusCode())
        assertEquals(setOf(mine.sha512), registry.match(server, listOf(mine, overlapping)).keys)

        val listed = admin.call("GET", "/ui/api/user-created-mods?q=solo&server=$server")
        assertTrue("\"id\":${mod.id}" in listed.body(), listed.body())
        val patched = admin.call("PATCH", "/ui/api/user-created-mods/${mod.id}", """{"classification":"SERVER_ONLY","notes":"n"}""")
        assertEquals(200, patched.statusCode(), patched.body())
        assertEquals(200, admin.call("POST", "/ui/api/user-created-mods/${mod.id}/disable").statusCode())
        assertEquals(emptySet(), registry.match(server, listOf(mine)).keys)

        fun found(query: String) = admin.call("GET", "/ui/api/user-created-mods$query").body().contains("\"id\":${mod.id},")
        assertTrue(found(""))
        assertTrue(found("?q=Min&enabled=false"))
        assertTrue(!found("?enabled=true&server=$server"))
        assertTrue(!found("?q=nothing-like-it"))
        assertEquals("[]", admin.call("GET", "/ui/api/user-created-mods?server=$server&page=1").body())
        assertEquals(200, admin.call("DELETE", "/ui/api/user-created-mods/${mod.id}").statusCode())
        assertEquals(404, admin.call("GET", "/ui/api/user-created-mods/${mod.id}").statusCode())
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM user_created_mod_ids WHERE registration_id = ?", Int::class.java, mod.id))
        val actions = db.queryForList("SELECT action FROM audit_events WHERE target = ? ORDER BY id", String::class.java, "user-created:${mod.id}")
        assertEquals(listOf("user-created-registered", "user-created-updated", "user-created-disabled", "user-created-removed"), actions)
    }

    @Test fun aGlobalRegistrationAppliesElsewhereAndAServerOneOverridesIt() {
        val home = server()
        val other = server()
        val entry = jar('f', "shared")
        accept(home, 1, entry)
        accept(other, 1, entry)
        val registry = context.getBean(UserCreatedService::class.java)

        val global = wire.decodeFromString<UserCreatedMod>(register(home, entry, ""","global":true""").body())
        assertEquals(global.id, registry.match(other, listOf(entry)).getValue(entry.sha512).registrationId)

        val local = wire.decodeFromString<UserCreatedMod>(register(other, entry).body())
        assertEquals(local.id, registry.match(other, listOf(entry)).getValue(entry.sha512).registrationId)
        assertEquals(global.id, registry.match(home, listOf(entry)).getValue(entry.sha512).registrationId)
    }

    @Test fun underReviewUnknownOnlyAFileNamedByARegistrationIsApproved() {
        val server = server()
        db.update("UPDATE minecraft_servers SET publication_policy = ? WHERE id = ?", PublicationPolicy.REVIEW_UNKNOWN.name, server)
        val first = jar('1', "gated")
        accept(server, 1, first)
        val classified = ""","classification":"BOTH_REQUIRED""""
        val mod = wire.decodeFromString<UserCreatedMod>(register(server, first, classified).body())
        assertEquals(listOf("BOTH_REQUIRED"), approvals(server, first))
        assertEquals("PUBLISHED", awaitOutcome(server))

        val rebuilt = jar('2', "gated", name = "gated-2.jar")
        val scan = accept(server, 2, rebuilt)
        val evaluation = context.getBean(AutoPublicationService::class.java)
        assertEquals("REVIEW_REQUIRED", evaluation.evaluate(scan))
        val patched = admin.call("PATCH", "/ui/api/user-created-mods/${mod.id}", """{"classification":"SERVER_ONLY"}""")
        assertEquals(200, patched.statusCode(), patched.body())
        assertEquals(emptyList(), approvals(server, rebuilt))
        assertEquals("REVIEW_REQUIRED", evaluation.evaluate(scan))

        assertEquals(409, register(server, rebuilt, classified).statusCode())
        assertEquals(emptyList(), approvals(server, rebuilt))
        assertEquals(200, register(server, rebuilt, ""","classification":"SERVER_ONLY"""").statusCode())
        assertEquals(listOf("SERVER_ONLY"), approvals(server, rebuilt))
        // The registration re-evaluates in the background; evaluating here as well would race it.
        awaitRevision(server, 2)
    }

    @Test fun repeatingARegistrationNeverDropsDifferentDetailsSilently() {
        val server = server()
        val entry = jar('3', "strict")
        accept(server, 1, entry)
        val mod = wire.decodeFromString<UserCreatedMod>(register(server, entry).body())

        assertEquals(409, register(server, entry, ""","classification":"BOTH_REQUIRED"""").statusCode())
        assertEquals(409, register(server, entry, ""","notes":"new"""").statusCode())
        assertEquals(200, admin.call("POST", "/ui/api/user-created-mods/${mod.id}/disable").statusCode())
        assertEquals(409, register(server, entry).statusCode())
    }

    @Test fun theServerPageReportsUserCreatedFilesWithoutWriting() {
        val server = server()
        val mine = jar('4', "paged")
        val other = jar('5', "stranger")
        accept(server, 1, mine, other)
        val mod = wire.decodeFromString<UserCreatedMod>(register(server, mine).body())
        awaitOutcome(server)
        val rebuilt = jar('6', "paged", name = "paged-2.jar")
        accept(server, 2, rebuilt, other)
        val before = context.getBean(UserCreatedService::class.java).get(mod.id).lastSeenSha512

        val page = admin.call("GET", "/ui/api/servers/$server").body()

        assertTrue(""""modIds":["paged"]""" in page, page)
        assertTrue(""""userCreated":{"registrationId":${mod.id},"global":false,"status":"CLASSIFICATION_REQUIRED"}""" in page, page)
        assertEquals(before, context.getBean(UserCreatedService::class.java).get(mod.id).lastSeenSha512)
    }

    @Test fun bulkRegistrationReportsEachRefusalAndTheSummaryCounts() {
        val server = server()
        val one = jar('7', "bulk-one")
        val two = jar('8', "bulk-two")
        accept(server, 1, one, two)
        val absent = "9".repeat(128)

        val result =
            admin.call(
                "POST",
                "/ui/api/user-created-mods/bulk",
                """{"serverId":"$server","classification":"SERVER_ONLY","files":[{"sha512":"${one.sha512}","displayName":"One"},""" +
                    """{"sha512":"${two.sha512}","displayName":"Two"},{"sha512":"$absent","displayName":"Ghost"}]}"""
            )

        assertEquals(200, result.statusCode(), result.body())
        assertTrue(""""registered":2""" in result.body(), result.body())
        assertTrue("File is not in the server's accepted inventory" in result.body(), result.body())
        val refused = register(server, jar('9', "ghost"))
        assertEquals("""{"code":"REFUSED","message":"File is not in the server's accepted inventory"}""", refused.body())
        val summary = admin.call("GET", "/ui/api/user-created-mods/summary").body()
        val total = db.queryForObject("SELECT COUNT(*) FROM user_created_mods", Long::class.java)
        val enabled = db.queryForObject("SELECT COUNT(*) FROM user_created_mods WHERE enabled", Long::class.java)
        assertEquals("""{"total":$total,"enabled":$enabled}""", summary)
        val recent = admin.call("GET", "/ui/api/user-created-mods?server=$server&sort=updated").body()
        assertTrue(recent.indexOf("\"Two\"") < recent.indexOf("\"One\""), recent)
        assertEquals(400, admin.call("POST", "/ui/api/user-created-mods/bulk", """{"serverId":"$server","files":[]}""").statusCode())
    }

    @Test fun theServerPageTellsExcludedIncompatibleAndUnapprovedFilesApart() {
        val classified = ""","classification":"BOTH_REQUIRED""""
        val trusted = server()
        val fits = jar('0', "fits")
        val old = ModEntry("old.jar", "ab".repeat(64), 10, listOf("old"), mods = listOf(ModInfo("old", "1.0", "[1.20.1]")))
        accept(trusted, 1, fits, old)
        register(trusted, fits, classified)
        register(trusted, old, classified)
        val gated = server()
        db.update("UPDATE minecraft_servers SET publication_policy = ? WHERE id = ?", PublicationPolicy.REVIEW_UNKNOWN.name, gated)
        val first = jar('1', "gatedpage")
        accept(gated, 1, first)
        register(gated, first, classified)

        assertEquals(listOf("EXCLUDED", "INCOMPATIBLE"), statuses(trusted))
        assertEquals(listOf("EXCLUDED"), statuses(gated))
        accept(gated, 2, jar('2', "gatedpage"))
        assertEquals(listOf("CLASSIFICATION_REQUIRED"), statuses(gated))
    }

    private fun statuses(server: String): List<String> =
        Regex(""""status":"([A-Z_]+)"\}""").findAll(admin.call("GET", "/ui/api/servers/$server").body()).map { it.groupValues[1] }.toList()

    @Test fun onlySignedInAdministratorsWithACsrfTokenMayWrite() {
        assertEquals(401, TestBrowser(base).json("GET", "/ui/api/user-created-mods").statusCode())
        assertEquals(403, admin.json("POST", "/ui/api/user-created-mods", "{}").statusCode())
        assertEquals(400, admin.call("POST", "/ui/api/user-created-mods", """{"serverId":"x","sha512":"y","displayName":"z"}""").statusCode())
    }
}
