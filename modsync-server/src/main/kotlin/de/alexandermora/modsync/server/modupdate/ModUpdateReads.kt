package de.alexandermora.modsync.server.modupdate

import de.alexandermora.modsync.protocol.AgentCapability
import de.alexandermora.modsync.protocol.UpdateJobKind
import de.alexandermora.modsync.protocol.UpdateJobState
import de.alexandermora.modsync.protocol.UpdateReport
import de.alexandermora.modsync.protocol.wire
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import kotlinx.serialization.decodeFromString
import org.hibernate.annotations.Immutable
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository
import java.time.Instant

/**
 * An approved update plan, read-only: [ModUpdateStore] writes it with plain JDBC and never changes it.
 *
 * @property id Plan UUID.
 * @property payload The plan as wire JSON.
 */
@Entity
@Immutable
@Table(name = "mod_update_plan")
class ModUpdatePlanEntity(
    @Id @JdbcTypeCode(SqlTypes.CHAR) @Column(length = 36) var id: String = "",
    @Column(nullable = false, columnDefinition = "LONGTEXT") var payload: String = ""
)

/**
 * A stored update job, read-only: [ModUpdateStore] changes it with plain JDBC, so reads never hand out a managed instance.
 *
 * @property id Job UUID.
 * @property serverId Server UUID.
 * @property kind Update or rollback.
 * @property planId Plan the job executes or undoes.
 * @property sourceJobId Job a rollback undoes, or null.
 * @property agentId The only agent that may execute it.
 * @property generation Assignment generation it was created for.
 * @property actor Administrator who approved it.
 * @property idempotencyKey Key that makes a retried approval return this job.
 * @property state Current state.
 * @property fence Number of the latest claim.
 * @property leaseUntil Until when the agent counts as working on it, or null.
 * @property report Latest progress report as wire JSON, or null.
 * @property scanId Snapshot the agent uploaded after applying, or null.
 * @property createdAt Approval time.
 * @property startedAt First claim, or null.
 * @property completedAt When it finished, or null.
 * @property activeServer The server id while the job is unfinished, otherwise null.
 */
@Entity
@Immutable
@Table(name = "mod_update_job")
class ModUpdateJobEntity(
    @Id @JdbcTypeCode(SqlTypes.CHAR) @Column(length = 36) var id: String = "",
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "server_id", nullable = false, length = 36) var serverId: String = "",
    @Column(nullable = false, length = 16) var kind: String = "",
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "plan_id", nullable = false, length = 36) var planId: String = "",
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "source_job_id", length = 36) var sourceJobId: String? = null,
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "agent_id", nullable = false, length = 36) var agentId: String = "",
    @Column(nullable = false) var generation: Long = 0,
    @Column(nullable = false, length = 100) var actor: String = "",
    @Column(name = "idempotency_key", nullable = false, length = 64) var idempotencyKey: String = "",
    @Column(nullable = false, length = 32) var state: String = "",
    @Column(nullable = false) var fence: Long = 0,
    @Column(name = "lease_until") var leaseUntil: Instant? = null,
    @Column(columnDefinition = "TEXT") var report: String? = null,
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "scan_id", length = 36) var scanId: String? = null,
    @Column(name = "created_at", nullable = false) var createdAt: Instant = Instant.EPOCH,
    @Column(name = "started_at") var startedAt: Instant? = null,
    @Column(name = "completed_at") var completedAt: Instant? = null,
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "active_server", length = 36) var activeServer: String? = null
)

/**
 * The columns of a job row as the database stores them; [toJob] turns them into an [UpdateJob].
 *
 * Built by the JPQL constructor expressions of [ModUpdateReads], so no managed entity is involved.
 */
data class UpdateJobRow(
    val id: String,
    val serverId: String,
    val kind: String,
    val planId: String,
    val sourceJobId: String?,
    val agentId: String,
    val generation: Long,
    val actor: String,
    val state: String,
    val fence: Long,
    val leaseUntil: Instant?,
    val report: String?,
    val scanId: String?,
    val createdAt: Instant,
    val startedAt: Instant?,
    val completedAt: Instant?
) {
    /** The job this row stores. */
    fun toJob() =
        UpdateJob(
            id = id,
            serverId = serverId,
            kind = UpdateJobKind.valueOf(kind),
            planId = planId,
            sourceJobId = sourceJobId,
            agentId = agentId,
            generation = generation,
            actor = actor,
            state = UpdateJobState.valueOf(state),
            fence = fence,
            leaseUntil = leaseUntil,
            report = report?.let { wire.decodeFromString<UpdateReport>(it) },
            scanId = scanId,
            createdAt = createdAt,
            startedAt = startedAt,
            completedAt = completedAt
        )
}

/**
 * What a server row says about updates, as stored; [toSettings] turns it into [UpdateSettings].
 *
 * @property capabilities Comma separated capability names the agent reported, or null.
 */
data class ServerUpdateRow(
    val agentId: String?,
    val generation: Long,
    val snapshotId: String?,
    val allowed: Boolean,
    val capabilities: String?
) {
    /** The settings this row stores; unknown capability names are ignored. */
    fun toSettings() =
        UpdateSettings(
            agentId,
            generation,
            snapshotId,
            allowed,
            capabilities
                ?.split(',')
                ?.mapNotNull { name -> AgentCapability.entries.find { it.name == name } }
                ?.toSet()
                .orEmpty()
        )
}

private const val JOB =
    "select new de.alexandermora.modsync.server.modupdate.UpdateJobRow(j.id, j.serverId, j.kind, j.planId, j.sourceJobId, j.agentId, j.generation, " +
        "j.actor, j.state, j.fence, j.leaseUntil, j.report, j.scanId, j.createdAt, j.startedAt, j.completedAt) from ModUpdateJobEntity j "
private const val SERVER =
    "select new de.alexandermora.modsync.server.modupdate.ServerUpdateRow(s.agentId, s.generation, s.snapshotId, s.updatesAllowed, s.agentCapabilities) " +
        "from MinecraftServer s where s.id = :server"

/** Read side of plans, jobs and update settings; every statement that changes data stays in [ModUpdateStore]. */
@Repository
interface ModUpdateReads : JpaRepository<ModUpdateJobEntity, String> {
    /**
     * Reads a plan.
     *
     * @param id Plan UUID.
     * @return The wire JSON of the plan, or null.
     */
    @Query("select p.payload from ModUpdatePlanEntity p where p.id = :id")
    fun planPayload(id: String): String?

    /**
     * Reads what a server allows.
     *
     * @param server Server UUID.
     * @return The stored settings, or null for an unknown server.
     */
    @Query(SERVER)
    fun settings(server: String): ServerUpdateRow?

    /**
     * Reads what a server allows and row-locks the server for the current transaction.
     *
     * @param server Server UUID.
     * @return The stored settings, or null for an unknown server.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query(SERVER)
    fun lockSettings(server: String): ServerUpdateRow?

    /**
     * Reads and row-locks one job.
     *
     * @param id Job UUID.
     * @return The job, or null.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query(JOB + "where j.id = :id")
    fun lockJob(id: String): UpdateJobRow?

    /**
     * Finds the job created with an idempotency key.
     *
     * @param key Idempotency key.
     * @return The job, or null.
     */
    @Query(JOB + "where j.idempotencyKey = :key")
    fun jobByKey(key: String): UpdateJobRow?

    /**
     * Reads and row-locks the unfinished job of a server.
     *
     * @param server Server UUID.
     * @return The job, or null.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query(JOB + "where j.activeServer = :server")
    fun lockActiveJob(server: String): UpdateJobRow?

    /**
     * Reads and row-locks the jobs an agent can work on, the one to hand out first at the top: a job that may be halfway
     * through its files comes first, otherwise the one not claimed for the longest. Jobs waiting for a person are left out.
     *
     * @param agent Agent UUID.
     * @param page A page of size one, so only the first job is locked.
     * @return The jobs in the order they are handed out.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query(
        JOB + "where j.agentId = :agent and j.activeServer is not null and j.state <> 'MANUAL_INTERVENTION_REQUIRED' " +
            "order by case when j.state in ('APPLYING', 'RECONCILING', 'ROLLING_BACK') then 1 else 0 end desc, j.leaseUntil, j.createdAt"
    )
    fun lockClaimable(agent: String, page: Pageable): List<UpdateJobRow>

    /**
     * Lists the newest jobs of a server.
     *
     * @param server Server UUID.
     * @param page Size of the page wanted.
     * @return The jobs, newest first.
     */
    @Query(JOB + "where j.serverId = :server order by j.createdAt desc")
    fun history(server: String, page: Pageable): List<UpdateJobRow>

    /**
     * Reports whether a job of the given kind exists for a plan.
     *
     * @param planId Plan UUID.
     * @param kind Job kind name.
     * @return True when one exists.
     */
    fun existsByPlanIdAndKind(planId: String, kind: String): Boolean
}
