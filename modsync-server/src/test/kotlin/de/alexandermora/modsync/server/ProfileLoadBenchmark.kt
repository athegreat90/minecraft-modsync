package de.alexandermora.modsync.server

import ch.qos.logback.classic.Logger
import ch.qos.logback.core.read.ListAppender
import com.zaxxer.hikari.HikariDataSource
import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.PersonalProfile
import de.alexandermora.modsync.protocol.Credentials
import de.alexandermora.modsync.protocol.Failure
import de.alexandermora.modsync.protocol.wire
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.slf4j.LoggerFactory
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.Ordered
import org.springframework.web.filter.OncePerRequestFilter
import java.lang.management.ManagementFactory
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier
import javax.sql.DataSource
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Local load measurement of personal profile saves (Tier 2 in `docs/performance/profile-save-concurrency.md`).
 *
 * [loadMatrix] runs only when `MODSYNC_PROFILE_LOAD=1` is set. Every scenario waits until the server is idle (no
 * request in flight, no connection in use), then starts from its own freshly reset and deterministically seeded
 * fixture, verified right before the first request. Every planned operation is accounted for exactly once (`planned =
 * completed + incomplete + neverStarted`) and every completed one is classified into one terminal [Outcome]. The
 * probe's deltas are taken before any verification query; the database is then checked against what each successful
 * save submitted. A round with an operation still running at its deadline ends the scenario as not qualified. A
 * `candidate` run fails on anything unexpected; a `baseline` run records it and is marked not qualified. Results go to
 * `build/profile-load/<label>.json`, `<label>-requests.csv` (one row per planned operation) and
 * `<label>-warmup.csv`; they are written also when the run is aborted.
 *
 * Settings: `MODSYNC_PROFILE_LOAD_LABEL`, `MODSYNC_PROFILE_LOAD_MODE` (`candidate`|`baseline`),
 * `MODSYNC_PROFILE_LOAD_PROFILE` (`full`|`smoke`), `MODSYNC_PROFILE_LOAD_REQUESTS`, `MODSYNC_PROFILE_LOAD_SEED`.
 */
class ProfileLoadBenchmark : ProfileApiHarness() {
    override val hibernateStatistics = true

    /** HTTP requests the application is serving right now, counted by a test-only filter. */
    private val inFlight = AtomicInteger()

    /** Admission of a tagged request and the start of a new generation exclude each other. */
    private val admission = Any()

    /** The unqualified record of the scenario that failed after its rounds ran, written by [loadMatrix]. */
    private var partialScenario: JsonObject? = null

    /** Test hook: runs after the rounds and the probe, before verification. */
    private var afterRounds: () -> Unit = {}

    /** Test hook: receives the scenario's request ids before its rounds, ahead of the audit mark. */
    private var beforeRounds: (List<String>) -> Unit = {}

    /** Test hook: runs after the rounds, before the probe is read. */
    private var beforeProbeReport: () -> Unit = {}

    /** Milliseconds the last reset waited for the server to become idle. */
    private var lastDrainMillis = 0L

    /** Every reset, the per-test one included, first waits for idleness and starts a new generation under the fence. */
    override fun beforeReset() {
        lastDrainMillis = nextGeneration().first
    }

    override fun initialize(context: GenericApplicationContext) {
        context.registerBean(
            "inFlightRequests",
            OncePerRequestFilter::class.java,
            Supplier {
                // First in the chain, before authentication or any database access: a request of an earlier
                // scenario is refused here, so it can never write into a later scenario's fixture.
                object : OncePerRequestFilter(), Ordered {
                    override fun getOrder() = Ordered.HIGHEST_PRECEDENCE

                    override fun doFilterInternal(
                        request: HttpServletRequest,
                        response: HttpServletResponse,
                        chain: FilterChain
                    ) {
                        val tag = request.getHeader(GENERATION_HEADER)?.toIntOrNull()
                        val admitted =
                            synchronized(admission) {
                                (tag == null || tag == generation).also { if (it) inFlight.incrementAndGet() }
                            }
                        if (!admitted) {
                            response.sendError(HttpServletResponse.SC_GONE)
                            return
                        }
                        try {
                            chain.doFilter(request, response)
                        } finally {
                            inFlight.decrementAndGet()
                        }
                    }
                }
            }
        )
    }

    /** One scenario: its fixture, its writers and what each writer does. */
    data class Spec(
        val table: String,
        val writers: Int,
        val mode: String,
        val sequential: Boolean,
        val artifacts: Int,
        val requests: Int,
        val sample: Boolean = true
    ) {
        val rounds get() = maxOf(1, requests / writers)
        val planned get() = rounds * writers
        val name get() = "$table/$mode/w$writers/${if (sequential) "seq" else "rnd"}/a$artifacts${if (sample) "" else "/nosampler"}"
        val replaces get() = mode.startsWith("replace")
    }

    private var seed = 20261217L
    private var strict = true
    private var generation = 0
    private var roundSeconds = ROUND_SECONDS
    private var heldArtifacts: List<Artifact>? = null
    private val loadArtifacts by lazy { (0 until 200).map { artifact("load-$it") } }
    private val csv = StringBuilder(REQUEST_CSV_HEADER)
    private val warmup = StringBuilder(REQUEST_CSV_HEADER)

    /** The fixture code itself: a declared empty or populated start, exact accounting, and a guarded reset. */
    @Test
    fun benchmarkFixturesStartFromTheDeclaredState() {
        assertFailsWith<IllegalStateException> { requireIsolatedTestDatabase("jdbc:mariadb://db.example.org:3306/modsync") }
        assertFailsWith<IllegalStateException> { requireIsolatedTestDatabase("jdbc:mariadb://localhost:3306/modsync") }
        // The form alone is not enough: a local test_ schema this run did not create is refused too.
        assertFailsWith<IllegalStateException> { requireIsolatedTestDatabase("jdbc:mariadb://localhost:3306/test_lookalike_1") }
        assertFailsWith<IllegalStateException> { requireIsolatedTestDatabase(database.jdbcUrl.replaceAfterLast('/', "test_other_999")) }
        requireIsolatedTestDatabase(database.jdbcUrl)

        val empty = scenario(Spec("empty", 2, "distinct-two-users", false, 0, 2))
        assertEquals(listOf(0, 0, 0), listOf("initialProfiles", "initialArtifactRows", "initialAudits").map { empty.int(it) })
        assertEquals(listOf(2, 2, 0, 0, 2), listOf("planned", "completed", "incomplete", "neverStarted", "SAVED").map { empty.int(it) })

        val populated = scenario(Spec("populated", 2, "replace-same-owner", false, 3, 2))
        assertEquals(listOf(POPULATED_PROFILES + 1, 3, 1), listOf("initialProfiles", "initialArtifactRows", "initialAudits").map { populated.int(it) })
        assertEquals(listOf(2, 2, 0, 2), listOf("planned", "completed", "incomplete", "SAVED").map { populated.int(it) })

        val race = scenario(Spec("empty", 2, "same-id-two-users", false, 0, 2))
        assertEquals(listOf(1, 1, 0), listOf("SAVED", "EXPECTED_CONFLICT", "UNEXPECTED_CONFLICT").map { race.int(it) })

        val drifted = scenario(Spec("populated", 2, "replace-drifted", false, 3, 2))
        assertEquals(4, drifted.int("initialArtifactRows"), "the drifted fixture has one row its payload does not list")
        listOf(empty, populated, race, drifted).forEach { assertEquals("true", it.getValue("qualified").jsonPrimitive.content, it.toString()) }
        assertTrue(listOf(empty, populated, race, drifted).all { it.int("verificationQuestions") > 0 }, "verification ran after the probe closed")
    }

    /**
     * An operation still running at the round deadline makes the scenario not qualified, and the next scenario does
     * not reset the database before the server has finished it: a cancelled client is no proof the server stopped.
     */
    @Test
    fun aRequestStillRunningAtTheDeadlineIsDrainedBeforeTheNextReset() {
        roundSeconds = 2
        heldArtifacts = listOf(artifact("held-drain"))
        try {
            val held = scenario(Spec("empty", 1, "distinct-same-user", false, 1, 2))

            assertEquals(listOf(2, 0, 1, 1), listOf("planned", "completed", "incomplete", "neverStarted").map { held.int(it) })
            assertEquals("false", held.getValue("qualified").jsonPrimitive.content)
            assertEquals("a round had operations still running at its deadline", held.getValue("stopped").jsonPrimitive.content)
            assertEquals(1, inFlight.get(), "the server is still serving the held save")
            heldArtifacts = null
            val next = pool.submit<JsonObject> { scenario(Spec("empty", 1, "distinct-same-user", false, 0, 1)) }
            Thread.sleep(1_500)
            assertFalse(next.isDone, "the next scenario must wait for the held save")
            release.countDown()

            val drained = next.get(60, TimeUnit.SECONDS)
            assertTrue(drained.int("drainMillisBefore") >= 1_500, drained.toString())
            assertEquals("true", drained.getValue("qualified").jsonPrimitive.content, drained.toString())
        } finally {
            roundSeconds = ROUND_SECONDS
            heldArtifacts = null
        }
    }

    /** A request of an earlier scenario is refused before authentication once a new scenario started; the current one passes. */
    @Test
    fun aRequestOfAnEarlierScenarioIsRefusedAtAdmission() {
        scenario(Spec("empty", 1, "distinct-same-user", false, 0, 1))
        val stale = UUID.randomUUID().toString()
        val fresh = UUID.randomUUID().toString()

        val refused = put(alice, profile(stale, "load-stale", emptyList()), headers = mapOf(GENERATION_HEADER to (generation - 1).toString()))
        val admitted = put(alice, profile(fresh, "load-fresh-g$generation", emptyList()), headers = mapOf(GENERATION_HEADER to generation.toString()))

        assertEquals(410, refused.status, refused.body)
        assertEquals(0, count("SELECT COUNT(*) FROM personal_profiles WHERE id = '$stale'"), "the refused request stored nothing")
        assertEquals(200, admitted.status, admitted.body)
        assertEquals(0, inFlight.get())
    }

    /**
     * A scenario that fails after its rounds still exports one row per planned slot and an unqualified partial record:
     * with its outcomes when the failure came after classification (an undecodable stored payload), marked
     * unclassified when it came before (a worker that cannot be stopped, a probe that cannot be read). A warm-up
     * failure keeps its rows and record apart from the measured ones.
     */
    @Test
    fun aScenarioFailingAfterItsRoundsKeepsItsEvidence() {
        fun failing(hook: () -> Unit): Pair<JsonObject, List<List<String>>> {
            val rows = StringBuilder()
            afterRounds = hook
            try {
                assertFails { scenario(Spec("empty", 2, "distinct-same-user", false, 0, 4), rows) }
            } finally {
                afterRounds = {}
            }
            val partial = checkNotNull(partialScenario) { "no partial record" }
            assertEquals(listOf(4, 4, 0, 0), listOf("planned", "completed", "incomplete", "neverStarted").map { partial.int(it) })
            assertEquals("false", partial.getValue("qualified").jsonPrimitive.content)
            assertTrue(
                partial
                    .getValue("failure")
                    .jsonPrimitive.content
                    .isNotBlank()
            )
            assertEquals(emptyList(), exportMismatches(REQUEST_CSV_HEADER + rows, mapOf((partial.getValue("scenario").jsonPrimitive.content to partial.int("generation")) to 4)))
            val exported = rows.lines().filter(String::isNotBlank).map { it.split(',') }
            assertEquals((0 until 4).toList(), exported.map { it[2].toInt() }, "every planned slot is exported")
            return partial to exported
        }

        val (_, decoded) = failing { sql { it.executeUpdate("UPDATE personal_profiles SET payload = '{' WHERE name LIKE 'load-%'") } }
        assertTrue(decoded.all { it[8] == "SAVED" }, "outcomes classified before the failure are kept")

        val (_, early) = failing { error("worker shutdown failed") }
        assertTrue(early.all { it[8] == UNCLASSIFIED }, "outcomes that were never classified are marked as such")

        // Before the probe is read (a sampler that does not stop): every slot is still exported.
        beforeProbeReport = { error("sampler did not stop") }
        val (atProbe, probed) =
            try {
                failing {}
            } finally {
                beforeProbeReport = {}
            }
        assertEquals("false", atProbe.getValue("warmup").jsonPrimitive.content)
        assertTrue(probed.all { it[8] == UNCLASSIFIED })

        // A warm-up failure keeps its rows and its record apart from the measured ones.
        val measuredBefore = csv.length
        val warmupBefore = warmup.length
        afterRounds = { error("warm-up verification failed") }
        try {
            assertFails { scenario(Spec("empty", 2, "distinct-same-user", false, 0, 2), warmup) }
        } finally {
            afterRounds = {}
        }
        assertEquals("true", checkNotNull(partialScenario).getValue("warmup").jsonPrimitive.content)
        assertTrue(warmup.length > warmupBefore, "the warm-up rows went to the warm-up CSV")
        assertEquals(measuredBefore, csv.length, "nothing reached the measured CSV")
    }

    /** The scenario's record with [corrupt] run on the database after its rounds. */
    private fun corrupted(
        spec: Spec,
        corrupt: String?
    ): JsonObject {
        afterRounds = { corrupt?.let { statement -> sql { it.executeUpdate(statement) } } }
        return try {
            scenario(spec)
        } finally {
            afterRounds = {}
        }
    }

    /**
     * Every child row the database matches to a saved profile is accounted for: a healthy profile qualifies; an extra
     * row, a missing row, or a row under any spelling the column collation takes for the id does not.
     */
    @Test
    fun corruptedChildRowsNeverQualify() {
        val spec = Spec("empty", 1, "distinct-same-user", false, 3, 1)
        assertEquals("true", corrupted(spec, null).getValue("qualified").jsonPrimitive.content)
        val saved = "FROM personal_profiles WHERE name LIKE 'load-s0-%'"
        val fullwidthLetters = "abcdef".fold("id") { expression, c -> "REPLACE($expression, '$c', '${'\uFF41' + (c - 'a')}')" }
        val corruptions =
            mapOf(
                "extra row" to "INSERT INTO personal_profile_mods (profile_id, project_id, payload) SELECT id, 'stray', '{}' $saved",
                "missing row" to "DELETE FROM personal_profile_mods LIMIT 1",
                "upper case" to "INSERT INTO personal_profile_mods (profile_id, project_id, payload) SELECT UPPER(id), 'stray', '{}' $saved",
                "fullwidth hyphen" to "INSERT INTO personal_profile_mods (profile_id, project_id, payload) SELECT REPLACE(id, '-', '\uFF0D'), 'stray', '{}' $saved",
                "fullwidth letters" to "INSERT INTO personal_profile_mods (profile_id, project_id, payload) SELECT $fullwidthLetters, 'stray', '{}' $saved",
                "upper case and fullwidth hyphen" to "INSERT INTO personal_profile_mods (profile_id, project_id, payload) SELECT UPPER(REPLACE(id, '-', '\uFF0D')), 'stray', '{}' $saved"
            )
        corruptions.forEach { (name, statement) ->
            val result = corrupted(spec, statement)
            assertEquals("false", result.getValue("qualified").jsonPrimitive.content, "$name: $result")
            if (name !in setOf("extra row", "missing row")) assertTrue("another spelling" in result.getValue("violations").toString(), "$name: $result")
        }
    }

    /**
     * A same-id race qualifies only with ownership evidence: one writer and two competing users qualify; requests that
     * all meet a profile seeded under another owner answer 409 and never count as expected conflicts.
     */
    @Test
    fun sameIdScenariosQualifyOnlyWithOwnershipEvidence() {
        val oneWriter = Spec("empty", 1, "same-id-two-users", false, 0, 3)
        assertEquals("true", scenario(oneWriter).getValue("qualified").jsonPrimitive.content)
        val race = scenario(Spec("empty", 2, "same-id-two-users", false, 0, 4))
        assertEquals("true", race.getValue("qualified").jsonPrimitive.content, race.toString())
        assertEquals(2, race.int("EXPECTED_CONFLICT"), race.toString())

        beforeRounds = { ids -> ids.distinct().forEach { check(put(bob, profile(it, "seeded-g$generation", emptyList())).status == 200) } }
        val seeded =
            try {
                scenario(oneWriter)
            } finally {
                beforeRounds = {}
            }
        assertEquals("false", seeded.getValue("qualified").jsonPrimitive.content, seeded.toString())
        assertEquals(0, seeded.int("EXPECTED_CONFLICT"), seeded.toString())
        assertEquals(3, seeded.int("UNEXPECTED_CONFLICT"), seeded.toString())
    }

    /** Profile ids depend only on the seed and the scenario: not on the scenarios or tests that ran before it. */
    @Test
    fun identifiersDependOnlyOnTheSeedAndTheScenario() {
        val replace = Spec("empty", 1, "replace-same-owner", false, 0, 2)
        val fresh = Spec("empty", 1, "distinct-same-user", false, 0, 2)
        val sequential = Spec("empty", 1, "distinct-same-user", true, 0, 2)

        fun profiles(spec: Spec) =
            StringBuilder()
                .also { scenario(spec, it) }
                .lines()
                .filter(String::isNotBlank)
                .map { it.split(',')[6] }
        val first = listOf(replace, fresh, sequential).map(::profiles)
        val second = listOf(sequential, fresh, replace).map(::profiles).reversed()

        assertEquals(first, second)
        assertTrue(first.flatten().toSet().size == 5, "the replace scenario reuses one id, the others save distinct ids: $first")
    }

    /** Credentials close to expiry are renewed through the refresh endpoint, for the same subject, and keep working. */
    @Test
    fun credentialsAreRenewedThroughTheRefreshEndpoint() {
        val before = alice

        assertEquals(2, renewIfExpiring(Duration.ofDays(1)), "both players are renewed when the margin exceeds their lifetime")
        assertEquals(0, renewIfExpiring(Duration.ofMinutes(1)), "fresh credentials are not renewed again")

        assertEquals(before.id, alice.id)
        assertEquals(200, put(alice, profile(UUID.randomUUID().toString(), "renewed", emptyList())).status)
    }

    /** The load matrix; see the class documentation. */
    @Test
    @EnabledIfEnvironmentVariable(named = "MODSYNC_PROFILE_LOAD", matches = "1")
    fun loadMatrix() {
        val label = System.getenv("MODSYNC_PROFILE_LOAD_LABEL") ?: "run"
        val requests = System.getenv("MODSYNC_PROFILE_LOAD_REQUESTS")?.toInt() ?: 100
        val profile = System.getenv("MODSYNC_PROFILE_LOAD_PROFILE") ?: "full"
        seed = System.getenv("MODSYNC_PROFILE_LOAD_SEED")?.toLong() ?: seed
        strict = (System.getenv("MODSYNC_PROFILE_LOAD_MODE") ?: "candidate") == "candidate"
        // Run-local outputs: fixture self-tests on this instance never reach the measured files.
        listOf(csv, warmup).forEach {
            it.setLength(0)
            it.append(REQUEST_CSV_HEADER)
        }
        val started = Instant.now()
        // Captured before measurement: the run's record must not depend on the database answering after a failure.
        val environment = environment(started, requests)
        var warmupPartial: JsonObject? = null
        val results = mutableListOf<JsonObject>()
        var aborted: String? = null
        try {
            runCatching {
                scenario(Spec("populated", 5, "distinct-two-users", false, 3, 200), warmup)
                (if (profile == "smoke") smokeScenarios(requests) else fullScenarios(requests)).forEach { results += scenario(it) }
            }.onFailure { aborted = it.message ?: it.javaClass.simpleName }.getOrThrow()
        } finally {
            partialScenario?.let { if (it.getValue("warmup").jsonPrimitive.content == "true") warmupPartial = it else results += it }
            val mismatches = exportMismatches(csv.toString(), results.associate { (it.getValue("scenario").jsonPrimitive.content to it.int("generation")) to it.int("planned") })
            val qualified = aborted == null && mismatches.isEmpty() && results.all { it.getValue("qualified").jsonPrimitive.content == "true" }
            Files.createDirectories(Path.of("build/profile-load"))
            Files.writeString(Path.of("build/profile-load/$label-requests.csv"), csv)
            Files.writeString(Path.of("build/profile-load/$label-warmup.csv"), warmup)
            Files.writeString(
                Path.of("build/profile-load/$label.json"),
                buildJsonObject {
                    put("label", label)
                    put("mode", if (strict) "candidate" else "baseline")
                    put("profile", profile)
                    put("qualified", qualified)
                    put("aborted", aborted ?: "")
                    put("exportMismatches", JsonArray(mismatches.map(::JsonPrimitive)))
                    put("environment", environment)
                    warmupPartial?.let { put("warmupPartial", it) }
                    put("scenarios", JsonArray(results))
                }.toString()
            )
            if (strict && aborted == null) assertTrue(qualified, "candidate run had unexpected outcomes; see build/profile-load/$label.json")
        }
    }

    /**
     * Runs one scenario from a fresh fixture: the reset waits until the server is idle and starts a new generation;
     * renew credentials, seed and verify the starting state, run barrier-released rounds on the scenario's own threads,
     * read the probe, stop the threads, then classify, check the database and append one CSV row per planned operation
     * to [rows]. Any failure from the rounds to the probe's close still appends every planned slot, once, and leaves an
     * unqualified [partialScenario].
     */
    private fun scenario(
        spec: Spec,
        rows: StringBuilder = csv
    ): JsonObject {
        partialScenario = null
        reset()
        val current = generation
        val drainMillis = lastDrainMillis
        renewIfExpiring(RENEWAL_MARGIN)
        val fixture = fixture(spec)
        val ledger = Ledger(spec.planned)
        val executor = Executors.newFixedThreadPool(spec.writers)
        val ids = (0 until spec.planned).map { requestId(seed, spec, it) }
        beforeRounds(ids)
        val auditMark = lastAuditId()
        var measured = JsonObject(emptyMap())
        var outcomes = emptyMap<Int, Outcome>()
        var stopped: String? = null
        try {
            val (result, requestRows) =
                ProfileLoadProbe(context, ::serverStatus, { providerNanos.get() to providerRequests.get() }, pool, spec.sample).use { probe ->
                    val (wall, stop) = rounds(spec, ids, fixture.replaced, ledger, executor, current)
                    stopped = stop
                    ledger.close(0 until spec.planned)
                    beforeProbeReport()
                    // Deltas first, so no verification query below is counted as the scenario's work.
                    measured = buildJsonObject { probe.report(this, ledger.completed().count { it.value.put && it.value.status == 200 }) }
                    afterRounds()
                    stopWorkers(executor, spec)
                    verify(Measured(spec, fixture, ledger, wall, stop, measured, current, drainMillis), auditMark) { outcomes = it }
                }
            requestRows.forEach { rows.append(it).append('\n') }
            return result
        } catch (failure: Exception) {
            // Keep what was measured: every planned slot, once, and an unqualified record naming the failure.
            ledger.close(0 until spec.planned)
            requestRows(spec.name, current, ledger, outcomes).forEach { rows.append(it).append('\n') }
            partialScenario = partialRecord(spec.name, spec.mode, current, ledger, measured, stopped, failure, rows === warmup)
            throw failure
        } finally {
            stopWorkers(executor, spec)
        }
    }

    /**
     * Classifies the completed operations, checks the database and builds the scenario's record and CSV rows.
     *
     * @param onClassified Receives the outcomes as soon as they exist, so a later failure still exports them.
     * @return The record and one CSV row per planned slot.
     */
    private fun verify(
        m: Measured,
        auditMark: Long,
        onClassified: (Map<Int, Outcome>) -> Unit
    ): Pair<JsonObject, List<String>> {
        val spec = m.spec
        val completed = m.ledger.completed()
        val beforeVerification = serverStatus().getValue("Questions")
        val outcomes = classify(spec, completed)
        onClassified(outcomes)
        val summary = summarize(m.ledger, outcomes, m.wall)
        val violations = consistency(spec, completed, outcomes, auditMark)
        val result =
            buildJsonObject {
                put("scenario", spec.name)
                put("table", spec.table)
                put("writers", spec.writers)
                put("mode", spec.mode)
                put("ids", if (spec.sequential) "sequential" else "random")
                put("artifacts", spec.artifacts)
                put("generation", m.generation)
                put("initialProfiles", m.fixture.profiles)
                put("initialArtifactRows", m.fixture.artifactRows)
                put("initialAudits", m.fixture.audits)
                put("drainMillisBefore", m.drainMillis)
                summary.forEach { (key, value) -> put(key, value) }
                m.deltas.forEach { (key, value) -> put(key, value) }
                put("verificationQuestions", serverStatus().getValue("Questions") - beforeVerification)
                put("violations", JsonArray(violations.map(::JsonPrimitive)))
                put("stopped", m.stopped ?: "")
                val qualified = m.stopped == null && m.ledger.incomplete() == 0 && m.ledger.neverStarted() == 0 && outcomes.values.none { it.unexpected } && violations.isEmpty()
                put("qualified", qualified)
            }
        val requestRows = requestRows(spec.name, m.generation, m.ledger, outcomes)
        reconcile(requestRows, summary)
        return result to requestRows
    }

    /**
     * Runs the scenario's rounds one after another until all ran, a round left an operation running at its deadline,
     * or the credentials would expire during the next round.
     *
     * @return The summed wall time in seconds, and why the rounds stopped early, if they did.
     */
    private fun rounds(
        spec: Spec,
        ids: List<String>,
        replaced: String?,
        ledger: Ledger,
        executor: ExecutorService,
        current: Int
    ): Pair<Double, String?> {
        var wall = 0.0
        var stopped: String? = null
        var next = 0
        while (stopped == null && next < spec.rounds) {
            if (credentialsExpireWithin(Duration.ofSeconds(roundSeconds + ROUND_CREDENTIAL_SLACK_SECONDS))) {
                stopped = "credentials would expire during the round"
            } else {
                wall += round(spec, next, ids, replaced, ledger, executor, current)
                if (ledger.incomplete() > 0) stopped = "a round had operations still running at its deadline"
            }
            next++
        }
        return wall to stopped
    }

    /**
     * Waits until the server is idle, then starts the next generation while no request is counted, under the same lock
     * the filter admits under: from then on a request of an earlier generation is refused before it reaches anything.
     *
     * @return Milliseconds waited, and the new generation.
     */
    private fun nextGeneration(): Pair<Long, Int> {
        var waited = 0L
        while (true) {
            waited += awaitIdle(DRAIN_LIMIT)
            synchronized(admission) { if (inFlight.get() == 0) return waited to ++generation }
        }
    }

    /**
     * Waits until no request is in flight and no pooled connection is in use, steadily for one second; a request the
     * client gave up on may still be running on the server. Aborts the run when that does not happen within [limit].
     *
     * @return Milliseconds waited.
     */
    private fun awaitIdle(limit: Duration): Long {
        val hikari = context.getBean(DataSource::class.java).unwrap(HikariDataSource::class.java)
        val begin = System.nanoTime()
        var idleSince: Long? = null
        while (true) {
            val now = System.nanoTime()
            if (inFlight.get() == 0 && hikari.hikariPoolMXBean.activeConnections == 0) {
                idleSince = idleSince ?: now
                if (now - idleSince >= IDLE_NANOS) return (now - begin) / 1_000_000
            } else {
                idleSince = null
            }
            check(now - begin < limit.toNanos()) { "server still busy after $limit: ${inFlight.get()} requests, ${hikari.hikariPoolMXBean.activeConnections} connections" }
            Thread.sleep(IDLE_POLL_MILLIS)
        }
    }

    /** Whether alice's or bob's access token expires within [window]. */
    private fun credentialsExpireWithin(window: Duration) = listOf(alice, bob).any { renewalDue(Instant.parse(it.expiresAt), Instant.now(), window) }

    /**
     * Seeds the scenario's fixture: 500 empty profiles of bob in a populated table (same ids in every run with the same
     * seed), plus the profile the replace modes replace, with one artifact row its payload does not list in
     * `replace-drifted`; then checks that exactly that is in the database.
     */
    private fun fixture(spec: Spec): Fixture {
        if (spec.table == "populated") {
            sql { statement ->
                repeat(POPULATED_PROFILES) { n ->
                    val id = UUID.nameUUIDFromBytes("seed/$seed/$n".toByteArray()).toString()
                    val payload = wire.encodeToString(PersonalProfile.serializer(), PersonalProfile(id, "seed-g$generation", emptyList()))
                    statement.addBatch("INSERT INTO personal_profiles (id, user_id, name, payload) VALUES ('$id', '${bob.id}', 'seed-g$generation', '$payload')")
                }
                statement.executeBatch()
            }
        }
        val replaced =
            if (spec.replaces) {
                UUID.nameUUIDFromBytes("replace/$seed/${spec.name}".toByteArray()).toString().also {
                    val answer = put(alice, profile(it, "load-g$generation", loadArtifacts.take(spec.artifacts)))
                    check(answer.status == 200) { "replace fixture: ${answer.status}" }
                    if (spec.mode == "replace-drifted") {
                        sql { s -> s.executeUpdate("INSERT INTO personal_profile_mods (profile_id, project_id, payload) VALUES ('$it', 'drifted-extra', '{}')") }
                    }
                }
            } else {
                null
            }
        val rows = if (replaced == null) 0 else spec.artifacts + if (spec.mode == "replace-drifted") 1 else 0
        val expected = Fixture((if (spec.table == "populated") POPULATED_PROFILES else 0) + (if (replaced != null) 1 else 0), rows, if (replaced != null) 1 else 0, replaced)
        val actual = Fixture(count("SELECT COUNT(*) FROM personal_profiles"), count("SELECT COUNT(*) FROM personal_profile_mods"), savedAudits(), replaced)
        check(actual == expected) { "fixture of ${spec.name}: expected $expected, found $actual" }
        check(count("SELECT COUNT(*) FROM personal_profiles WHERE name NOT LIKE '%-g$generation'") == 0) { "rows of an earlier scenario in ${spec.name}" }
        return actual
    }

    /**
     * What the operation in [slot] submits: a name naming the slot, and in the replace modes a set or order of
     * artifacts that differs from the neighbouring slots', so a stale or lost replacement is visible afterwards.
     */
    private fun submission(
        spec: Spec,
        slot: Int,
        id: String
    ): PersonalProfile = profile(id, "load-s$slot-g$generation", heldArtifacts ?: submittedArtifacts(spec, slot, loadArtifacts))

    /**
     * Releases one operation per writer at once and waits for them; operations still running after the deadline are
     * closed as incomplete. An operation of an earlier scenario never starts. Odd writers are bob in the two-user
     * modes and list profiles in `mixed`.
     *
     * @return The round's wall time in seconds, from the first start to the last completion, or to the deadline when
     * an operation was still running.
     */
    private fun round(
        spec: Spec,
        round: Int,
        ids: List<String>,
        replaced: String?,
        ledger: Ledger,
        executor: ExecutorService,
        current: Int
    ): Double {
        val barrier = CyclicBarrier(spec.writers)
        val slots = round * spec.writers until (round + 1) * spec.writers
        val futures: List<Future<*>> =
            slots.map { slot ->
                val writer = slot - slots.first
                val player = if (spec.mode.endsWith("two-users") && writer % 2 == 1) bob else alice
                val read = spec.mode == "mixed" && writer % 2 == 1
                val id = replaced ?: ids[slot]
                executor.submit {
                    barrier.await(30, TimeUnit.SECONDS)
                    if (generation == current && ledger.start(slot)) ledger.complete(slot, operation(player, id, read, submission(spec, slot, id), current))
                }
            }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(roundSeconds)
        futures.forEach { future -> runCatching { future.get(maxOf(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS) } }
        ledger.close(slots)
        val closedAt = System.nanoTime()
        val started = slots.filter { ledger.startNanos(it) != null }
        if (started.isEmpty()) return 0.0
        val end = started.maxOf { ledger.completedAt(it)?.endNanos ?: closedAt }
        return (end - started.minOf { checkNotNull(ledger.startNanos(it)) }) / 1e9
    }

    /** Runs one save or list and records what came back, or that nothing did. */
    private fun operation(
        player: Credentials,
        id: String,
        read: Boolean,
        submitted: PersonalProfile,
        current: Int
    ): Operation {
        val tag = mapOf(GENERATION_HEADER to current.toString())
        val begin = System.nanoTime()
        val answer = runCatching { if (read) call("GET", "/api/v1/personal", player.token, headers = tag) else put(player, submitted, headers = tag) }
        val end = System.nanoTime()
        return answer.fold(
            { a -> Operation(!read, player.id, id, a.status, null, if (a.status == 503) runCatching { wire.decodeFromString(Failure.serializer(), a.body).code }.getOrNull() else null, a.correlation, begin, end) },
            { e -> Operation(!read, player.id, id, null, if (e is HttpTimeoutException) Outcome.TIMEOUT else Outcome.TRANSPORT_ERROR, null, null, begin, end) }
        )
    }

    /** The terminal outcome of each completed operation, by slot ([classifyOutcomes]). */
    private fun classify(
        spec: Spec,
        operations: List<IndexedValue<Operation>>
    ) = classifyOutcomes(spec.mode, operations, owners(operations.map { it.value.profile }.toSet()))

    /**
     * Checks the database against what each successful save submitted ([persistenceViolations]): owner, exact payload,
     * exact artifact rows, and one audit row per successful save's correlation id with no others.
     */
    private fun consistency(
        spec: Spec,
        completed: List<IndexedValue<Operation>>,
        outcomes: Map<Int, Outcome>,
        auditMark: Long
    ): List<String> {
        val saved =
            completed
                .filter { outcomes[it.index] == Outcome.SAVED }
                .groupBy({ it.value.profile }) { (slot, op) ->
                    val submitted = submission(spec, slot, op.profile)
                    Submission(op.user, submitted.copy(artifacts = submitted.artifacts.map(::served)), op.correlation, slot / spec.writers)
                }
        val audits =
            sql { s ->
                s.executeQuery("SELECT correlation_id, COUNT(*) FROM audit_events WHERE action = 'profile-saved' AND id > $auditMark GROUP BY correlation_id").use { rows ->
                    buildMap<String?, Int> { while (rows.next()) put(rows.getString(1), rows.getInt(2)) }
                }
            }
        check(count("SELECT COUNT(*) FROM personal_profiles WHERE name NOT LIKE '%-g$generation'") == 0) { "rows of an earlier scenario appeared during generation $generation" }
        return persistenceViolations(saved, stored(saved.keys), audits, audits.values.sum())
    }

    /** What the database holds for [ids]: owner, decoded payload and artifact rows (`null` for a row that does not decode). */
    private fun stored(ids: Set<String>): Map<String, StoredProfile> {
        if (ids.isEmpty()) return emptyMap()
        val list = ids.joinToString { "'$it'" }
        // The database decides which child rows belong to a profile, through the same collation as its foreign key, and
        // compares the stored spelling byte for byte: every matched row is counted, only exact spellings are filed, so
        // a row under any spelling the collation takes for the id shows as a count mismatch.
        val children =
            sql { s ->
                s
                    .executeQuery(
                        "SELECT p.id, CAST(c.profile_id AS BINARY) = CAST(p.id AS BINARY), c.project_id, c.payload FROM personal_profile_mods c " +
                            "JOIN personal_profiles p ON c.profile_id = p.id WHERE p.id IN ($list)"
                    ).use { rows ->
                        buildList { while (rows.next()) add(ChildRow(rows.getString(1), rows.getBoolean(2), rows.getString(3), rows.getString(4))) }
                    }
            }
        val raw = children.groupingBy { it.parent }.eachCount()
        val exact = children.filter { it.exact }.groupBy({ it.parent }) { it.project to runCatching { wire.decodeFromString(Artifact.serializer(), it.payload) }.getOrNull() }
        return sql { s ->
            s.executeQuery("SELECT id, user_id, payload, name FROM personal_profiles WHERE id IN ($list)").use { rows ->
                buildMap {
                    while (rows.next()) {
                        val id = rows.getString(1)
                        put(id, StoredProfile(rows.getString(2), wire.decodeFromString(PersonalProfile.serializer(), rows.getString(3)), exact[id].orEmpty().toMap(), rows.getString(4), raw[id] ?: 0))
                    }
                }
            }
        }
    }

    private fun lastAuditId(): Long =
        sql { s ->
            s.executeQuery("SELECT COALESCE(MAX(id), 0) FROM audit_events").use {
                it.next()
                it.getLong(1)
            }
        }

    private fun owners(ids: Set<String>): Map<String, String> {
        if (ids.isEmpty()) return emptyMap()
        return sql { statement ->
            statement.executeQuery("SELECT id, user_id FROM personal_profiles WHERE id IN (${ids.joinToString { "'$it'" }})").use { rows -> buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2)) } }
        }
    }

    /** The run's conditions, recorded with the results (no host names or paths). */
    private fun environment(
        started: Instant,
        requests: Int
    ) = runEnvironment(started, seed, requests, context.getBean(DataSource::class.java).unwrap(HikariDataSource::class.java), hibernateStatistics) { query ->
        sql { s ->
            s.executeQuery(query).use {
                it.next()
                it.getString(1)
            }
        }
    }

    /** MariaDB status counters of the whole server (the test database is the only one in use). */
    private fun serverStatus(): Map<String, Long> =
        sql("root") { statement ->
            statement.executeQuery("SHOW GLOBAL STATUS WHERE Variable_name IN (${SERVER_COUNTERS.joinToString { "'$it'" }})").use { rows ->
                buildMap { while (rows.next()) put(rows.getString(1), rows.getLong(2)) }
            }
        }
}

/** The verified starting state of a scenario. */
private data class Fixture(
    val profiles: Int,
    val artifactRows: Int,
    val audits: Int,
    val replaced: String?
)

/** What a scenario measured, before verification. */
private class Measured(
    val spec: ProfileLoadBenchmark.Spec,
    val fixture: Fixture,
    val ledger: Ledger,
    val wall: Double,
    val stopped: String?,
    val deltas: JsonObject,
    val generation: Int,
    val drainMillis: Long
)

/** A child row the database matched to a profile: the profile's id, whether the row spells it exactly, and the row. */
private class ChildRow(
    val parent: String,
    val exact: Boolean,
    val project: String,
    val payload: String
)

private const val POPULATED_PROFILES = 500

/** The generation a benchmark request belongs to; the server-side fence refuses any other with 410. */
private const val GENERATION_HEADER = "X-Benchmark-Generation"
private const val ROUND_SECONDS = 120L

/** A round starts only while both access tokens stay valid for its whole deadline plus this. */
private const val ROUND_CREDENTIAL_SLACK_SECONDS = 60L
private const val IDLE_POLL_MILLIS = 20L
private val IDLE_NANOS = TimeUnit.SECONDS.toNanos(1)
private val DRAIN_LIMIT: Duration = Duration.ofSeconds(120)

/** Credentials are renewed before a scenario when they expire within this. */
private val RENEWAL_MARGIN: Duration = Duration.ofMinutes(15)

/**
 * The id the [n]th operation saves (a replace scenario saves its fixture's instead): one per operation, one per round
 * in the same-id modes. It depends only on the seed and the scenario, never on the generation or what ran before.
 */
private fun requestId(
    seed: Long,
    spec: ProfileLoadBenchmark.Spec,
    n: Int
): String {
    val key = if (spec.mode.startsWith("same-id")) n / spec.writers else n
    if (spec.sequential) return "%08x-0000-4000-8000-%012d".format(Random("$seed/${spec.name}".hashCode()).nextInt(), key)
    return UUID.nameUUIDFromBytes("request/$seed/${spec.name}/$key".toByteArray()).toString()
}

/** Stops the scenario's client threads; if they cannot be stopped the run is aborted before any reset. */
private fun stopWorkers(
    executor: ExecutorService,
    spec: ProfileLoadBenchmark.Spec
) {
    executor.shutdownNow()
    check(executor.awaitTermination(60, TimeUnit.SECONDS)) { "client threads of ${spec.name} were still running" }
}

/** The artifacts [slot] submits: none, the pool's first ones, or in the replace modes a rotation that differs per slot. */
private fun submittedArtifacts(
    spec: ProfileLoadBenchmark.Spec,
    slot: Int,
    pool: List<Artifact>
): List<Artifact> =
    when {
        spec.artifacts == 0 -> emptyList()
        !spec.replaces -> pool.take(spec.artifacts)
        spec.artifacts * 2 > pool.size -> (slot % spec.artifacts).let { pool.take(spec.artifacts).let { all -> all.drop(it) + all.take(it) } }
        else -> List(spec.artifacts) { pool[(slot + it) % (spec.artifacts * 2)] }
    }

private fun JsonObject.int(key: String) = getValue(key).jsonPrimitive.content.toInt()
