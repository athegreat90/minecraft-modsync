package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.ModRelease
import de.alexandermora.modsync.domain.ReleaseType
import de.alexandermora.modsync.domain.UpdateStatus
import de.alexandermora.modsync.domain.inventoryDigest
import de.alexandermora.modsync.protocol.AgentCapability
import de.alexandermora.modsync.protocol.Enrollment
import de.alexandermora.modsync.protocol.Heartbeat
import de.alexandermora.modsync.protocol.ServerRegistration
import de.alexandermora.modsync.protocol.SnapshotBatch
import de.alexandermora.modsync.protocol.SnapshotBegin
import de.alexandermora.modsync.protocol.Transfer
import de.alexandermora.modsync.protocol.UpdateClaim
import de.alexandermora.modsync.protocol.UpdateClaimResponse
import de.alexandermora.modsync.protocol.UpdateJobState
import de.alexandermora.modsync.protocol.UpdateReport
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.server.agent.AgentService
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.modupdate.ModUpdateCheck
import de.alexandermora.modsync.server.modupdate.ModUpdateCheckRepository
import de.alexandermora.modsync.server.modupdate.ModUpdateEntry
import de.alexandermora.modsync.server.modupdate.ModUpdateJobCreated
import de.alexandermora.modsync.server.modupdate.ModUpdateJobEntity
import de.alexandermora.modsync.server.modupdate.ModUpdateJobsView
import de.alexandermora.modsync.server.modupdate.ModUpdatePlanEntity
import de.alexandermora.modsync.server.modupdate.ModUpdatePreview
import de.alexandermora.modsync.server.modupdate.ModUpdateStore
import jakarta.persistence.EntityManagerFactory
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The life of an update job against the real application: preview, approval, the agent's claim and reports, rollback. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ModUpdateJobIntegrationTest {
    private val database = SharedMariaDb.forClass(ModUpdateJobIntegrationTest::class.java)
    private val state: Path = Files.createTempDirectory("modsync-modjob-test")
    private lateinit var context: ConfigurableApplicationContext
    private lateinit var base: String
    private lateinit var browser: TestBrowser
    private val adminPassword = "fixture-only-bootstrap-password"
    private val old = "a".repeat(128)
    private val newer = "b".repeat(128)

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
        browser = TestBrowser(base)
        browser.signIn("admin", adminPassword)
    }

    @AfterAll fun stop() {
        context.close()
        state.toFile().deleteRecursively()
    }

    /** A server with an enrolled agent, one installed mod and a stored check offering an update for it. */
    private inner class Fixture(
        sharing: Fixture? = null
    ) {
        val agents: AgentService = context.getBean(AgentService::class.java)
        private val inventory = context.getBean(InventoryService::class.java)
        val agent: String = sharing?.agent ?: UUID.randomUUID().toString()
        val token: String = sharing?.token ?: agents.enroll(Enrollment(agents.createEnrollment("test", 600).token, agent)).token
        val server = inventory.registerServer("test", ServerRegistration("job-${UUID.randomUUID()}", "1.21.1"))
        val generation = agents.transfer("test", server, Transfer(agent, "main")).generation
        val path = "/ui/api/servers/$server/mod-updates"

        init {
            val entries = listOf(ModEntry("mod-1.jar", old, 10))
            val scan = UUID.randomUUID().toString()
            inventory.begin(agent, SnapshotBegin(server, scan, generation, 1, Instant.now().toString(), inventoryDigest(entries), 1))
            inventory.batch(agent, scan, SnapshotBatch(0, entries))
            inventory.commit(agent, scan)
            val release = ModRelease("v2", "2.0", ReleaseType.RELEASE, "2026-01-02T00:00:00Z", "mod-2.jar", 20, newer, "https://cdn.modrinth.com/data/proj/mod-2.jar")
            val entry = ModUpdateEntry("mod-1.jar", old, "mod", UpdateStatus.UPDATE_AVAILABLE, "MODRINTH", "proj", "1.0", "v1", release)
            context.getBean(ModUpdateCheckRepository::class.java).save(ModUpdateCheck(server, scan, Instant.now(), wire.encodeToString(listOf(entry))))
        }

        fun heartbeat(vararg capabilities: AgentCapability) =
            assertEquals(200, api("heartbeat", wire.encodeToString(Heartbeat(capabilities = mapOf(server to capabilities.toSet())))).statusCode())

        fun ready() {
            heartbeat(AgentCapability.INVENTORY, AgentCapability.MOD_UPDATE, AgentCapability.MOD_ROLLBACK)
            assertEquals(200, browser.call("PUT", "$path/enabled", """{"enabled":true}""").statusCode())
        }

        fun api(
            route: String,
            body: String = ""
        ): HttpResponse<String> {
            val request =
                HttpRequest
                    .newBuilder(URI("$base/api/v1/agent/$route"))
                    .header("X-ModSync-Protocol", "1")
                    .header("X-ModSync-Version", "0.3.1")
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer $token")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build()
            return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        }

        fun preview(): ModUpdatePreview {
            val response = browser.call("POST", "$path/plans", """{"choices":[{"sha512":"$old","versionId":"v2"}]}""")
            assertEquals(200, response.statusCode(), response.body())
            return wire.decodeFromString(response.body())
        }

        fun approve(
            plan: String,
            key: String = UUID.randomUUID().toString()
        ) = browser.call("POST", "$path/jobs", """{"planId":"$plan","idempotencyKey":"$key"}""")

        fun job(response: HttpResponse<String>): String {
            assertEquals(202, response.statusCode(), response.body())
            return wire.decodeFromString<ModUpdateJobCreated>(response.body()).jobId
        }

        fun claim(): UpdateClaim? = wire.decodeFromString<UpdateClaimResponse>(api("update-jobs/claim").body()).job

        fun report(
            claim: UpdateClaim,
            next: UpdateJobState,
            fence: Long = claim.fence
        ) = api("update-jobs/${claim.jobId}/reports", wire.encodeToString(UpdateReport(fence, generation, next, 1, 1))).statusCode()

        fun jobs(): ModUpdateJobsView = wire.decodeFromString(browser.call("GET", "$path/jobs").body())
    }

    @Test fun anApprovedUpdateRunsOnceAndCanBeRolledBack() {
        val fixture = Fixture()
        fixture.ready()
        val plan = assertNotNull(fixture.preview().plan)
        assertEquals("mod-1.jar", plan.operations.single().replaces)

        val key = UUID.randomUUID().toString()
        val job = fixture.job(fixture.approve(plan.id, key))
        assertEquals(job, fixture.job(fixture.approve(plan.id, key)), "a retried approval returns the same job")
        assertEquals(409, fixture.approve(plan.id).statusCode(), "a plan is approved once")
        val second = assertNotNull(fixture.preview().plan)
        assertEquals(409, fixture.approve(second.id).statusCode(), "one unfinished job per server")

        val claim = assertNotNull(fixture.claim())
        assertEquals(job, claim.jobId)
        assertEquals(409, fixture.report(claim, UpdateJobState.COMPLETED), "files cannot be done before they were applied")
        listOf(UpdateJobState.PREPARING, UpdateJobState.APPLYING).forEach { assertEquals(200, fixture.report(claim, it)) }
        assertEquals(409, browser.call("POST", "${fixture.path}/jobs/$job/cancel").statusCode(), "too late to cancel")

        val resumed = assertNotNull(fixture.claim(), "an agent that restarted gets its job back")
        assertEquals(UpdateJobState.APPLYING, resumed.state)
        assertEquals(409, fixture.report(resumed, UpdateJobState.RECONCILING, claim.fence), "the earlier claim is silenced")
        listOf(UpdateJobState.RECONCILING, UpdateJobState.COMPLETED).forEach { assertEquals(200, fixture.report(resumed, it)) }
        assertEquals(200, fixture.report(resumed, UpdateJobState.COMPLETED), "a repeated final report is accepted")
        assertNull(fixture.claim())

        val finished = fixture.jobs().jobs.single()
        assertTrue(finished.rollbackable)
        val rollback = fixture.job(browser.call("POST", "${fixture.path}/jobs/$job/rollback", """{"idempotencyKey":"${UUID.randomUUID()}"}"""))
        val undo = assertNotNull(fixture.claim())
        assertEquals(job, undo.sourceJobId)
        listOf(UpdateJobState.PREPARING, UpdateJobState.APPLYING, UpdateJobState.RECONCILING, UpdateJobState.COMPLETED)
            .forEach { assertEquals(200, fixture.report(undo, it)) }

        val history = fixture.jobs().jobs
        assertEquals(listOf(rollback, job), history.map { it.id })
        assertEquals(UpdateJobState.ROLLED_BACK, history.last().state)
        assertTrue(history.none { it.rollbackable })
    }

    /** The store reads back what the approval wrote, and a locked job keeps a second transaction waiting until the first one ends. */
    @Test fun theStoreReadsWhatWasWrittenAndHoldsTheJobLockUntilTheTransactionEnds() {
        val fixture = Fixture()
        fixture.ready()
        val plan = assertNotNull(fixture.preview().plan)
        val key = UUID.randomUUID().toString()
        val job = fixture.job(fixture.approve(plan.id, key))
        val store = context.getBean(ModUpdateStore::class.java)
        val tx = TransactionTemplate(context.getBean(PlatformTransactionManager::class.java))

        val stored = assertNotNull(store.jobByKey(key))
        assertEquals(listOf(job, fixture.server, fixture.agent, plan.id), listOf(stored.id, stored.serverId, stored.agentId, stored.planId))
        assertEquals(UpdateJobState.QUEUED, stored.state)
        assertNull(store.jobByKey(UUID.randomUUID().toString()))
        val em = context.getBean(EntityManagerFactory::class.java).createEntityManager()
        try {
            val row = assertNotNull(em.find(ModUpdateJobEntity::class.java, job))
            assertEquals(listOf(key, fixture.server, "QUEUED", "UPDATE"), listOf(row.idempotencyKey, row.activeServer, row.state, row.kind))
            assertNull(row.report)
            assertTrue(assertNotNull(em.find(ModUpdatePlanEntity::class.java, plan.id)).payload.contains(plan.id))
        } finally {
            em.close()
        }
        assertEquals(plan.id, assertNotNull(store.plan(plan.id)).id)
        assertNull(store.plan(UUID.randomUUID().toString()))
        assertTrue(store.planUsed(plan.id))
        assertFalse(store.planUsed(UUID.randomUUID().toString()))
        assertEquals(listOf(job), store.history(fixture.server).map { it.id })
        val settings = assertNotNull(store.settings(fixture.server))
        assertEquals(fixture.agent, settings.agentId)
        assertTrue(settings.allowed)
        assertEquals(setOf(AgentCapability.INVENTORY, AgentCapability.MOD_UPDATE, AgentCapability.MOD_ROLLBACK), settings.capabilities)
        assertNull(store.settings(UUID.randomUUID().toString()))
        assertEquals(job, tx.execute { store.lockActiveJob(fixture.server)?.id })
        assertEquals(job, tx.execute { store.lockClaimable(fixture.agent)?.id })
        assertEquals(fixture.agent, tx.execute { store.lockSettings(fixture.server)?.agentId })

        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first =
                pool.submit(
                    Callable {
                        tx.execute {
                            store.lockJob(job)?.id.also {
                                holding.countDown()
                                release.await(20, TimeUnit.SECONDS)
                            }
                        }
                    }
                )
            assertTrue(holding.await(20, TimeUnit.SECONDS))
            val second = pool.submit(Callable { tx.execute { store.lockJob(job)?.id }.also { finished.set(true) } })

            Thread.sleep(1000)
            assertFalse(finished.get(), "the second transaction must wait for the lock")
            release.countDown()
            assertEquals(job, first.get(20, TimeUnit.SECONDS))
            assertEquals(job, second.get(20, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun writingNeedsBothTheAdministratorAndTheAgent() {
        val fixture = Fixture()
        val plan = assertNotNull(fixture.preview().plan)
        assertEquals(409, fixture.approve(plan.id).statusCode(), "not enabled")

        browser.call("PUT", "${fixture.path}/enabled", """{"enabled":true}""")
        fixture.heartbeat(AgentCapability.INVENTORY)
        assertEquals(409, fixture.approve(plan.id).statusCode(), "the agent is read-only")
        assertEquals(false, fixture.jobs().agentCanUpdate)
    }

    @Test fun aQueuedJobIsCancelledWhenUpdatesAreSwitchedOff() {
        val fixture = Fixture()
        fixture.ready()
        fixture.job(fixture.approve(assertNotNull(fixture.preview().plan).id))
        assertEquals(409, runCatching { fixture.agents.transfer("test", fixture.server, Transfer(fixture.agent, "main")) }.fold({ 200 }, { 409 }))

        browser.call("PUT", "${fixture.path}/enabled", """{"enabled":false}""")

        assertEquals(
            UpdateJobState.CANCELLED,
            fixture
                .jobs()
                .jobs
                .single()
                .state
        )
        assertNull(fixture.claim())
    }

    @Test fun aJobNeedingAPersonBlocksTheServerUntilClosed() {
        val fixture = Fixture()
        fixture.ready()
        val job = fixture.job(fixture.approve(assertNotNull(fixture.preview().plan).id))
        val claim = assertNotNull(fixture.claim())
        val close = "${fixture.path}/jobs/$job/close"
        assertEquals(409, browser.call("POST", close).statusCode(), "the agent is still working")
        listOf(UpdateJobState.PREPARING, UpdateJobState.APPLYING, UpdateJobState.MANUAL_INTERVENTION_REQUIRED)
            .forEach { assertEquals(200, fixture.report(claim, it)) }
        assertNull(fixture.claim())

        assertEquals(200, browser.call("POST", close).statusCode())

        assertEquals(
            UpdateJobState.FAILED,
            fixture
                .jobs()
                .jobs
                .single()
                .state
        )
    }

    @Test fun anOlderUpdateIsRolledBackOnlyWhenNoLaterJobTouchedFiles() {
        val fixture = Fixture()
        fixture.ready()

        fun run(vararg states: UpdateJobState): String {
            val job = fixture.job(fixture.approve(assertNotNull(fixture.preview().plan).id))
            val claim = assertNotNull(fixture.claim())
            states.forEach { assertEquals(200, fixture.report(claim, it)) }
            return job
        }
        val first = run(UpdateJobState.PREPARING, UpdateJobState.APPLYING, UpdateJobState.RECONCILING, UpdateJobState.COMPLETED)
        run(UpdateJobState.PREPARING, UpdateJobState.FAILED)
        assertEquals(
            listOf(first),
            fixture
                .jobs()
                .jobs
                .filter { it.rollbackable }
                .map { it.id },
            "the failed job changed nothing"
        )

        val broken = run(UpdateJobState.PREPARING, UpdateJobState.APPLYING, UpdateJobState.MANUAL_INTERVENTION_REQUIRED)
        assertEquals(200, browser.call("POST", "${fixture.path}/jobs/$broken/close").statusCode())

        assertTrue(fixture.jobs().jobs.none { it.rollbackable }, "the closed job may have changed files")
        val rollback = browser.call("POST", "${fixture.path}/jobs/$first/rollback", """{"idempotencyKey":"${UUID.randomUUID()}"}""")
        assertEquals(409, rollback.statusCode())
    }

    @Test fun reassigningAServerWithdrawsThePermissionToUpdateIt() {
        val fixture = Fixture()
        fixture.ready()

        fixture.agents.transfer("test", fixture.server, Transfer(fixture.agent, "other"))

        assertEquals(false, fixture.jobs().allowed)
        assertEquals(false, fixture.jobs().agentCanUpdate)
    }

    @Test fun aServerThatStaysRunningDoesNotHoldBackAnother() {
        val first = Fixture()
        val second = Fixture(first)
        val both = setOf(AgentCapability.MOD_UPDATE)
        val heartbeat = Heartbeat(capabilities = mapOf(first.server to both, second.server to both))
        assertEquals(200, first.api("heartbeat", wire.encodeToString(heartbeat)).statusCode())
        val jobs =
            listOf(first, second).map {
                browser.call("PUT", "${it.path}/enabled", """{"enabled":true}""")
                it.job(it.approve(assertNotNull(it.preview().plan).id))
            }

        val claim = assertNotNull(first.claim())
        assertEquals(jobs[0], claim.jobId)
        assertEquals(200, first.report(claim, UpdateJobState.WAITING_FOR_SERVER_STOP))

        assertEquals(jobs[1], assertNotNull(first.claim()).jobId)
    }

    @Test fun revokingTheAgentWhileItAppliesNeedsAPerson() {
        val fixture = Fixture()
        fixture.ready()
        fixture.job(fixture.approve(assertNotNull(fixture.preview().plan).id))
        val claim = assertNotNull(fixture.claim())
        listOf(UpdateJobState.PREPARING, UpdateJobState.APPLYING).forEach { assertEquals(200, fixture.report(claim, it)) }

        fixture.agents.revoke("test", fixture.agent)

        val job = fixture.jobs().jobs.single()
        assertEquals(UpdateJobState.MANUAL_INTERVENTION_REQUIRED, job.state)
        assertNull(job.completedAt)
    }

    @Test fun revokingTheAgentCancelsAJobThatChangedNothing() {
        val fixture = Fixture()
        fixture.ready()
        fixture.job(fixture.approve(assertNotNull(fixture.preview().plan).id))

        fixture.agents.revoke("test", fixture.agent)

        assertEquals(
            UpdateJobState.CANCELLED,
            fixture
                .jobs()
                .jobs
                .single()
                .state
        )
    }

    @Test fun aSelectionThatCannotBeInstalledExplainsWhy() {
        val fixture = Fixture()
        val response = browser.call("POST", "${fixture.path}/plans", """{"choices":[{"sha512":"$old","versionId":"other"}]}""")

        val preview = wire.decodeFromString<ModUpdatePreview>(response.body())

        assertNull(preview.plan)
        assertEquals(listOf("mod has no installable update with that version"), preview.problems)
        assertEquals(400, browser.call("POST", "${fixture.path}/plans", """{"choices":[]}""").statusCode())
    }
}
