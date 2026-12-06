package de.alexandermora.modsync.server.knowledge

import de.alexandermora.modsync.domain.Classification
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.IdClass
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import java.io.Serializable
import java.time.Instant

/**
 * Composite key of [ProjectClassification].
 *
 * @property serverId Server UUID.
 * @property projectId Provider project id.
 */
class ProjectClassificationId(var serverId: String = "", var projectId: String = "") : Serializable {
    override fun equals(other: Any?) = other is ProjectClassificationId && other.serverId == serverId && other.projectId == projectId

    override fun hashCode() = 31 * serverId.hashCode() + projectId.hashCode()

    private companion object {
        const val serialVersionUID = 1L
    }
}

/**
 * What one server decided about a whole project, so that a new version of it needs no new approval.
 *
 * @property serverId Server UUID.
 * @property projectId Provider project id.
 * @property classification Classification name; never UNKNOWN.
 * @property origin [ProjectOrigin] name that says who decided.
 * @property detail Why, for the administrator.
 * @property updatedAt Time of the latest change.
 */
@Entity
@Table(name = "project_classification")
@IdClass(ProjectClassificationId::class)
class ProjectClassification(
    @Id @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "server_id", length = 36) var serverId: String = "",
    @Id @Column(name = "project_id", length = 128) var projectId: String = "",
    @Column(nullable = false, length = 30) var classification: String = "",
    @Column(nullable = false, length = 16) var origin: String = "",
    @Column(length = 500) var detail: String? = null,
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = Instant.EPOCH
)

/** Repository of [ProjectClassification] rows. */
@Repository
interface ProjectClassificationRepository : JpaRepository<ProjectClassification, ProjectClassificationId> {
    /** Every decision of one server. */
    fun findByServerId(serverId: String): List<ProjectClassification>
}

/** Who decided a project's classification; only an administrator's decision is never replaced by another origin. */
enum class ProjectOrigin {
    /** An administrator approved a file of the project. */
    ADMIN,

    /** Inherited from a published manifest, with nobody having decided it for the project itself. */
    MANIFEST,

    /** The provider declares where the project runs. */
    PROVIDER,

    /** Enough compatible clients installed a file of the project that the server also has; the weakest evidence. */
    OBSERVED
}

/**
 * A project's classification to remember.
 *
 * @property projectId Provider project id.
 * @property classification Classification; UNKNOWN is never remembered.
 * @property origin Who decided it.
 * @property detail Why.
 */
data class RememberedProject(val projectId: String, val classification: Classification, val origin: ProjectOrigin, val detail: String)

/** Classifications servers decided per project, which outlive the manifests and file versions they came from. */
interface ProjectClassifications {
    /**
     * Reads what one server decided.
     *
     * @param serverId Server UUID.
     * @return Classification by project id.
     */
    fun forServer(serverId: String): Map<String, Classification>

    /**
     * Remembers decisions. An [ProjectOrigin.ADMIN] decision always replaces what is stored; any other origin only
     * fills a project nobody decided yet, so an administrator's decision is never replaced by an inferred one.
     * UNKNOWN is never remembered.
     *
     * @param serverId Server UUID.
     * @param projects Decisions to remember.
     * @return How many rows were written.
     */
    fun remember(serverId: String, projects: Collection<RememberedProject>): Int
}

/**
 * [ProjectClassifications] stored in `project_classification`.
 *
 * @property rows Row repository.
 */
@Service
class StoredProjectClassifications(private val rows: ProjectClassificationRepository) : ProjectClassifications {
    override fun forServer(serverId: String): Map<String, Classification> =
        rows.findByServerId(serverId).associate { it.projectId to Classification.valueOf(it.classification) }

    override fun remember(serverId: String, projects: Collection<RememberedProject>): Int {
        val wanted = projects.filter { it.classification != Classification.UNKNOWN }.associateBy { it.projectId }
        if (wanted.isEmpty()) return 0
        val existing = rows.findByServerId(serverId).filter { it.projectId in wanted }.associateBy { it.projectId }
        val written =
            wanted.values.mapNotNull { project ->
                val current = existing[project.projectId]
                when {
                    current == null -> ProjectClassification(serverId, project.projectId)
                    project.origin == ProjectOrigin.ADMIN && (current.classification != project.classification.name || current.origin != project.origin.name) -> current
                    else -> null
                }?.also {
                    it.classification = project.classification.name
                    it.origin = project.origin.name
                    it.detail = project.detail.take(500)
                    it.updatedAt = Instant.now()
                }
            }
        rows.saveAllAndFlush(written)
        return written.size
    }
}
