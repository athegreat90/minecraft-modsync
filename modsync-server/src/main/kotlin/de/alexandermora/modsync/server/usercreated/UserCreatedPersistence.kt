package de.alexandermora.modsync.server.usercreated

import de.alexandermora.modsync.domain.Classification
import kotlinx.serialization.Serializable
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.support.GeneratedKeyHolder
import org.springframework.stereotype.Repository
import java.sql.Statement
import java.sql.Timestamp
import java.time.Instant

/**
 * One user-created mod registration.
 *
 * @property id Registration id.
 * @property serverId Server the registration is limited to, or null when it is global.
 * @property identityKey Hash of loader and mod ids.
 * @property loader Mod loader.
 * @property modIds Mod ids the file declares.
 * @property displayName Name chosen by the administrator.
 * @property sourceRepository Where the source lives, informational.
 * @property classification Client/server classification, or null while undecided.
 * @property enabled Whether matching files skip external resolution.
 * @property lastSeenVersion Mod version of the last matched file.
 * @property lastSeenSha512 Hash of the last matched file.
 * @property lastSeenAt When it was last matched.
 * @property notes Free text.
 * @property createdBy Administrator who registered it.
 * @property updatedBy Administrator who last changed it.
 * @property createdAt Registration time.
 * @property updatedAt Last change time.
 */
@Serializable
data class UserCreatedMod(
    val id: Long,
    val serverId: String?,
    val identityKey: String,
    val loader: String,
    val modIds: List<String>,
    val displayName: String,
    val sourceRepository: String?,
    val classification: Classification?,
    val enabled: Boolean,
    val lastSeenVersion: String?,
    val lastSeenSha512: String?,
    val lastSeenAt: String?,
    val notes: String?,
    val createdBy: String,
    val updatedBy: String,
    val createdAt: String,
    val updatedAt: String
) {
    /** Server UUID, or [GLOBAL_SCOPE]. */
    val scopeKey: String get() = serverId ?: GLOBAL_SCOPE
}

private const val COLUMNS =
    "id, server_id, identity_key, loader, display_name, source_repository, classification, enabled, " +
        "last_seen_version, last_seen_sha512, last_seen_at, notes, created_by, updated_by, created_at, updated_at"

/**
 * Plain JDBC persistence of the user-created mods registry.
 *
 * @property db JDBC access.
 */
@Repository
class UserCreatedPersistence(private val db: JdbcTemplate) {
    private val row =
        RowMapper { rs, _ ->
            UserCreatedMod(
                rs.getLong("id"),
                rs.getString("server_id"),
                rs.getString("identity_key"),
                rs.getString("loader"),
                emptyList(),
                rs.getString("display_name"),
                rs.getString("source_repository"),
                rs.getString("classification")?.let(Classification::valueOf),
                rs.getBoolean("enabled"),
                rs.getString("last_seen_version"),
                rs.getString("last_seen_sha512"),
                rs.getTimestamp("last_seen_at")?.toInstant()?.toString(),
                rs.getString("notes"),
                rs.getString("created_by"),
                rs.getString("updated_by"),
                rs.getTimestamp("created_at").toInstant().toString(),
                rs.getTimestamp("updated_at").toInstant().toString()
            )
        }

    /** Reads rows and attaches their mod ids with one further query. */
    private fun select(clause: String, vararg arguments: Any): List<UserCreatedMod> {
        val mods = db.query("SELECT $COLUMNS FROM user_created_mods $clause", row, *arguments)
        if (mods.isEmpty()) return mods
        val ids =
            db
                .query(
                    "SELECT registration_id, mod_id FROM user_created_mod_ids WHERE registration_id IN (${mods.joinToString(",") { "?" }}) ORDER BY mod_id",
                    { rs, _ -> rs.getLong(1) to rs.getString(2) },
                    *mods.map { it.id }.toTypedArray()
                ).groupBy({ it.first }, { it.second })
        return mods.map { it.copy(modIds = ids[it.id].orEmpty()) }
    }

    /**
     * Reads one registration.
     *
     * @param id Registration id.
     * @return The registration, or null.
     */
    fun find(id: Long): UserCreatedMod? = select("WHERE id = ?", id).firstOrNull()

    /**
     * Reads the registration with an identity in a scope.
     *
     * @param scopeKey Server UUID or [GLOBAL_SCOPE].
     * @param identityKey Identity hash.
     * @return The registration, or null.
     */
    fun findByIdentity(scopeKey: String, identityKey: String): UserCreatedMod? =
        select("WHERE scope_key = ? AND identity_key = ?", scopeKey, identityKey).firstOrNull()

    /**
     * Lists the enabled registrations that can apply to a server.
     *
     * @param serverId Server UUID.
     * @param loader Lower-case server loader.
     * @return Global registrations first, then the server's own.
     */
    fun enabledFor(serverId: String, loader: String): List<UserCreatedMod> =
        select("WHERE enabled = TRUE AND loader = ? AND scope_key IN (?, ?) ORDER BY server_id IS NOT NULL", loader, GLOBAL_SCOPE, serverId)

    /**
     * Searches registrations.
     *
     * @param query Text matched against display name and mod ids, or null.
     * @param serverId Only this server's own registrations, or null for all.
     * @param enabled Only enabled or disabled ones, or null for both.
     * @param limit Page size.
     * @param offset Rows to skip.
     * @return Matching registrations ordered by display name.
     */
    fun search(query: String?, serverId: String?, enabled: Boolean?, limit: Int, offset: Int): List<UserCreatedMod> {
        val where = mutableListOf("1 = 1")
        val arguments = mutableListOf<Any>()
        if (!query.isNullOrBlank()) {
            where += "(LOCATE(?, display_name) > 0 OR EXISTS (SELECT 1 FROM user_created_mod_ids i WHERE i.registration_id = user_created_mods.id AND LOCATE(?, i.mod_id) > 0))"
            arguments += query.trim()
            arguments += query.trim()
        }
        serverId?.let {
            where += "server_id = ?"
            arguments += it
        }
        enabled?.let {
            where += "enabled = ?"
            arguments += it
        }
        arguments += limit
        arguments += offset
        return select("WHERE ${where.joinToString(" AND ")} ORDER BY display_name, id LIMIT ? OFFSET ?", *arguments.toTypedArray())
    }

    /**
     * Stores a new registration and its mod ids.
     *
     * @param mod Registration; its id is ignored.
     * @return The generated id.
     * @throws org.springframework.dao.DuplicateKeyException when the identity or a mod id is already taken in the scope.
     */
    fun insert(mod: UserCreatedMod): Long {
        val keys = GeneratedKeyHolder()
        db.update({ connection ->
            connection
                .prepareStatement(
                    "INSERT INTO user_created_mods (scope_key, server_id, identity_key, loader, display_name, source_repository, classification, enabled, " +
                        "last_seen_version, last_seen_sha512, last_seen_at, notes, created_by, updated_by, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS
                ).apply {
                    listOf(
                        mod.scopeKey,
                        mod.serverId,
                        mod.identityKey,
                        mod.loader,
                        mod.displayName,
                        mod.sourceRepository,
                        mod.classification?.name,
                        mod.enabled,
                        mod.lastSeenVersion,
                        mod.lastSeenSha512,
                        mod.lastSeenAt?.let { Timestamp.from(Instant.parse(it)) },
                        mod.notes,
                        mod.createdBy,
                        mod.updatedBy,
                        Timestamp.from(Instant.parse(mod.createdAt)),
                        Timestamp.from(Instant.parse(mod.updatedAt))
                    ).forEachIndexed { index, value -> setObject(index + 1, value) }
                }
        }, keys)
        val id = requireNotNull(keys.key).toLong()
        mod.modIds.forEach { db.update("INSERT INTO user_created_mod_ids (registration_id, scope_key, mod_id) VALUES (?,?,?)", id, mod.scopeKey, it) }
        return id
    }

    /**
     * Stores the editable fields of a registration.
     *
     * @param mod Registration with its new values.
     */
    fun update(mod: UserCreatedMod) {
        db.update(
            "UPDATE user_created_mods SET display_name = ?, source_repository = ?, classification = ?, enabled = ?, notes = ?, updated_by = ?, updated_at = ? WHERE id = ?",
            mod.displayName,
            mod.sourceRepository,
            mod.classification?.name,
            mod.enabled,
            mod.notes,
            mod.updatedBy,
            Timestamp.from(Instant.parse(mod.updatedAt)),
            mod.id
        )
    }

    /**
     * Removes a registration; its mod ids cascade.
     *
     * @param id Registration id.
     */
    fun delete(id: Long) {
        db.update("DELETE FROM user_created_mods WHERE id = ?", id)
    }

    /**
     * Records the file a registration matched last.
     *
     * @param id Registration id.
     * @param version Declared mod version, if any.
     * @param sha512 File hash.
     */
    fun seen(id: Long, version: String?, sha512: String) {
        db.update(
            "UPDATE user_created_mods SET last_seen_version = ?, last_seen_sha512 = ?, last_seen_at = ? WHERE id = ?",
            version?.take(100),
            sha512,
            Timestamp.from(Instant.now()),
            id
        )
    }

    /**
     * Invalidates manifest previews of the servers a change affects.
     *
     * @param serverId The affected server, or null for every server.
     * @return Accepted snapshot ids of the affected servers.
     */
    fun invalidatePolicy(serverId: String?): List<String> {
        val clause = if (serverId == null) "" else " WHERE id = ?"
        val arguments = listOfNotNull(serverId).toTypedArray<Any>()
        db.update("UPDATE minecraft_servers SET policy_revision = policy_revision + 1$clause", *arguments)
        return db.queryForList("SELECT snapshot_id FROM minecraft_servers$clause", String::class.java, *arguments).filterNotNull()
    }
}
