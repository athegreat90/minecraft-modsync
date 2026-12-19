package de.alexandermora.modsync.server

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Evidence
import de.alexandermora.modsync.domain.PersonalProfile
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.protocol.Credentials
import de.alexandermora.modsync.protocol.Failure
import de.alexandermora.modsync.protocol.Login
import de.alexandermora.modsync.protocol.RefreshRequest
import de.alexandermora.modsync.protocol.UserRegistration
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.server.common.AuditEventRepository
import de.alexandermora.modsync.server.common.AuditService
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import org.mockito.Mockito
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.config.BeanDefinitionCustomizer
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import org.springframework.dao.CannotAcquireLockException
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.DriverManager
import java.sql.SQLTransactionRollbackException
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The full application against MariaDB with a local fake Modrinth, an audit writer that can be told to fail, and two
 * players, for the personal profile tests that go through the HTTP API.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class ProfileApiHarness {
    /**
     * The audit writer of the application under test: [before] runs before every `profile-saved` event is written,
     * [after] once it has been inserted and flushed, both inside the save's transaction.
     */
    class FlakyAudit(
        events: AuditEventRepository,
        private val before: AtomicReference<((Int) -> Unit)?>,
        private val after: AtomicReference<((Int) -> Unit)?>,
        private val calls: AtomicInteger
    ) : AuditService(events) {
        override fun record(
            actor: String,
            action: String,
            target: String
        ) {
            val call = if (action == "profile-saved") calls.incrementAndGet() else 0
            if (call > 0) before.get()?.invoke(call)
            super.record(actor, action, target)
            if (call > 0) after.get()?.invoke(call)
        }
    }

    /** Whether Hibernate counts statements (load measurements only). */
    protected open val hibernateStatistics = false

    /** Appended to the application's JDBC URL only, e.g. session variables of one test class. */
    protected open val jdbcParameters = ""

    /** Starts the application in maintenance mode; no players are created then, since every write is refused. */
    protected open val maintenance = false

    protected val database = SharedMariaDb.forClass(javaClass)
    private val state = Files.createTempDirectory("modsync-profile-test")
    private val http = HttpClient.newHttpClient()
    protected val pool: ExecutorService = Executors.newCachedThreadPool()
    private val providerThreads: ExecutorService = Executors.newCachedThreadPool()
    private val adminPassword = "fixture-only-bootstrap-password"
    protected val fault = AtomicReference<((Int) -> Unit)?>()
    protected val afterAudit = AtomicReference<((Int) -> Unit)?>()
    protected val auditCalls = AtomicInteger()

    /** Project ids by file hash, as the fake Modrinth identifies them. */
    protected val projectsByHash = ConcurrentHashMap<String, String>()

    /** Project lookups the fake Modrinth answered (or held), by project id. */
    protected val projectLookups = ConcurrentHashMap<String, AtomicInteger>()

    /** Bodies of every `version_files` request the fake Modrinth received, in arrival order. */
    protected val identifyBodies: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Runs with the 1-based number of each `version_files` request before it is answered (may block). */
    protected val identifyHook = AtomicReference<((Int) -> Unit)?>()

    /** While set, every project lookup answers 503. */
    protected val providerDown = AtomicBoolean()

    /** Time the fake Modrinth spent answering, and how many requests it answered. */
    val providerNanos = AtomicLong()
    val providerRequests = AtomicLong()

    /** Opened when a held provider request arrives; [release] lets it answer. */
    protected var entered = CountDownLatch(1)
    protected var release = CountDownLatch(1)
    private lateinit var modrinthServer: HttpServer
    protected lateinit var modrinth: Modrinth
    protected lateinit var context: ConfigurableApplicationContext
    private lateinit var base: String
    protected lateinit var alice: Credentials
    protected lateinit var bob: Credentials

    /** Lets a test class add to the application context before it starts, e.g. a diagnostic bean post-processor. */
    protected open fun initialize(context: GenericApplicationContext) = Unit

    /** Runs before every reset, the per-test one included; a subclass that tracks requests in flight waits here. */
    protected open fun beforeReset() = Unit

    /** Starts the fake Modrinth and the full application against MariaDB, then creates two players. */
    @BeforeAll
    fun start() {
        modrinthServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        modrinthServer.executor = providerThreads
        modrinthServer.createContext("/") { exchange ->
            val begin = System.nanoTime()
            val path = exchange.requestURI.path
            val (status, body) =
                when {
                    path.startsWith("/project/") -> project(path.removePrefix("/project/"))
                    path == "/version_files" -> 200 to versions(exchange.requestBody.readAllBytes().decodeToString())
                    else -> 404 to "{}"
                }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            providerNanos.addAndGet(System.nanoTime() - begin)
            providerRequests.incrementAndGet()
        }
        modrinthServer.start()
        val passwordFile = state.resolve("bootstrap-password")
        Files.writeString(passwordFile, adminPassword)
        modrinth = Mockito.spy(Modrinth(URI("http://127.0.0.1:${modrinthServer.address.port}/")))
        context =
            SpringApplicationBuilder(ServerApplication::class.java)
                .initializers(
                    ApplicationContextInitializer<GenericApplicationContext> { ctx ->
                        ctx.registerBean("fakeModrinth", Modrinth::class.java, Supplier { modrinth }, BeanDefinitionCustomizer { it.isPrimary = true })
                        ctx.registerBean(
                            "flakyAudit",
                            AuditService::class.java,
                            Supplier { FlakyAudit(ctx.getBean(AuditEventRepository::class.java), fault, afterAudit, auditCalls) },
                            BeanDefinitionCustomizer { it.isPrimary = true }
                        )
                        initialize(ctx)
                    }
                ).run(
                    "--server.port=0",
                    "--spring.datasource.url=${database.jdbcUrl}$jdbcParameters",
                    "--spring.datasource.username=${database.username}",
                    "--spring.datasource.password=${database.password}",
                    "--modsync.bootstrap-password-file=$passwordFile",
                    "--modsync.maintenance=$maintenance",
                    "--spring.jpa.properties.hibernate.generate_statistics=$hibernateStatistics"
                )
        base = "http://127.0.0.1:${requireNotNull((context as WebServerApplicationContext).webServer).port}"
        if (maintenance) return
        val admin = login("admin", adminPassword).token
        listOf("alice", "bob").forEach { name ->
            val registration = wire.encodeToString(UserRegistration.serializer(), UserRegistration(name, "$name-password-5678"))
            assertEquals(200, call("POST", "/api/v1/admin/users", admin, registration).status)
        }
        alice = login("alice", "alice-password-5678")
        bob = login("bob", "bob-password-5678")
    }

    /**
     * Stops the application, the fake Modrinth and every thread and client the tests started. Each step runs even when
     * an earlier one failed or [start] never got that far; the first failure is thrown with the others suppressed.
     */
    @AfterAll
    fun stop() {
        val failures = mutableListOf<Throwable>()

        fun step(action: () -> Unit) = runCatching(action).onFailure { failures += it }
        // Released first, so a request still blocked in the fake provider cannot hold up the context shutdown.
        step { release.countDown() }
        if (::context.isInitialized) step { context.close() }
        if (::modrinthServer.isInitialized) step { modrinthServer.stop(0) }
        step { providerThreads.shutdownNow() }
        step { pool.shutdownNow() }
        step { http.close() }
        step { state.toFile().deleteRecursively() }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    /** Every test starts from empty profile and registry tables, no fault and closed provider gates. */
    @BeforeEach
    fun reset() {
        beforeReset()
        requireIsolatedTestDatabase(database.jdbcUrl)
        sql { statement ->
            requireDisposableServer(statement)
            statement.execute("DELETE FROM personal_profile_mods")
            statement.execute("DELETE FROM personal_profiles")
            statement.execute("DELETE FROM audit_events WHERE action = 'profile-saved'")
            statement.execute("DELETE FROM user_created_mods")
        }
        fault.set(null)
        afterAudit.set(null)
        identifyHook.set(null)
        providerDown.set(false)
        identifyBodies.clear()
        auditCalls.set(0)
        release.countDown()
        entered = CountDownLatch(1)
        release = CountDownLatch(1)
        Mockito.clearInvocations(modrinth)
    }

    /** One HTTP answer. */
    data class Answer(
        val status: Int,
        val body: String,
        val retryAfter: String?,
        val correlation: String? = null
    )

    protected fun call(
        method: String,
        path: String,
        token: String?,
        body: String? = null,
        headers: Map<String, String> = emptyMap()
    ): Answer {
        val builder =
            HttpRequest
                .newBuilder(URI("$base$path"))
                .timeout(REQUEST_TIMEOUT)
                .header("X-ModSync-Protocol", "1")
                .header("X-ModSync-Version", "0.3.1")
                .header("Content-Type", "application/json")
        token?.let { builder.header("Authorization", "Bearer $it") }
        headers.forEach { (name, value) -> builder.header(name, value) }
        val request = builder.method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()).build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        val headers = response.headers()
        return Answer(response.statusCode(), response.body(), headers.firstValue("Retry-After").orElse(null), headers.firstValue("X-Correlation-ID").orElse(null))
    }

    private fun login(
        user: String,
        password: String
    ): Credentials {
        val answer = call("POST", "/api/v1/auth/login", null, wire.encodeToString(Login.serializer(), Login(user, password, UUID.randomUUID().toString())))
        assertEquals(200, answer.status, answer.body)
        return wire.decodeFromString(Credentials.serializer(), answer.body)
    }

    /**
     * Renews alice's and bob's credentials through the refresh endpoint when they expire within [margin]; the
     * renewed credentials must belong to the same subject. Tokens are never logged.
     *
     * @return How many players were renewed.
     */
    protected fun renewIfExpiring(margin: Duration): Int {
        val now = Instant.now()
        var renewed = 0
        if (renewalDue(Instant.parse(alice.expiresAt), now, margin)) {
            alice = refreshed(alice)
            renewed++
        }
        if (renewalDue(Instant.parse(bob.expiresAt), now, margin)) {
            bob = refreshed(bob)
            renewed++
        }
        return renewed
    }

    private fun refreshed(old: Credentials): Credentials {
        val request = wire.encodeToString(RefreshRequest.serializer(), RefreshRequest(checkNotNull(old.refreshToken) { "credentials without a refresh token" }))
        val answer = call("POST", "/api/v1/auth/refresh", null, request)
        check(answer.status == 200) { "credential refresh answered ${answer.status}" }
        val fresh = wire.decodeFromString(Credentials.serializer(), answer.body)
        check(fresh.id == old.id) { "refreshed credentials belong to another subject" }
        return fresh
    }

    protected fun put(
        player: Credentials,
        profile: PersonalProfile,
        path: String = profile.id,
        headers: Map<String, String> = emptyMap()
    ) = call("PUT", "/api/v1/personal/$path", player.token, wire.encodeToString(PersonalProfile.serializer(), profile), headers)

    /** The player's profiles, as the client downloads them. */
    protected fun profiles(player: Credentials): List<PersonalProfile> {
        val answer = call("GET", "/api/v1/personal", player.token)
        assertEquals(200, answer.status, answer.body)
        return wire.decodeFromString(ListSerializer(PersonalProfile.serializer()), answer.body)
    }

    protected fun profile(
        id: String,
        name: String,
        artifacts: List<Artifact>
    ) = PersonalProfile(id, name, artifacts)

    /** A client-only artifact of [project] that the fake Modrinth knows; [file] picks another file of the same project. */
    protected fun artifact(
        project: String,
        file: String = "main"
    ): Artifact {
        val hash = sha512("$project/$file")
        projectsByHash[hash] = project
        return Artifact(project, "v-$project", "$project.jar", hash, 1, null, setOf("1.21.1"), setOf("neoforge"), Classification.CLIENT_ONLY)
    }

    /**
     * What the server must store for a requested artifact, written out independently of the server: the fake
     * Modrinth's version data plus the client-only evidence the save adds.
     */
    protected fun served(requested: Artifact): Artifact =
        Artifact(
            projectId = requested.projectId,
            versionId = "v-${requested.projectId}",
            fileName = "${requested.projectId}.jar",
            sha512 = requested.sha512,
            size = 1,
            url = "https://cdn.modrinth.com/data/${requested.projectId}.jar",
            minecraftVersions = setOf("1.21.1"),
            loaders = setOf("neoforge"),
            classification = Classification.CLIENT_ONLY,
            evidence = listOf(Evidence("modrinth", "Server environment unsupported"))
        )

    /** The fake answer to a project lookup: held, failing or client-only, depending on the id and [providerDown]. */
    private fun project(id: String): Pair<Int, String> {
        projectLookups.computeIfAbsent(id) { AtomicInteger() }.incrementAndGet()
        if (id.startsWith("held")) {
            entered.countDown()
            release.await(30, TimeUnit.SECONDS)
        }
        if (providerDown.get()) return 503 to "{}"
        return 200 to """{"id":"$id","client_side":"required","server_side":"unsupported"}"""
    }

    /** The fake answer to `version_files`: one client-only version per known hash; unknown hashes are left out. */
    private fun versions(request: String): String {
        identifyBodies += request
        identifyHook.get()?.invoke(identifyBodies.size)
        val hashes =
            wire
                .parseToJsonElement(request)
                .jsonObject
                .getValue("hashes")
                .jsonArray
                .map { it.jsonPrimitive.content }
        return buildJsonObject {
            hashes.forEach { hash ->
                val project = projectsByHash[hash] ?: return@forEach
                put(
                    hash,
                    buildJsonObject {
                        put("id", "v-$project")
                        put("project_id", project)
                        put(
                            "files",
                            JsonArray(
                                listOf(
                                    buildJsonObject {
                                        put("hashes", buildJsonObject { put("sha512", hash) })
                                        put("filename", "$project.jar")
                                        put("size", 1)
                                        put("url", "https://cdn.modrinth.com/data/$project.jar")
                                    }
                                )
                            )
                        )
                        put("dependencies", JsonArray(emptyList()))
                        put("game_versions", JsonArray(listOf(JsonPrimitive("1.21.1"))))
                        put("loaders", JsonArray(listOf(JsonPrimitive("neoforge"))))
                    }
                )
            }
        }.toString()
    }

    protected fun lookups(project: String) = projectLookups[project]?.get() ?: 0

    /** Every hash the fake Modrinth was asked to identify. */
    protected fun identifiedHashes(): Set<String> =
        identifyBodies
            .toList()
            .flatMap {
                wire
                    .parseToJsonElement(it)
                    .jsonObject
                    .getValue("hashes")
                    .jsonArray
                    .map { hash -> hash.jsonPrimitive.content }
            }.toSet()

    /** Registers a user-created mod whose file was last seen with [sha512]; returns its registry id. */
    protected fun registerUserCreated(
        sha512: String,
        enabled: Boolean = true
    ): Long =
        sql { statement ->
            statement.executeUpdate(
                "INSERT INTO user_created_mods (scope_key, identity_key, loader, display_name, enabled, last_seen_sha512, created_by, updated_by, created_at, updated_at) " +
                    "VALUES ('global', '${sha512.take(64)}', 'neoforge', 'own mod', $enabled, '$sha512', 'test', 'test', NOW(6), NOW(6))",
                java.sql.Statement.RETURN_GENERATED_KEYS
            )
            statement.generatedKeys.use {
                it.next()
                it.getLong(1)
            }
        }

    protected fun enableUserCreated(id: Long) = sql { it.executeUpdate("UPDATE user_created_mods SET enabled = TRUE WHERE id = $id") }

    /**
     * Checks everything one stored profile consists of against what one of [candidates] (the artifact lists that were
     * submitted) must produce, computed by the test, never read back from the server:
     *
     * - exactly one row with this id, owned by [owner];
     * - its payload, and the entry the owner downloads, equal to [name] and the served artifacts, in submitted order;
     * - exactly one artifact row per distinct project, holding the last artifact listed for it;
     * - every stored artifact authorized by the client's own check ([assertClientAuthorized]).
     *
     * @return The stored profile.
     */
    protected fun assertStored(
        id: String,
        owner: Credentials,
        vararg candidates: List<Artifact>,
        name: String? = null
    ): PersonalProfile {
        val (user, stored) =
            sql { statement ->
                statement.executeQuery("SELECT user_id, payload FROM personal_profiles WHERE id = '$id'").use { rows ->
                    assertTrue(rows.next(), "profile $id is missing")
                    (rows.getString(1) to wire.decodeFromString(PersonalProfile.serializer(), rows.getString(2))).also { assertTrue(!rows.next()) }
                }
            }
        assertEquals(1, count("SELECT COUNT(*) FROM personal_profiles WHERE id = '$id'"), "rows of $id")
        assertEquals(owner.id, user, "owner of $id")
        assertEquals(id, stored.id, "payload id of $id")
        name?.let { assertEquals(it, stored.name, "name of $id") }
        val expected = candidates.map { list -> list.map(::served) }.firstOrNull { it == stored.artifacts }
        assertTrue(expected != null, "stored artifacts of $id match no submitted list: ${stored.artifacts.map { it.sha512.take(8) }}")
        val lastPerProject = LinkedHashMap<String, Artifact>().apply { expected.forEach { put(it.projectId, it) } }
        val children =
            sql { statement ->
                statement.executeQuery("SELECT profile_id, project_id, payload FROM personal_profile_mods WHERE profile_id = '$id'").use { rows ->
                    buildList { while (rows.next()) add(Triple(rows.getString(1), rows.getString(2), rows.getString(3))) }
                }
            }
        assertEquals(lastPerProject.size, children.size, "artifact row count of $id")
        children.forEach { (profileId, project, payload) ->
            assertEquals(id, profileId, "artifact row profile id")
            assertEquals(lastPerProject.getValue(project), wire.decodeFromString(Artifact.serializer(), payload), "artifact row $project of $id")
        }
        val downloaded = profiles(owner).single { it.id == id }
        assertEquals(stored, downloaded, "downloaded profile $id")
        assertClientAuthorized(expected, downloaded)
        return stored
    }

    /** Asserts that every 200 in [answers] has exactly one `profile-saved` audit row, and that there are no others. */
    protected fun assertAuditedOnce(answers: List<Answer>) {
        val saved = answers.filter { it.status == 200 }
        saved.forEach { answer ->
            assertEquals(1, count("SELECT COUNT(*) FROM audit_events WHERE action = 'profile-saved' AND correlation_id = '${answer.correlation}'"), "audit rows of ${answer.correlation}")
        }
        assertEquals(saved.size, count("SELECT COUNT(*) FROM audit_events WHERE action = 'profile-saved'"), "profile-saved audit rows")
    }

    /** Asserts that nothing of [id] was committed: no profile row, no artifact row, no audit event. */
    protected fun assertNothingCommitted(id: String) {
        assertEquals(0, count("SELECT COUNT(*) FROM personal_profiles WHERE id = '$id'"), "profile rows of $id")
        assertEquals(0, count("SELECT COUNT(*) FROM personal_profile_mods WHERE profile_id = '$id'"), "artifact rows of $id")
        assertEquals(0, count("SELECT COUNT(*) FROM audit_events WHERE action = 'profile-saved' AND target = '$id'"), "audit rows of $id")
    }

    protected fun async(
        player: Credentials,
        profile: PersonalProfile
    ): Future<Answer> = pool.submit<Answer> { put(player, profile) }

    /** Sends every save at once, released together by a barrier, and returns the answers in order. */
    protected fun concurrently(saves: List<Pair<Credentials, PersonalProfile>>): List<Answer> {
        val barrier = CyclicBarrier(saves.size)
        val futures =
            saves.map { (player, profile) ->
                pool.submit<Answer> {
                    barrier.await(10, TimeUnit.SECONDS)
                    put(player, profile)
                }
            }
        return futures.map { it.get(60, TimeUnit.SECONDS) }
    }

    protected fun failure(answer: Answer) = wire.decodeFromString(Failure.serializer(), answer.body)

    protected fun deadlock() = CannotAcquireLockException("could not execute statement", SQLTransactionRollbackException("Deadlock found when trying to get lock", "40001", 1213))

    protected fun savedAudits() = count("SELECT COUNT(*) FROM audit_events WHERE action = 'profile-saved'")

    /**
     * Starts [competing] while another transaction holds the row lock of profile [id], and returns it once it is proven
     * blocked on that lock: [awaitLockWait] found it, InnoDB counted a new row lock wait after it started, and it has
     * not finished. On any failure the held save is released, so it does not outlive the test.
     */
    protected fun startBlockedOnProfileLock(
        id: String,
        competing: () -> Future<Answer>
    ): Future<Answer> {
        try {
            val waitsBefore = serverCounter("Innodb_row_lock_waits")
            val pending = competing()
            awaitLockWait(id)
            assertTrue(serverCounter("Innodb_row_lock_waits") > waitsBefore, "no row lock wait began after the competing save of profile $id started")
            assertFalse(pending.isDone, "the competing save of profile $id finished while the row lock was held")
            return pending
        } catch (failure: Throwable) {
            release.countDown()
            throw failure
        }
    }

    /**
     * Waits until another connection of this database is blocked in a locking statement on profile [id] (its
     * `SELECT ... FOR UPDATE` or its `INSERT`) and InnoDB reports that same connection's transaction in LOCK WAIT.
     *
     * information_schema.processlist and the status counters are computed when queried, so they are polled quickly.
     * information_schema.innodb_trx is a cache that InnoDB refreshes only when it was not read for 100 ms: polling it
     * faster keeps showing the state from before the wait began, so it is read only after [TRX_CACHE_REFRESH] of quiet.
     */
    protected fun awaitLockWait(
        id: String,
        timeout: Duration = Duration.ofSeconds(10)
    ) {
        val blocked =
            "p.db = DATABASE() AND p.id <> CONNECTION_ID() AND p.command = 'Query' AND LOCATE('$id', p.info) > 0 " +
                "AND p.info LIKE '%personal_profiles%' AND (p.info LIKE '%for update%' OR p.info LIKE 'insert%')"
        val deadline = System.nanoTime() + timeout.toNanos()

        fun until(
            missing: String,
            pause: Duration,
            found: () -> Boolean
        ) {
            while (!found()) {
                check(System.nanoTime() < deadline) { "no save waited for the row lock of profile $id: $missing" }
                Thread.sleep(pause.toMillis())
            }
        }
        until("no connection was blocked in a locking statement on it", Duration.ofMillis(20)) {
            count("SELECT COUNT(*) FROM information_schema.processlist p WHERE $blocked", "root") > 0 &&
                serverCounter("Innodb_row_lock_current_waits") > 0
        }
        until("InnoDB never reported that connection's transaction in LOCK WAIT", TRX_CACHE_REFRESH) {
            Thread.sleep(TRX_CACHE_REFRESH.toMillis())
            count(
                "SELECT COUNT(*) FROM information_schema.innodb_trx t JOIN information_schema.processlist p ON p.id = t.trx_mysql_thread_id " +
                    "WHERE t.trx_state = 'LOCK WAIT' AND $blocked",
                "root"
            ) > 0
        }
    }

    /** A global MariaDB status counter. */
    protected fun serverCounter(name: String): Long =
        sql("root") { statement -> statement.executeQuery("SHOW GLOBAL STATUS LIKE '$name'").use { if (it.next()) it.getLong(2) else 0L } }

    /** Transactions of this database's connections that currently hold table or row locks. */
    protected fun lockingTransactions() =
        count(
            "SELECT COUNT(*) FROM information_schema.innodb_trx t JOIN information_schema.processlist p ON p.id = t.trx_mysql_thread_id " +
                "WHERE p.db = DATABASE() AND p.id <> CONNECTION_ID() AND t.trx_tables_locked > 0",
            "root"
        )

    /** Messages logged by [logger] at [level] or above while [block] ran. */
    protected fun logged(
        logger: String,
        level: Level = Level.DEBUG,
        block: () -> Unit
    ): List<String> {
        val target = LoggerFactory.getLogger(logger) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val previous = target.level
        target.level = level
        target.addAppender(appender)
        try {
            block()
        } finally {
            target.detachAppender(appender)
            target.level = previous
        }
        return appender.list.map { it.formattedMessage }
    }

    /** Replay messages of the profile save written while [block] ran. */
    protected fun replays(block: () -> Unit) = logged("de.alexandermora.modsync.server.profile", Level.INFO, block).filter { it.contains("replaying") }

    protected fun count(
        query: String,
        user: String = database.username
    ): Int =
        sql(user) { statement ->
            statement.executeQuery(query).use {
                it.next()
                it.getInt(1)
            }
        }

    /**
     * Refuses to go on unless the connection behind [statement] is on this class's own schema in this run's MariaDB
     * container: the server must report the container's host name (its id) as `@@hostname`.
     */
    private fun requireDisposableServer(statement: java.sql.Statement) =
        statement.executeQuery("SELECT DATABASE(), @@hostname").use { rows ->
            check(rows.next() && rows.getString(1) == database.jdbcUrl.substringAfterLast('/') && rows.getString(2) == SharedMariaDb.serverHostname) {
                "fixture reset refused: not this run's disposable test container"
            }
        }

    /** Runs [block] on a new connection; `root` is needed for `information_schema.innodb_trx` (PROCESS privilege). */
    protected fun <T> sql(
        user: String = database.username,
        block: (java.sql.Statement) -> T
    ): T =
        DriverManager.getConnection(database.jdbcUrl, user, database.password).use { connection ->
            connection.createStatement().use(block)
        }

    companion object {
        /** Longest any test request may take before it fails as a timeout. */
        val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(30)

        /** Longer than the 100 ms after which InnoDB refreshes its information_schema.innodb_trx cache on the next read. */
        val TRX_CACHE_REFRESH: Duration = Duration.ofMillis(150)

        /** SHA-512 of [text] in hex. */
        fun sha512(text: String): String = MessageDigest.getInstance("SHA-512").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

        /**
         * Refuses to let fixtures delete anything unless the URL is one [SharedMariaDb] issued in this run (so its
         * container's host and mapped port and a per-class schema it created) and still has that form: a local host, a
         * port and a `test_` schema. Before deleting, the harness also checks the server itself (see `reset`).
         */
        fun requireIsolatedTestDatabase(jdbcUrl: String) {
            val match = Regex("jdbc:mariadb://(localhost|127\\.0\\.0\\.1|\\[::1]|host\\.docker\\.internal):(\\d+)/(test_[a-z0-9_]+)").matchEntire(jdbcUrl)
            check(match != null && SharedMariaDb.issued(jdbcUrl)) { "fixture reset refused: not an isolated local test database of this run" }
        }
    }
}
