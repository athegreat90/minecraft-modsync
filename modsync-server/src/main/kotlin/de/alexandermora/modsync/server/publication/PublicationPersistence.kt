package de.alexandermora.modsync.server.publication

import de.alexandermora.modsync.domain.PublicationPolicy
import de.alexandermora.modsync.protocol.PublicationRecord
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Instant

/**
 * Plain JDBC persistence of per-server publication policy and publication history.
 *
 * @property db JDBC access.
 */
@Repository
class PublicationPersistence(private val db: JdbcTemplate) {
    /**
     * Reads a server's publication policy.
     *
     * @param serverId Server UUID.
     * @return The policy, or null when the server does not exist.
     */
    fun policy(serverId: String): PublicationPolicy? =
        db
            .queryForList("SELECT publication_policy FROM minecraft_servers WHERE id = ?", String::class.java, serverId)
            .firstOrNull()
            ?.let(PublicationPolicy::valueOf)

    /**
     * Reads the publication policy of every server in one query.
     *
     * @return Policies keyed by server UUID.
     */
    fun policies(): Map<String, PublicationPolicy> =
        db.query("SELECT id, publication_policy FROM minecraft_servers") { rs, _ -> rs.getString(1) to PublicationPolicy.valueOf(rs.getString(2)) }.toMap()

    /**
     * Stores a server's publication policy.
     *
     * @param serverId Server UUID.
     * @param policy New policy.
     * @return True when the server exists.
     */
    fun setPolicy(serverId: String, policy: PublicationPolicy): Boolean =
        db.update("UPDATE minecraft_servers SET publication_policy = ? WHERE id = ?", policy.name, serverId) > 0

    /**
     * Appends a publication attempt to the history.
     *
     * @param serverId Server UUID.
     * @param scanId Snapshot the attempt evaluated.
     * @param policy Policy in force.
     * @param outcome Outcome name such as PUBLISHED or REVIEW_REQUIRED.
     * @param revision Published revision, if any.
     * @param detail Explanation, truncated to the column size.
     * @param actor Actor that triggered the attempt.
     * @param shadow Shadow mode notes, stored whole beside the detail.
     */
    fun record(serverId: String, scanId: String, policy: PublicationPolicy, outcome: String, revision: Long?, detail: String, actor: String, shadow: String? = null) {
        db.update(
            "INSERT INTO publication_history (server_id, scan_id, policy, outcome, revision, detail, actor, created_at, shadow) VALUES (?,?,?,?,?,?,?,?,?)",
            serverId,
            scanId,
            policy.name,
            outcome,
            revision,
            detail.take(1000),
            actor,
            Timestamp.from(Instant.now()),
            shadow
        )
    }

    /**
     * Lists the servers whose newest publication attempt ended with an outcome.
     *
     * @param outcome Outcome name.
     * @return Server UUIDs.
     */
    fun serversWithNewest(outcome: String): List<String> =
        db
            .queryForList(
                "SELECT h.server_id FROM publication_history h JOIN (SELECT MAX(id) AS id FROM publication_history GROUP BY server_id) n ON n.id = h.id WHERE h.outcome = ?",
                String::class.java,
                outcome
            ).filterNotNull()

    /**
     * Reads the outcome of a server's newest publication attempt.
     *
     * @param serverId Server UUID.
     * @return The outcome name, or null when the server was never evaluated.
     */
    fun newestOutcome(serverId: String): String? =
        db.queryForList("SELECT outcome FROM publication_history WHERE server_id = ? ORDER BY id DESC LIMIT 1", String::class.java, serverId).firstOrNull()

    /**
     * Lists recent publication attempts, newest first.
     *
     * @param serverId Server UUID.
     * @param limit Maximum number of records.
     * @return Records in descending order; shadow notes follow the detail.
     */
    fun history(serverId: String, limit: Int): List<PublicationRecord> =
        db.query(
            "SELECT id, scan_id, policy, outcome, revision, detail, actor, created_at, shadow FROM publication_history WHERE server_id = ? ORDER BY id DESC LIMIT ?",
            { rs, _ ->
                PublicationRecord(
                    rs.getLong(1),
                    rs.getString(2),
                    PublicationPolicy.valueOf(rs.getString(3)),
                    rs.getString(4),
                    rs.getObject(5) as Long?,
                    listOfNotNull(rs.getString(6), rs.getString(9)?.let { "Shadow: $it" }).joinToString(". "),
                    rs.getString(7),
                    rs.getTimestamp(8).toInstant().toString()
                )
            },
            serverId,
            limit
        )
}
