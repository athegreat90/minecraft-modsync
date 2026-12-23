package de.alexandermora.modsync.server

import com.sun.net.httpserver.HttpServer
import de.alexandermora.modsync.curseforge.CurseForge
import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.ModInfo
import de.alexandermora.modsync.domain.inventoryDigest
import de.alexandermora.modsync.domain.sha512
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.protocol.PublishRequest
import de.alexandermora.modsync.protocol.SnapshotBatch
import de.alexandermora.modsync.protocol.UserRegistration
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.server.auth.AuthService
import de.alexandermora.modsync.server.config.CurseForgeProvider
import de.alexandermora.modsync.server.publication.AutoPublicationService
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** One local HTTP server standing in for Modrinth and CurseForge. Both answer, and only registered files are known. */
private object ManualUpstream {
    /** Modrinth project by file hash. */
    val projects = ConcurrentHashMap<String, String>()

    /** Modrinth answers 503 to a request that names one of these hashes. */
    val down: MutableSet<String> = ConcurrentHashMap.newKeySet()

    val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                val request = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
                val path = exchange.requestURI.path
                val (status, answer) =
                    when {
                        "/fingerprints/" in path -> 200 to """{"data":{"isCacheBuilt":true,"exactMatches":[]}}"""
                        !path.endsWith("/version_files") -> 404 to "{}"
                        down.any { it in request } -> 503 to "{}"
                        else -> 200 to projects.filterKeys { it in request }.entries.joinToString(",", "{", "}") { (hash, project) -> "\"$hash\":${version(project, hash)}" }
                    }
                val bytes = answer.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }

    val url get() = "http://127.0.0.1:${server.address.port}"

    private fun version(project: String, hash: String) =
        """{"id":"v-$project","project_id":"$project","game_versions":["1.21.1"],"loaders":["neoforge"],"dependencies":[],
        "files":[{"filename":"$project.jar","size":1,"url":"https://cdn.modrinth.com/data/$project.jar","hashes":{"sha512":"$hash"}}]}"""
}

/** Points both provider clients at the stub. */
class ManualPublicationProviders {
    @Bean @Primary
    fun manualModrinth() = Modrinth(URI("${ManualUpstream.url}/modrinth/"))

    @Bean @Primary
    fun manualCurseForge() = CurseForgeProvider(CurseForge("fixture-only-key", URI("${ManualUpstream.url}/curseforge/")))
}

/**
 * Publishing a manifest from the dashboard, through its HTTP API against a running server and MariaDB; only the mod
 * providers are fake.
 *
 * `POST /ui/api/servers/{id}/manual-publication/preview` never writes. It answers with the target, every scanned file, what
 * the next revision drops, and what blocks it. `previewId` identifies everything the publication depends on except the clock
 * and is null when there is nothing to confirm. `POST .../manual-publication/publish` publishes only while a fresh preview
 * still has that id.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ManualPublicationIntegrationTest {
    private val database = SharedMariaDb.forClass(ManualPublicationIntegrationTest::class.java)

    private val state: Path = Files.createTempDirectory("modsync-manual-publication-test")
    private val adminPassword = "fixture-only-bootstrap-password"
    private val sequence = AtomicInteger()
    private lateinit var context: ConfigurableApplicationContext
    private lateinit var db: JdbcTemplate
    private lateinit var base: String
    private lateinit var admin: TestBrowser
    private lateinit var scriptToken: String

    @BeforeAll fun start() {
        Files.writeString(state.resolve("bootstrap-password"), adminPassword)
        context = boot(maintenance = false)
        db = context.getBean(JdbcTemplate::class.java)
        base = baseOf(context)
        admin = TestBrowser(base).apply { signIn("admin", adminPassword) }
        scriptToken = assertNotNull(ApiProbe(base).login("admin", adminPassword).second).token
    }

    @AfterAll fun stop() {
        context.close()
        state.toFile().deleteRecursively()
        ManualUpstream.server.stop(0)
    }

    private fun boot(maintenance: Boolean) =
        SpringApplicationBuilder(ServerApplication::class.java, ManualPublicationProviders::class.java).run(
            "--server.port=0",
            "--server.servlet.session.cookie.secure=false",
            "--spring.datasource.url=${database.jdbcUrl}",
            "--spring.datasource.username=${database.username}",
            "--spring.datasource.password=${database.password}",
            "--modsync.bootstrap-password-file=${state.resolve("bootstrap-password")}",
            "--modsync.maintenance=$maintenance"
        )

    private fun baseOf(running: ConfigurableApplicationContext) = "http://127.0.0.1:${requireNotNull((running as WebServerApplicationContext).webServer).port}"

    /** A scanned file; Modrinth knows it when [project] is set, and CurseForge can be asked about it when it is [fingerprinted]. */
    private fun file(name: String, project: String? = null, fingerprinted: Boolean = true): ModEntry {
        val hash = sha512(name.toByteArray())
        project?.let { ManualUpstream.projects[hash] = it }
        return ModEntry(
            "$name.jar",
            hash,
            1,
            listOf(name),
            mods = listOf(ModInfo(name, "1.0")),
            sha1 = hash.take(40).takeIf { fingerprinted },
            curseForgeFingerprint = hash.take(8).toLong(16).takeIf { fingerprinted }
        )
    }

    private fun server(): String {
        val host = UUID.randomUUID().toString()
        val server = UUID.randomUUID().toString()
        db.update("INSERT INTO minecraft_hosts (id, name) VALUES (?,?)", host, host)
        db.update("INSERT INTO scanner_agents (id, host_id, created_at) VALUES (?,?,?)", server, host, Timestamp.from(Instant.now()))
        db.update("INSERT INTO minecraft_servers (id, name, minecraft_version, loader, publication_policy) VALUES (?,?,?,?,?)", server, "Target $server", "1.21.1", "neoforge", "MANUAL")
        return server
    }

    /** Makes [entries] the server's accepted inventory and returns the scan id. */
    private fun accept(server: String, vararg entries: ModEntry): String {
        val scan = UUID.randomUUID().toString()
        val now = Timestamp.from(Instant.now())
        db.update(
            "INSERT INTO inventory_snapshots (id, server_id, agent_id, generation, sequence, digest, entry_count, scanned_at, committed_at, payload) VALUES (?,?,?,?,?,?,?,?,?,?)",
            scan,
            server,
            server,
            0,
            sequence.incrementAndGet(),
            inventoryDigest(entries.toList()),
            entries.size,
            now,
            now,
            "{}"
        )
        db.update("INSERT INTO inventory_entries (snapshot_id, batch_index, payload) VALUES (?,?,?)", scan, 0, wire.encodeToString(SnapshotBatch(0, entries.toList())))
        db.update("UPDATE minecraft_servers SET snapshot_id = ? WHERE id = ?", scan, server)
        return scan
    }

    private fun approve(server: String, entry: ModEntry, classification: Classification = Classification.BOTH_REQUIRED) {
        val answer = admin.call("PUT", "/ui/api/servers/$server/classification", """{"sha512":"${entry.sha512}","classification":"$classification","reason":"Checked"}""")
        assertEquals(200, answer.statusCode(), answer.body())
    }

    private fun setPolicy(server: String, policy: String) = assertEquals(200, admin.call("PUT", "/ui/api/servers/$server/publication-policy", """{"policy":"$policy"}""").statusCode())

    /** A server whose scanned files are all approved. */
    private fun approvedServer(vararg entries: ModEntry): String =
        server().also { server ->
            accept(server, *entries)
            entries.forEach { approve(server, it) }
        }

    private fun manual(entry: ModEntry, project: String, classification: Classification) =
        Artifact(project, "local", entry.fileName, entry.sha512, entry.size, null, setOf("1.21.1"), setOf("neoforge"), classification)

    /** Previews and publishes through the bearer-token API that scripts use. */
    private fun scriptPublish(server: String, scan: String, vararg artifacts: Artifact) {
        val body = wire.encodeToString(PublishRequest(scan, artifacts.toList()))
        for (action in listOf("preview", "publish")) {
            assertEquals(200, ApiProbe(base).status("POST", "/api/v1/admin/servers/$server/$action", scriptToken, body), "script $action")
        }
    }

    private fun path(server: String) = "/ui/api/servers/$server/manual-publication"

    private fun json(answer: HttpResponse<String>): JsonObject = wire.parseToJsonElement(answer.body()).jsonObject

    private fun JsonObject.text(key: String): String? = getValue(key).jsonPrimitive.contentOrNull

    private fun JsonObject.rows(key: String): List<JsonObject> = getValue(key).jsonArray.map { it.jsonObject }

    private fun preview(server: String): JsonObject {
        val answer = admin.call("POST", "${path(server)}/preview", "{}")
        assertEquals(200, answer.statusCode(), answer.body())
        return json(answer)
    }

    private fun previewId(server: String): String = assertNotNull(preview(server).text("previewId"), "the preview cannot be confirmed")

    private fun publish(server: String, previewId: String, browser: TestBrowser = admin): HttpResponse<String> =
        browser.call("POST", "${path(server)}/publish", """{"previewId":"$previewId"}""")

    /** Everything a publication may write about a server. */
    private fun stored(server: String): String =
        listOf(
            "SELECT revision, policy_revision, snapshot_id, publication_policy FROM minecraft_servers WHERE id = ?",
            "SELECT latest_revision FROM server_manifests WHERE server_id = ?",
            "SELECT revision, payload, created_at FROM manifest_revisions WHERE server_id = ? ORDER BY revision",
            "SELECT * FROM publication_history WHERE server_id = ? ORDER BY id",
            "SELECT * FROM classification_overrides WHERE server_id = ? ORDER BY sha512",
            "SELECT sha512, project_id, classification FROM public_mod_identity WHERE server_id = ? ORDER BY sha512",
            "SELECT id, actor, action, target FROM audit_events WHERE target LIKE CONCAT(?, '%') ORDER BY id"
        ).joinToString("\n") { db.queryForList(it, server).toString() }

    private fun storedRevision(server: String, revision: Long): String = db.queryForList("SELECT payload, created_at FROM manifest_revisions WHERE server_id = ? AND revision = ?", server, revision).single().toString()

    private fun manifest(server: String, revision: Long): Manifest =
        wire.decodeFromString<Manifest>(assertNotNull(db.queryForObject("SELECT payload FROM manifest_revisions WHERE server_id = ? AND revision = ?", String::class.java, server, revision)))

    private fun revisions(server: String): List<Long?> = db.queryForList("SELECT revision FROM manifest_revisions WHERE server_id = ? ORDER BY revision", Long::class.java, server)

    /** Runs [request] and checks that it was refused with [status] and [code] and wrote nothing about [server]. */
    private fun assertRefused(server: String, status: Int, code: String, request: () -> HttpResponse<String>) {
        val before = stored(server)
        val answer = request()
        assertEquals(status, answer.statusCode(), answer.body())
        assertEquals(code, json(answer).text("code"), answer.body())
        assertTrue(assertNotNull(json(answer).text("message")).isNotBlank(), answer.body())
        assertEquals(before, stored(server), "a refused publication wrote something")
    }

    @Test fun previewWritesNothingAndConfirmingPublishesExactlyThatManifest() {
        val kept = file("mp-kept")
        val dropped = file("mp-dropped")
        val verified = file("mp-verified", project = "mp-verified")
        val unknown = file("mp-unknown")
        val server = server()
        val firstScan = accept(server, kept, dropped)
        approve(server, kept)
        approve(server, dropped, Classification.CLIENT_REQUIRED)
        scriptPublish(server, firstScan, manual(kept, "legacy-kept", Classification.BOTH_REQUIRED), manual(dropped, "legacy-dropped", Classification.CLIENT_REQUIRED))
        val scan = accept(server, kept, verified, unknown)
        approve(server, verified, Classification.CLIENT_REQUIRED)
        approve(server, unknown)
        val before = stored(server)
        val firstRevision = storedRevision(server, 1)

        val shown = preview(server)

        assertEquals(shown, preview(server), "the same state gives the same preview at another time")
        assertEquals(before, stored(server), "a preview wrote something")
        assertEquals(
            listOf(server, "Target $server", "1.21.1", "neoforge", scan, "1", "2", "false"),
            listOf("serverId", "serverName", "minecraftVersion", "loader", "scanId", "currentRevision", "revision", "unchanged").map { shown.text(it) }
        )
        assertEquals(emptyList(), shown.rows("blockers"))
        assertEquals(
            listOf(
                listOf(kept.fileName, kept.sha512, "BOTH_REQUIRED", "MANUAL", "UNCHANGED"),
                listOf(verified.fileName, verified.sha512, "CLIENT_REQUIRED", "MODRINTH", "ADDED"),
                listOf(unknown.fileName, unknown.sha512, "BOTH_REQUIRED", "MANUAL", "ADDED")
            ),
            shown.rows("files").map { row -> listOf("fileName", "sha512", "classification", "source", "change").map { row.text(it) } }
        )
        assertEquals(listOf(dropped.fileName to dropped.sha512), shown.rows("removed").map { it.text("fileName") to it.text("sha512") })

        val confirmed = assertNotNull(shown.text("previewId"))
        val answer = publish(server, confirmed)

        assertEquals(200, answer.statusCode(), answer.body())
        assertEquals("2", json(answer).text("revision"))
        assertEquals(listOf<Long?>(1, 2), revisions(server))
        assertEquals(firstRevision, storedRevision(server, 1), "the previous revision changed")
        val published = manifest(server, 2).artifacts.associateBy { it.sha512 }
        assertEquals(setOf(kept.sha512, verified.sha512, unknown.sha512), published.keys)
        assertEquals("legacy-kept", published.getValue(kept.sha512).projectId, "a published manual file keeps its identity")
        assertEquals("https://cdn.modrinth.com/data/mp-verified.jar", published.getValue(verified.sha512).url)
        assertEquals(null, published.getValue(unknown.sha512).url)
        assertEquals(listOf("mp-unknown"), published.getValue(unknown.sha512).mods.map { it.id })
        assertRecordedOnce(server, scan, confirmed)
    }

    /** The publication left one history row and one audit event of the same administrator, and the page shows both. */
    private fun assertRecordedOnce(server: String, scan: String, previewId: String) {
        val adminId = db.queryForObject("SELECT id FROM users WHERE username = 'admin'", String::class.java)
        val history = db.queryForList("SELECT scan_id, policy, outcome, revision, actor, detail FROM publication_history WHERE server_id = ?", server).single()
        assertEquals(listOf<Any?>(scan, "MANUAL", "PUBLISHED", 2L, adminId), listOf("scan_id", "policy", "outcome", "revision", "actor").map { history[it] })
        assertEquals("Published manually (preview $previewId)", history["detail"])
        assertEquals(listOf(adminId), db.queryForList("SELECT actor FROM audit_events WHERE action = 'manifest-published' AND target = ?", String::class.java, "$server:2"))
        val page = json(admin.call("GET", "/ui/api/servers/$server"))
        assertEquals("2", page.text("manifestRevision"))
        assertEquals(listOf("PUBLISHED" to "2"), page.rows("history").map { it.text("outcome") to it.text("revision") })
    }

    /** Clients need nothing new, but automatic publication only knows a private file once a manifest lists it. */
    @Test fun aServerOnlyUnknownFileIsPublishedAndThenCarriedOverAutomatically() {
        val shared = file("mp-shared")
        val serverOnly = file("mp-server-only")
        val server = approvedServer(shared)
        assertEquals(200, publish(server, previewId(server)).statusCode())
        val scan = accept(server, shared, serverOnly)
        approve(server, serverOnly, Classification.SERVER_ONLY)

        assertEquals("false", preview(server).text("unchanged"))
        assertEquals(200, publish(server, previewId(server)).statusCode())

        setPolicy(server, "TRUSTED_AUTO")
        assertEquals("SKIPPED_NO_CHANGE", context.getBean(AutoPublicationService::class.java).evaluate(scan))
        assertEquals(listOf<Long?>(1, 2), revisions(server))
    }

    @Test fun anUnchangedManifestOffersNothingToConfirmAndResubmittingPublishesNothing() {
        val server = approvedServer(file("mp-same"))
        val used = previewId(server)
        assertEquals(200, publish(server, used).statusCode())

        assertRefused(server, 409, "PREVIEW_STALE") { publish(server, used) }

        val again = preview(server)
        assertEquals("true", again.text("unchanged"))
        assertEquals(JsonNull, again["previewId"])
        assertEquals(listOf<String?>("UNCHANGED"), again.rows("files").map { it.text("change") })
        assertEquals(listOf<Long?>(1), revisions(server))
    }

    @Test fun simultaneousConfirmationsPublishOneRevision() {
        val server = approvedServer(file("mp-race"))
        val id = previewId(server)
        val barrier = CyclicBarrier(2)

        val answers =
            Executors.newFixedThreadPool(2).use { pool ->
                List(2) {
                    pool.submit(
                        Callable {
                            barrier.await(10, TimeUnit.SECONDS)
                            publish(server, id)
                        }
                    )
                }.map { it.get(60, TimeUnit.SECONDS) }
            }

        assertEquals(listOf(200, 409), answers.map { it.statusCode() }.sorted(), answers.joinToString { it.body() })
        assertEquals("PREVIEW_STALE", json(answers.single { it.statusCode() == 409 }).text("code"))
        assertEquals(listOf<Long?>(1), revisions(server))
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM publication_history WHERE server_id = ?", Int::class.java, server))
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM audit_events WHERE action = 'manifest-published' AND target = ?", Int::class.java, "$server:1"))
    }

    /** Every input of the preview is part of its identity, even when the resulting files would be the same. */
    @Test fun aPreviewIsRefusedOnceAnythingItWasBuiltFromMoved() {
        val entry = file("mp-stale")
        val server = approvedServer(entry)
        val other = approvedServer(entry)
        assertRefused(server, 409, "PREVIEW_STALE") { publish(server, previewId(other)) }

        fun staleAfter(change: () -> Unit) {
            val id = previewId(server)
            change()
            assertRefused(server, 409, "PREVIEW_STALE") { publish(server, id) }
            assertNotEquals(id, previewId(server))
        }
        staleAfter { approve(server, entry) }
        staleAfter { approve(server, entry, Classification.CLIENT_REQUIRED) }
        staleAfter { setPolicy(server, "REVIEW_UNKNOWN") }
        // Back to MANUAL, so the approval below does not start an automatic evaluation that writes in the background.
        staleAfter { setPolicy(server, "MANUAL") }
        staleAfter { accept(server, entry) }
        staleAfter {
            scriptPublish(server, accept(server, entry), manual(entry, "by-script", Classification.CLIENT_REQUIRED))
            accept(server, entry, file("mp-stale-new"))
            approve(server, file("mp-stale-new"))
        }

        assertEquals(listOf<Long?>(1), revisions(server))
        assertEquals("by-script", manifest(server, 1).artifacts.single().projectId)
        assertEquals(200, publish(server, previewId(server)).statusCode(), "a fresh preview is publishable")
        assertEquals(listOf<Long?>(1, 2), revisions(server))
    }

    @Test fun unapprovedAndUnverifiedFilesBlockAndAreNeverTakenForUnknownOnes() {
        val open = file("mp-open")
        val unverified = file("mp-unverified", fingerprinted = false)
        val fine = file("mp-fine")
        val server = server()
        accept(server, open, unverified, fine)
        approve(server, unverified)
        approve(server, fine)

        val blocked = preview(server)

        assertEquals(JsonNull, blocked["previewId"])
        assertEquals(setOf<String?>(open.fileName, unverified.fileName), blocked.rows("blockers").map { it.text("fileName") }.toSet())
        assertTrue(blocked.rows("blockers").all { !it.text("reason").isNullOrBlank() }, "$blocked")
        assertEquals(listOf<String?>(open.sha512, unverified.sha512, fine.sha512), blocked.rows("files").map { it.text("sha512") })
        assertEquals(JsonNull, blocked.rows("files")[0]["classification"])
        assertEquals(JsonNull, blocked.rows("files")[1]["source"])
        assertRefused(server, 409, "PUBLICATION_BLOCKED") { publish(server, "guessed") }
    }

    /** What the existing manifest validation refuses is a blocker of the preview, not an error. */
    @Test fun aManifestTheValidationRefusesIsShownAsBlocked() {
        val server = approvedServer(file("mp-twin-a", project = "mp-twin"), file("mp-twin-b", project = "mp-twin"))

        val blocked = preview(server)

        assertEquals(JsonNull, blocked["previewId"])
        assertEquals(listOf<String?>("Duplicate project pins"), blocked.rows("blockers").map { it.text("reason") })
        assertRefused(server, 409, "PUBLICATION_BLOCKED") { publish(server, "guessed") }
    }

    @Test fun aProviderOutageDecidesNothingAndRecoversWithoutLeavingTraces() {
        val entry = file("mp-outage")
        val server = approvedServer(entry)
        val before = stored(server)
        ManualUpstream.down += entry.sha512
        try {
            val blocked = preview(server)
            assertEquals(JsonNull, blocked["previewId"])
            assertEquals(listOf<String?>(entry.fileName), blocked.rows("blockers").map { it.text("fileName") })
            assertEquals(JsonNull, blocked.rows("files").single()["source"], "an outage is not a confirmed miss")
            assertRefused(server, 503, "PROVIDER_UNAVAILABLE") { publish(server, "guessed") }
        } finally {
            ManualUpstream.down -= entry.sha512
        }
        assertEquals(before, stored(server))

        assertEquals(200, publish(server, previewId(server)).statusCode())
        assertEquals(listOf<Long?>(1), revisions(server))
    }

    @Test fun aFailedHistoryWriteLeavesNoRevisionBehind() {
        val server = approvedServer(file("mp-atomic"))
        val id = previewId(server)
        val before = stored(server)
        db.execute("CREATE TRIGGER refuse_history BEFORE INSERT ON publication_history FOR EACH ROW IF NEW.server_id = '$server' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'fixture'; END IF")
        try {
            assertEquals(500, publish(server, id).statusCode())
        } finally {
            db.execute("DROP TRIGGER refuse_history")
        }
        assertEquals(before, stored(server))

        assertEquals(200, publish(server, id).statusCode(), "nothing moved, so the preview still holds")
        assertEquals(listOf<Long?>(1), revisions(server))
    }

    @Test fun onlyAnAdministratorSessionWithACsrfTokenMayPreviewOrPublish() {
        val server = approvedServer(file("mp-guarded"))
        val id = previewId(server)
        val before = stored(server)
        val name = "player" + UUID.randomUUID().toString().take(8)
        context.getBean(AuthService::class.java).createUser("test", UserRegistration(name, "a-sufficiently-long-password"))
        val player = TestBrowser(base).apply { signIn(name, "a-sufficiently-long-password") }
        for ((action, body) in listOf("preview" to "{}", "publish" to """{"previewId":"$id"}""")) {
            assertEquals(401, TestBrowser(base).call("POST", "${path(server)}/$action", body).statusCode(), "anonymous $action")
            assertEquals(403, player.call("POST", "${path(server)}/$action", body).statusCode(), "player $action")
            assertEquals(403, admin.json("POST", "${path(server)}/$action", body).statusCode(), "$action without a CSRF token")
            assertEquals(404, admin.call("POST", "${path(UUID.randomUUID().toString())}/$action", body).statusCode(), "$action of an absent server")
        }
        assertEquals(before, stored(server))

        assertEquals(200, publish(server, id).statusCode())
    }

    @Test fun maintenanceRefusesThePublication() {
        val server = approvedServer(file("mp-frozen"))
        val id = previewId(server)
        val before = stored(server)
        boot(maintenance = true).use { frozen ->
            val browser = TestBrowser(baseOf(frozen)).apply { signIn("admin", adminPassword) }
            assertEquals(409, publish(server, id, browser).statusCode())
        }
        assertEquals(before, stored(server))
    }

    /** The administrator confirms the names the manifest will carry, which may differ from the ones on disk or published before. */
    @Test fun thePreviewNamesEveryFileAsTheManifestWillPublishIt() {
        val known = file("mp-renamed-on-disk", project = "mp-provider-name")
        val private = file("mp-private-on-disk")
        val server = server()
        val firstScan = accept(server, private)
        approve(server, private)
        scriptPublish(server, firstScan, manual(private, "legacy-private", Classification.BOTH_REQUIRED).copy(fileName = "mp-private-published-before.jar"))
        accept(server, known, private)
        approve(server, known, Classification.CLIENT_REQUIRED)
        val columns = listOf("fileName", "sha512", "classification", "source", "change")
        val expected =
            listOf(
                listOf("mp-provider-name.jar", known.sha512, "CLIENT_REQUIRED", "MODRINTH", "ADDED"),
                listOf(private.fileName, private.sha512, "BOTH_REQUIRED", "MANUAL", "CHANGED")
            )

        val shown = preview(server)

        assertEquals(expected, shown.rows("files").map { row -> columns.map { row.text(it) } })
        assertEquals(200, publish(server, assertNotNull(shown.text("previewId"))).statusCode())
        val published = manifest(server, 2).artifacts.associateBy { it.sha512 }
        assertEquals(
            expected.map { it.take(3) },
            listOf(known, private).map { published.getValue(it.sha512) }.map { listOf(it.fileName, it.sha512, it.classification.name) }
        )
        assertEquals(
            listOf("mp-provider-name" to "https://cdn.modrinth.com/data/mp-provider-name.jar", "legacy-private" to null),
            listOf(known, private).map { published.getValue(it.sha512) }.map { it.projectId to it.url }
        )
        // Now the provider-known file is answered from what was recorded, and both keep the names just published.
        assertEquals(expected.map { it.take(4) + "UNCHANGED" }, preview(server).rows("files").map { row -> columns.map { row.text(it) } })
    }

    /** A server whose only file is registered as user-created, last matched on an earlier build; returns the file and the registration id. */
    private fun userCreatedServer(name: String): Triple<String, ModEntry, String> {
        val entry = file(name)
        val server = server()
        accept(server, entry)
        val answer =
            admin.call(
                "POST",
                "/ui/api/user-created-mods",
                """{"serverId":"$server","sha512":"${entry.sha512}","displayName":"Mine","classification":"BOTH_REQUIRED"}"""
            )
        assertEquals(200, answer.statusCode(), answer.body())
        val id = assertNotNull(json(answer).text("id"))
        assertEquals(
            1,
            db.update(
                "UPDATE user_created_mods SET last_seen_version = '0.9', last_seen_sha512 = ?, last_seen_at = ? WHERE id = ?",
                sha512("earlier build of $name".toByteArray()),
                Timestamp.from(Instant.parse("2020-01-01T00:00:00Z")),
                id
            )
        )
        return Triple(server, entry, id)
    }

    private fun registration(id: String): Map<String, Any?> = db.queryForList("SELECT * FROM user_created_mods WHERE id = ?", id).single()

    @Test fun onlyAConfirmedPublicationRecordsWhatAUserCreatedRegistrationLastSaw() {
        val (server, entry, id) = userCreatedServer("mp-own")
        val before = registration(id)

        val previewId = previewId(server)
        assertEquals(before, registration(id), "a preview wrote to the registration")
        assertRefused(server, 409, "PREVIEW_STALE") { publish(server, "guessed") }
        assertEquals(before, registration(id), "a refused confirmation wrote to the registration")

        assertEquals(200, publish(server, previewId).statusCode())
        // Public profiles refuse user-created files by this hash, so publishing the build has to record it.
        assertEquals(entry.sha512, registration(id)["last_seen_sha512"])
    }

    @Test fun theScriptPreviewStillRecordsTheBuildAUserCreatedRegistrationMatched() {
        val (server, entry, id) = userCreatedServer("mp-own-script")
        val scan = assertNotNull(db.queryForObject("SELECT snapshot_id FROM minecraft_servers WHERE id = ?", String::class.java, server))
        val body = wire.encodeToString(PublishRequest(scan, listOf(manual(entry, "user-created:$id", Classification.BOTH_REQUIRED))))

        assertEquals(200, ApiProbe(base).status("POST", "/api/v1/admin/servers/$server/preview", scriptToken, body))

        assertEquals(entry.sha512, registration(id)["last_seen_sha512"])
    }

    /** Leaving out or misnaming the preview is a bad request, never a publication of whatever is current. */
    @Test fun aConfirmationMustNameItsPreview() {
        val server = approvedServer(file("mp-unnamed"))
        assertNotNull(preview(server).text("previewId"))
        assertRefused(server, 400, "INVALID_REQUEST") { admin.call("POST", "${path(server)}/publish", "{}") }
        assertRefused(server, 409, "PREVIEW_STALE") { publish(server, "guessed") }
    }
}
