package de.alexandermora.modsync.server.modupdate

import de.alexandermora.modsync.protocol.AgentCapability
import de.alexandermora.modsync.protocol.UpdateJobKind
import de.alexandermora.modsync.protocol.UpdateJobState
import de.alexandermora.modsync.protocol.UpdatePlan
import de.alexandermora.modsync.protocol.UpdateReport
import de.alexandermora.modsync.protocol.wire
import kotlinx.serialization.encodeToString
import org.springframework.data.domain.PageRequest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Instant

/**
 * A stored update job.
 *
 * @property id Job UUID.
 * @property serverId Server UUID.
 * @property kind Update or rollback.
 * @property planId Plan the job executes or undoes.
 * @property sourceJobId Job a rollback undoes.
 * @property agentId The only agent that may execute it.
 * @property generation Assignment generation it was created for.
 * @property actor Administrator who approved it.
 * @property state Current state.
 * @property fence Number of the latest claim; reports of earlier claims are refused.
 * @property leaseUntil Until when the agent counts as working on it.
 * @property report Latest progress report.
 * @property scanId Inventory snapshot the agent uploaded after applying.
 * @property createdAt Approval time.
 * @property startedAt First claim.
 * @property completedAt When it finished.
 */
data class UpdateJob(
    val id: String,
    val serverId: String,
    val kind: UpdateJobKind,
    val planId: String,
    val sourceJobId: String?,
    val agentId: String,
    val generation: Long,
    val actor: String,
    val state: UpdateJobState,
    val fence: Long = 0,
    val leaseUntil: Instant? = null,
    val report: UpdateReport? = null,
    val scanId: String? = null,
    val createdAt: Instant,
    val startedAt: Instant? = null,
    val completedAt: Instant? = null
)

/**
 * What a server currently allows, read under a row lock when a job is created.
 *
 * @property agentId Assigned agent, if any.
 * @property generation Assignment generation.
 * @property snapshotId Accepted inventory.
 * @property allowed Whether an administrator allowed updates.
 * @property capabilities What the agent reports it may do.
 */
data class UpdateSettings(
    val agentId: String?,
    val generation: Long,
    val snapshotId: String?,
    val allowed: Boolean,
    val capabilities: Set<AgentCapability>
)

/** States in which a job has not changed any file yet, so it can simply be cancelled. */
val CANCELLABLE_STATES = setOf(UpdateJobState.QUEUED, UpdateJobState.WAITING_FOR_SERVER_STOP, UpdateJobState.PREPARING)

/** States after which a job never changes again and no longer blocks its server. */
val FINISHED_STATES = setOf(UpdateJobState.COMPLETED, UpdateJobState.FAILED, UpdateJobState.CANCELLED, UpdateJobState.ROLLED_BACK)

private const val HISTORY = 20

/**
 * Persistence of plans and jobs: writes use plain JDBC, reads go through [ModUpdateReads].
 *
 * @property db JDBC access for the statements that change data; the callers own the transactions.
 * @property reads Spring Data repository for every read.
 */
@Repository
class ModUpdateStore(
    private val db: JdbcTemplate,
    private val reads: ModUpdateReads
) {
    /** Stores a new plan. */
    fun savePlan(
        actor: String,
        plan: UpdatePlan
    ) {
        db.update(
            "INSERT INTO mod_update_plan(id, server_id, actor, created_at, expires_at, payload) VALUES (?,?,?,?,?,?)",
            plan.id,
            plan.serverId,
            actor,
            Timestamp.from(Instant.parse(plan.createdAt)),
            Timestamp.from(Instant.parse(plan.expiresAt)),
            wire.encodeToString(plan)
        )
    }

    /** The plan with this id, or null. */
    fun plan(id: String): UpdatePlan? = reads.planPayload(id)?.let { wire.decodeFromString<UpdatePlan>(it) }

    /** Reads and row-locks what a server allows; null for an unknown server. */
    fun lockSettings(serverId: String): UpdateSettings? = reads.lockSettings(serverId)?.toSettings()

    /** What a server allows; null for an unknown server. */
    fun settings(serverId: String): UpdateSettings? = reads.settings(serverId)?.toSettings()

    /** Allows or forbids updates of a server. */
    fun setAllowed(
        serverId: String,
        allowed: Boolean
    ): Boolean = db.update("UPDATE minecraft_servers SET updates_allowed=? WHERE id=?", allowed, serverId) > 0

    /** Replaces what an agent reports about the servers assigned to it. */
    fun saveCapabilities(
        agentId: String,
        capabilities: Map<String, Set<AgentCapability>>
    ) {
        db.update("UPDATE minecraft_servers SET agent_capabilities=NULL WHERE agent_id=?", agentId)
        capabilities.forEach { (serverId, granted) ->
            db.update(
                "UPDATE minecraft_servers SET agent_capabilities=? WHERE id=? AND agent_id=?",
                granted.sorted().joinToString(",") { it.name },
                serverId,
                agentId
            )
        }
    }

    /** Stores a new job; the database refuses a second unfinished job of the same server. */
    fun insert(
        job: UpdateJob,
        idempotencyKey: String
    ) {
        db.update(
            "INSERT INTO mod_update_job(id, server_id, kind, plan_id, source_job_id, agent_id, generation, actor, idempotency_key, state, created_at, active_server) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            job.id,
            job.serverId,
            job.kind.name,
            job.planId,
            job.sourceJobId,
            job.agentId,
            job.generation,
            job.actor,
            idempotencyKey,
            job.state.name,
            Timestamp.from(job.createdAt),
            job.serverId
        )
    }

    /** Writes the changeable fields of a job; a finished job stops blocking its server. */
    fun update(job: UpdateJob) {
        db.update(
            "UPDATE mod_update_job SET state=?, fence=?, lease_until=?, report=?, scan_id=?, started_at=?, completed_at=?, active_server=? WHERE id=?",
            job.state.name,
            job.fence,
            job.leaseUntil?.let(Timestamp::from),
            job.report?.let { wire.encodeToString(it) },
            job.scanId,
            job.startedAt?.let(Timestamp::from),
            job.completedAt?.let(Timestamp::from),
            job.serverId.takeUnless { job.state in FINISHED_STATES },
            job.id
        )
    }

    /** Reads and row-locks one job, or null. */
    fun lockJob(id: String): UpdateJob? = reads.lockJob(id)?.toJob()

    /** The job created with this idempotency key, or null. */
    fun jobByKey(key: String): UpdateJob? = reads.jobByKey(key)?.toJob()

    /** The unfinished job of a server, row-locked, or null. */
    fun lockActiveJob(serverId: String): UpdateJob? = reads.lockActiveJob(serverId)?.toJob()

    /**
     * The next job an agent can work on, row-locked, or null. A job that may be halfway through its files comes first;
     * otherwise the one not claimed for the longest, so a server that never stops does not hold back the others. Jobs
     * waiting for a person are not handed out.
     */
    fun lockClaimable(agentId: String): UpdateJob? = reads.lockClaimable(agentId, PageRequest.of(0, 1)).firstOrNull()?.toJob()

    /** The newest jobs of a server. */
    fun history(serverId: String): List<UpdateJob> = reads.history(serverId, PageRequest.of(0, HISTORY)).map { it.toJob() }

    /** Whether a plan was already approved. */
    fun planUsed(planId: String): Boolean = reads.existsByPlanIdAndKind(planId, UpdateJobKind.UPDATE.name)
}
