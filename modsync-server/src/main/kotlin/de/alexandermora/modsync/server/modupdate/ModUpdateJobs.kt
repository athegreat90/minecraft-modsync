package de.alexandermora.modsync.server.modupdate

import de.alexandermora.modsync.domain.uuid
import de.alexandermora.modsync.protocol.AgentCapability
import de.alexandermora.modsync.protocol.UpdateClaim
import de.alexandermora.modsync.protocol.UpdateJobKind
import de.alexandermora.modsync.protocol.UpdateJobState
import de.alexandermora.modsync.protocol.UpdateJobState.APPLYING
import de.alexandermora.modsync.protocol.UpdateJobState.COMPLETED
import de.alexandermora.modsync.protocol.UpdateJobState.FAILED
import de.alexandermora.modsync.protocol.UpdateJobState.MANUAL_INTERVENTION_REQUIRED
import de.alexandermora.modsync.protocol.UpdateJobState.PREPARING
import de.alexandermora.modsync.protocol.UpdateJobState.QUEUED
import de.alexandermora.modsync.protocol.UpdateJobState.RECONCILING
import de.alexandermora.modsync.protocol.UpdateJobState.ROLLED_BACK
import de.alexandermora.modsync.protocol.UpdateJobState.ROLLING_BACK
import de.alexandermora.modsync.protocol.UpdateJobState.WAITING_FOR_SERVER_STOP
import de.alexandermora.modsync.protocol.UpdateOperation
import de.alexandermora.modsync.protocol.UpdatePlan
import de.alexandermora.modsync.protocol.UpdateReport
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.common.notFound
import de.alexandermora.modsync.server.common.reject
import de.alexandermora.modsync.server.common.requireState
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.publication.PublicationPersistence
import de.alexandermora.modsync.server.usercreated.UserCreatedLookup
import kotlinx.serialization.Serializable
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

private val LEASE: Duration = Duration.ofMinutes(2)
private val KEY_PATTERN = Regex("[A-Za-z0-9-]{8,64}")
private const val MAX_DETAIL = 500
private const val PUBLICATION_HISTORY = 50

/** Where a report may take a job from each state; repeating the current state only refreshes progress. */
private val TRANSITIONS: Map<UpdateJobState, Set<UpdateJobState>> =
    mapOf(
        QUEUED to setOf(WAITING_FOR_SERVER_STOP, PREPARING, FAILED),
        WAITING_FOR_SERVER_STOP to setOf(WAITING_FOR_SERVER_STOP, PREPARING, FAILED),
        PREPARING to setOf(PREPARING, WAITING_FOR_SERVER_STOP, APPLYING, FAILED),
        APPLYING to setOf(APPLYING, RECONCILING, ROLLING_BACK, MANUAL_INTERVENTION_REQUIRED),
        RECONCILING to setOf(RECONCILING, COMPLETED, MANUAL_INTERVENTION_REQUIRED),
        ROLLING_BACK to setOf(ROLLING_BACK, ROLLED_BACK, MANUAL_INTERVENTION_REQUIRED)
    )

/**
 * A job as the administrator sees it.
 *
 * @property id Job UUID.
 * @property kind Update or rollback.
 * @property state Current state.
 * @property actor Who approved it.
 * @property createdAt Approval time.
 * @property completedAt When it finished.
 * @property completed Files finished in the current step.
 * @property total Files in the current step.
 * @property currentFile File the agent is working on.
 * @property detail What the agent last said, for example why it failed.
 * @property operations Approved file changes.
 * @property agentResponding Whether the agent reported recently.
 * @property cancellable Whether it can still be cancelled.
 * @property rollbackable Whether its files can be restored now.
 * @property publication What automatic publication did with the resulting inventory, separately from the installation.
 */
@Serializable
data class ModUpdateJobView(
    val id: String,
    val kind: UpdateJobKind,
    val state: UpdateJobState,
    val actor: String,
    val createdAt: String,
    val completedAt: String?,
    val completed: Int,
    val total: Int,
    val currentFile: String?,
    val detail: String?,
    val operations: List<UpdateOperation>,
    val agentResponding: Boolean,
    val cancellable: Boolean,
    val rollbackable: Boolean,
    val publication: String?
)

/**
 * Update jobs of one server and whether it accepts new ones.
 *
 * @property allowed Whether an administrator allowed updates.
 * @property agentCanUpdate Whether the assigned agent is configured to update.
 * @property jobs Newest first.
 */
@Serializable
data class ModUpdateJobsView(
    val allowed: Boolean,
    val agentCanUpdate: Boolean,
    val jobs: List<ModUpdateJobView>
)

/**
 * Lifecycle of update jobs. Every change locks the row it depends on, and no transaction waits for a download or a file.
 *
 * @property store Plans and jobs.
 * @property inventory Accepted inventories.
 * @property userCreated A file registered as user-created after the preview is no longer replaced.
 * @property publications What happened to the inventory a job produced.
 * @property audit Audit trail.
 */
@Service
class ModUpdateJobs(
    private val store: ModUpdateStore,
    private val inventory: InventoryService,
    private val userCreated: UserCreatedLookup,
    private val publications: PublicationPersistence,
    private val audit: AuditService
) {
    /**
     * Approves a plan. Repeating the request with the same key returns the job it already created.
     *
     * @param actor Administrator approving.
     * @param serverId Server UUID.
     * @param planId Plan from the preview.
     * @param key Idempotency key chosen by the caller.
     * @return Job UUID; 409 when the plan no longer matches the server or another job is unfinished.
     */
    @Transactional
    fun create(
        actor: String,
        serverId: String,
        planId: String,
        key: String
    ): String {
        require(KEY_PATTERN.matches(key))
        val settings = store.lockSettings(serverId) ?: notFound()
        existing(key, serverId, UpdateJobKind.UPDATE) { it.planId == planId }?.let { return it }
        val plan = store.plan(uuid(planId))?.takeIf { it.serverId == serverId } ?: notFound()
        requireState(Instant.parse(plan.expiresAt).isAfter(Instant.now()), "The preview expired; preview again")
        requireState(!store.planUsed(plan.id), "This preview was already approved")
        val agent = writableAgent(settings, AgentCapability.MOD_UPDATE)
        val server = inventory.server(serverId)
        requireState(settings.snapshotId == plan.scanId, "The inventory changed; preview again")
        requireState(settings.generation == plan.generation, "The server was reassigned; preview again")
        requireState(
            server.minecraftVersion == plan.minecraftVersion && server.loader == plan.loader && server.loaderVersion == plan.loaderVersion,
            "The server's Minecraft or loader version changed; preview again"
        )
        val replaced = plan.operations.mapNotNull { it.replacesSha512 }.toSet()
        val entries = inventory.entries(plan.scanId).filter { it.sha512 in replaced }
        requireState(userCreated.match(serverId, entries).isEmpty(), "A selected file is now registered as user-created")
        return start(actor, serverId, key, UpdateJobKind.UPDATE, plan.id, null, agent, settings.generation)
    }

    /**
     * Restores the files the latest finished update replaced.
     *
     * @param actor Administrator asking.
     * @param serverId Server UUID.
     * @param jobId The update to undo.
     * @param key Idempotency key.
     * @return Job UUID of the rollback.
     */
    @Transactional
    fun rollback(
        actor: String,
        serverId: String,
        jobId: String,
        key: String
    ): String {
        require(KEY_PATTERN.matches(key))
        val settings = store.lockSettings(serverId) ?: notFound()
        existing(key, serverId, UpdateJobKind.ROLLBACK) { it.sourceJobId == jobId }?.let { return it }
        val history = store.history(serverId)
        val source = history.find { it.id == jobId } ?: notFound()
        requireState(source.id == rollbackCandidate(history)?.id, "Only the latest completed update can be rolled back")
        val agent = writableAgent(settings, AgentCapability.MOD_ROLLBACK)
        requireState(
            agent == source.agentId && settings.generation == source.generation,
            "The server was reassigned after that update, so its backups are not on the current agent"
        )
        return start(actor, serverId, key, UpdateJobKind.ROLLBACK, source.planId, source.id, agent, settings.generation)
    }

    private fun existing(
        key: String,
        serverId: String,
        kind: UpdateJobKind,
        same: (UpdateJob) -> Boolean
    ): String? {
        val job = store.jobByKey(key) ?: return null
        requireState(job.serverId == serverId && job.kind == kind && same(job), "This request key was used for something else")
        return job.id
    }

    private fun writableAgent(
        settings: UpdateSettings,
        capability: AgentCapability
    ): String {
        requireState(settings.allowed, "Updates are not enabled for this server")
        val agent = settings.agentId ?: reject("No agent is assigned to this server")
        requireState(capability in settings.capabilities, "The assigned agent is not configured to modify mods")
        return agent
    }

    @Suppress("LongParameterList")
    private fun start(
        actor: String,
        serverId: String,
        key: String,
        kind: UpdateJobKind,
        planId: String,
        source: String?,
        agent: String,
        generation: Long
    ): String {
        requireState(store.lockActiveJob(serverId) == null, "Another update of this server is unfinished")
        val job =
            UpdateJob(
                id = UUID.randomUUID().toString(),
                serverId = serverId,
                kind = kind,
                planId = planId,
                sourceJobId = source,
                agentId = agent,
                generation = generation,
                actor = actor,
                state = UpdateJobState.QUEUED,
                createdAt = now()
            )
        store.insert(job, key)
        audit.record(actor, "mod-${kind.name.lowercase()}-approved", job.id)
        return job.id
    }

    /**
     * Hands the agent its unfinished job, if it has one. Claiming again after a restart returns the same job with a new
     * fence, which silences whatever was still running under the old one.
     *
     * @param agentId Authenticated agent.
     * @return The work, or null.
     */
    @Transactional
    fun claim(agentId: String): UpdateClaim? {
        val job = store.lockClaimable(agentId) ?: return null
        val plan = store.plan(job.planId) ?: return null
        val settings = store.settings(job.serverId)
        if (settings?.agentId != agentId || settings.generation != job.generation) return null
        val claimed = job.copy(fence = job.fence + 1, leaseUntil = now().plus(LEASE), startedAt = job.startedAt ?: now())
        store.update(claimed)
        return UpdateClaim(claimed.id, claimed.kind, claimed.state, claimed.fence, plan, claimed.sourceJobId)
    }

    /**
     * Records the agent's progress.
     *
     * @param agentId Authenticated agent.
     * @param jobId Job the report is about.
     * @param report New state and progress; 409 for an old claim, a cancelled job or an impossible transition, after
     * which the agent must not touch any file for this job.
     */
    @Transactional
    fun report(
        agentId: String,
        jobId: String,
        report: UpdateReport
    ) {
        val job = store.lockJob(uuid(jobId))?.takeIf { it.agentId == agentId } ?: notFound()
        requireState(report.fence == job.fence && report.generation == job.generation, "This claim is no longer current")
        // The agent repeats a final report whose answer it never received.
        if (report.state == job.state && job.report?.state == report.state && job.state !in TRANSITIONS) return
        requireState(report.state in TRANSITIONS[job.state].orEmpty(), "A ${job.state} job cannot become ${report.state}")
        val finished = report.state in FINISHED_STATES
        val trimmed = report.copy(detail = report.detail?.take(MAX_DETAIL), currentFile = report.currentFile?.take(MAX_DETAIL))
        store.update(
            job.copy(
                state = report.state,
                report = trimmed,
                scanId = report.scanId?.let(::uuid) ?: job.scanId,
                leaseUntil = if (finished) null else now().plus(LEASE),
                completedAt = if (finished) now() else null
            )
        )
        if (job.kind == UpdateJobKind.ROLLBACK && report.state == UpdateJobState.COMPLETED) {
            job.sourceJobId?.let { store.lockJob(it) }?.let { store.update(it.copy(state = UpdateJobState.ROLLED_BACK)) }
        }
        if (report.state != job.state) audit.record(agentId, "mod-job-${report.state.name.lowercase()}", job.id)
    }

    /**
     * Cancels a job that has not changed any file.
     *
     * @param actor Administrator asking.
     * @param serverId Server UUID.
     * @param jobId Job to cancel.
     */
    @Transactional
    fun cancel(
        actor: String,
        serverId: String,
        jobId: String
    ) {
        val job = store.lockJob(uuid(jobId))?.takeIf { it.serverId == serverId } ?: notFound()
        requireState(job.state in CANCELLABLE_STATES, "Files may already be changing; wait for the result and roll back if needed")
        finish(job, UpdateJobState.CANCELLED)
        audit.record(actor, "mod-job-cancelled", job.id)
    }

    /**
     * Gives up on a job that needs a person, or whose agent stopped answering, so that the server accepts new jobs. The
     * administrator is expected to have looked at the mods directory first.
     *
     * @param actor Administrator asking.
     * @param serverId Server UUID.
     * @param jobId Job to close.
     */
    @Transactional
    fun close(
        actor: String,
        serverId: String,
        jobId: String
    ) {
        val job = store.lockJob(uuid(jobId))?.takeIf { it.serverId == serverId } ?: notFound()
        val silent = job.leaseUntil?.isBefore(Instant.now()) == true
        requireState(
            job.state == UpdateJobState.MANUAL_INTERVENTION_REQUIRED || (job.state !in FINISHED_STATES && silent),
            "The agent is still working on this job"
        )
        finish(job, UpdateJobState.FAILED)
        audit.record(actor, "mod-job-closed", job.id)
    }

    /**
     * Allows or forbids writing to a server. Forbidding cancels a job that has not changed any file yet.
     *
     * @param actor Administrator asking.
     * @param serverId Server UUID.
     * @param allowed New setting.
     */
    @Transactional
    fun setAllowed(
        actor: String,
        serverId: String,
        allowed: Boolean
    ) {
        if (!store.setAllowed(serverId, allowed)) notFound()
        if (!allowed) store.lockActiveJob(serverId)?.takeIf { it.state in CANCELLABLE_STATES }?.let { finish(it, UpdateJobState.CANCELLED) }
        audit.record(actor, if (allowed) "mod-updates-enabled" else "mod-updates-disabled", serverId)
    }

    /**
     * Records what an agent is configured to do.
     *
     * @param agentId Authenticated agent.
     * @param capabilities Capabilities by assigned server.
     */
    @Transactional
    fun reportCapabilities(
        agentId: String,
        capabilities: Map<String, Set<AgentCapability>>
    ) = store.saveCapabilities(agentId, capabilities.mapKeys { uuid(it.key) })

    /**
     * Lists the jobs of a server.
     *
     * @param serverId Server UUID.
     * @return Settings and newest jobs.
     */
    fun view(serverId: String): ModUpdateJobsView {
        val settings = store.settings(serverId) ?: notFound()
        val history = store.history(serverId)
        val candidate = rollbackCandidate(history)
        val outcomes = publications.history(serverId, PUBLICATION_HISTORY).reversed().associate { it.scanId to it.outcome }
        return ModUpdateJobsView(
            settings.allowed,
            AgentCapability.MOD_UPDATE in settings.capabilities,
            history.map { job -> view(job, store.plan(job.planId), job.id == candidate?.id, job.scanId?.let(outcomes::get)) }
        )
    }

    private fun view(
        job: UpdateJob,
        plan: UpdatePlan?,
        rollbackable: Boolean,
        publication: String?
    ) = ModUpdateJobView(
        id = job.id,
        kind = job.kind,
        state = job.state,
        actor = job.actor,
        createdAt = job.createdAt.toString(),
        completedAt = job.completedAt?.toString(),
        completed = job.report?.completed ?: 0,
        total = job.report?.total ?: 0,
        currentFile = job.report?.currentFile,
        detail = job.report?.detail,
        operations = plan?.operations.orEmpty(),
        agentResponding = job.leaseUntil?.isAfter(Instant.now()) == true,
        cancellable = job.state in CANCELLABLE_STATES,
        rollbackable = rollbackable,
        publication = publication
    )

    /** The one job that may be rolled back: the newest that changed files, if it is a completed update. */
    private fun rollbackCandidate(history: List<UpdateJob>): UpdateJob? =
        history
            .firstOrNull { it.state != UpdateJobState.ROLLED_BACK && !leftFilesAlone(it) }
            ?.takeIf { it.kind == UpdateJobKind.UPDATE && it.state == UpdateJobState.COMPLETED }

    /**
     * Whether a cancelled or failed job ended before touching any file. A job closed by hand is also FAILED, so the
     * agent's last report decides: anything past preparation may have changed the directory.
     */
    private fun leftFilesAlone(job: UpdateJob): Boolean {
        if (job.state != UpdateJobState.CANCELLED && job.state != UpdateJobState.FAILED) return false
        val reached = job.report?.state
        return reached == null || reached == UpdateJobState.FAILED || reached in CANCELLABLE_STATES
    }

    private fun finish(
        job: UpdateJob,
        state: UpdateJobState
    ) = store.update(job.copy(state = state, leaseUntil = null, completedAt = now()))

    private fun now(): Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)
}
