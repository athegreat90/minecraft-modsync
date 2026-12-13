package de.alexandermora.modsync.server.publication

import de.alexandermora.modsync.domain.PublicationPolicy
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.Immutable
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository
import java.time.Instant

/**
 * One publication attempt, read-only: [PublicationPersistence] appends rows with plain JDBC and never changes one.
 *
 * @property id Row id; a higher id is a newer attempt.
 * @property serverId Server UUID.
 * @property scanId Snapshot the attempt evaluated.
 * @property policy Policy in force.
 * @property outcome Outcome name.
 * @property revision Published revision, or null.
 * @property detail Explanation.
 * @property actor Actor that triggered the attempt.
 * @property createdAt When the attempt was recorded.
 * @property shadow Shadow mode notes, or null.
 * @property unresolved JSON of the files the evaluation could not judge, or null.
 */
@Entity
@Immutable
@Table(name = "publication_history")
class PublicationHistory(
    @Id @Column(nullable = false) var id: Long = 0,
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "server_id", nullable = false, length = 36) var serverId: String = "",
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "scan_id", nullable = false, length = 36) var scanId: String = "",
    @Column(nullable = false, length = 20) var policy: String = "",
    @Column(nullable = false, length = 30) var outcome: String = "",
    @Column var revision: Long? = null,
    @Column(nullable = false, length = 1000) var detail: String = "",
    @Column(nullable = false, length = 100) var actor: String = "",
    @Column(name = "created_at", nullable = false) var createdAt: Instant = Instant.EPOCH,
    @Column(columnDefinition = "MEDIUMTEXT") var shadow: String? = null,
    @Column(columnDefinition = "TEXT") var unresolved: String? = null
)

/**
 * The publication policy of one server.
 *
 * @property serverId Server UUID.
 * @property policy The policy.
 */
data class ServerPolicy(val serverId: String, val policy: PublicationPolicy) {
    /** Built by the JPQL constructor expression of [PublicationReads.policies]. */
    constructor(serverId: String, policy: String) : this(serverId, PublicationPolicy.valueOf(policy))
}

/** Read side of the publication history and policy; every statement that changes data stays in [PublicationPersistence]. */
@Repository
interface PublicationReads : JpaRepository<PublicationHistory, Long> {
    /**
     * Reads a server's publication policy.
     *
     * @param id Server UUID.
     * @return The policy name, or null when the server does not exist.
     */
    @Query("select s.publicationPolicy from MinecraftServer s where s.id = :id")
    fun policyOf(id: String): String?

    /**
     * Reads the publication policy of every server.
     *
     * @return One entry per server.
     */
    @Query("select new de.alexandermora.modsync.server.publication.ServerPolicy(s.id, s.publicationPolicy) from MinecraftServer s")
    fun policies(): List<ServerPolicy>

    /**
     * Finds the newest publication attempt of a server.
     *
     * @param serverId Server UUID.
     * @return The attempt with the highest id, or null when the server was never evaluated.
     */
    fun findFirstByServerIdOrderByIdDesc(serverId: String): PublicationHistory?

    /**
     * Lists the newest publication attempts of a server, newest first.
     *
     * @param serverId Server UUID.
     * @param page Size of the page wanted.
     * @return The attempts in descending id order.
     */
    fun findByServerIdOrderByIdDesc(serverId: String, page: Pageable): List<PublicationHistory>

    /**
     * Lists the servers whose newest publication attempt ended with an outcome.
     *
     * @param outcome Outcome name.
     * @return Server UUIDs.
     */
    @Query("select h.serverId from PublicationHistory h where h.outcome = :outcome and h.id = (select max(n.id) from PublicationHistory n where n.serverId = h.serverId)")
    fun serversWithNewest(outcome: String): List<String>
}
