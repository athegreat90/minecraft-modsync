package de.alexandermora.modsync.server.usercreated

import de.alexandermora.modsync.domain.Classification
import jakarta.persistence.CollectionTable
import jakarta.persistence.Column
import jakarta.persistence.ElementCollection
import jakarta.persistence.Embeddable
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.Table
import kotlinx.serialization.Serializable
import org.hibernate.annotations.BatchSize
import org.hibernate.annotations.DynamicUpdate
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * One mod id of a registration.
 *
 * @property scopeKey Scope of the owning registration; a mod id is unique within it.
 * @property modId Mod id the file declares.
 */
@Embeddable
data class UserCreatedModId(
    @Column(name = "scope_key", nullable = false, length = 36) var scopeKey: String = "",
    @Column(name = "mod_id", nullable = false, length = 128) var modId: String = ""
)

/**
 * Registration row.
 *
 * @property id Generated identifier.
 * @property scopeKey Server UUID or [GLOBAL_SCOPE].
 * @property serverId Server the registration is limited to, or null when it is global.
 * @property identityKey Hash of loader and mod ids.
 * @property loader Lower-case mod loader.
 * @property displayName Name chosen by the administrator.
 * @property sourceRepository Where the source lives, informational.
 * @property classification Classification name, or null while undecided.
 * @property enabled Whether matching files skip external resolution.
 * @property lastSeenVersion Mod version of the last matched file.
 * @property lastSeenSha512 Hash of the last matched file.
 * @property lastSeenAt When it was last matched.
 * @property notes Free text.
 * @property createdBy Administrator who registered it.
 * @property updatedBy Administrator who last changed it.
 * @property createdAt Registration time.
 * @property updatedAt Last change time.
 * @property modIds Mod ids, loaded with the row in batches.
 */
@Entity
@Table(name = "user_created_mods")
@DynamicUpdate
class UserCreatedEntity(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) var id: Long? = null,
    @Column(name = "scope_key", nullable = false, length = 36) var scopeKey: String = "",
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "server_id", length = 36) var serverId: String? = null,
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "identity_key", nullable = false, length = 64) var identityKey: String = "",
    @Column(nullable = false, length = 80) var loader: String = "",
    @Column(name = "display_name", nullable = false, length = 200) var displayName: String = "",
    @Column(name = "source_repository", length = 500) var sourceRepository: String? = null,
    @Column(length = 30) var classification: String? = null,
    @Column(nullable = false) var enabled: Boolean = true,
    @Column(name = "last_seen_version", length = 100) var lastSeenVersion: String? = null,
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "last_seen_sha512", length = 128) var lastSeenSha512: String? = null,
    @Column(name = "last_seen_at") var lastSeenAt: Instant? = null,
    @Column(length = 1000) var notes: String? = null,
    @Column(name = "created_by", nullable = false, length = 100) var createdBy: String = "",
    @Column(name = "updated_by", nullable = false, length = 100) var updatedBy: String = "",
    @Column(name = "created_at", nullable = false) var createdAt: Instant = Instant.EPOCH,
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = Instant.EPOCH,
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "user_created_mod_ids", joinColumns = [JoinColumn(name = "registration_id")])
    @BatchSize(size = 100)
    var modIds: MutableSet<UserCreatedModId> = mutableSetOf()
) {
    /**
     * Copies the row into the form the API returns.
     *
     * @return Detached view with the mod ids sorted.
     */
    fun view() =
        UserCreatedMod(
            requireNotNull(id),
            serverId,
            identityKey,
            loader,
            modIds.map { it.modId }.sorted(),
            displayName,
            sourceRepository,
            classification?.let(Classification::valueOf),
            enabled,
            lastSeenVersion,
            lastSeenSha512,
            lastSeenAt?.toString(),
            notes,
            createdBy,
            updatedBy,
            createdAt.toString(),
            updatedAt.toString()
        )
}

/**
 * One user-created mod registration as the API returns it.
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
)

/** Repository of [UserCreatedEntity] rows. */
@Repository
interface UserCreatedRepository : JpaRepository<UserCreatedEntity, Long> {
    /**
     * Counts the registrations that currently apply.
     *
     * @return Enabled registrations.
     */
    fun countByEnabledTrue(): Long

    /**
     * Tells whether an enabled registration last matched any of these files, on any server.
     *
     * @param lastSeenSha512 File hashes; never empty.
     * @return Whether one did.
     */
    fun existsByEnabledTrueAndLastSeenSha512In(lastSeenSha512: Collection<String>): Boolean

    /**
     * Reads the registration with an identity in a scope.
     *
     * @param scopeKey Server UUID or [GLOBAL_SCOPE].
     * @param identityKey Identity hash.
     * @return The registration, or null.
     */
    fun findByScopeKeyAndIdentityKey(scopeKey: String, identityKey: String): UserCreatedEntity?

    /**
     * Lists the enabled registrations of a loader in some scopes.
     *
     * @param loader Lower-case loader.
     * @param scopeKeys Scopes to include.
     * @return Matching registrations in no particular order.
     */
    fun findByEnabledTrueAndLoaderAndScopeKeyIn(loader: String, scopeKeys: Collection<String>): List<UserCreatedEntity>

    /**
     * Searches registrations.
     *
     * @param query Text matched against display name and mod ids, or null.
     * @param serverId Only this server's own registrations, or null for all.
     * @param enabled Only enabled or disabled ones, or null for both.
     * @param page Page and order to return.
     * @return Matching registrations.
     */
    @Query(
        "select m from UserCreatedEntity m where (:serverId is null or m.serverId = :serverId) and (:enabled is null or m.enabled = :enabled) " +
            "and (:query is null or locate(:query, m.displayName) > 0 or exists (select i from m.modIds i where locate(:query, i.modId) > 0))"
    )
    fun search(query: String?, serverId: String?, enabled: Boolean?, page: Pageable): List<UserCreatedEntity>

    /**
     * Records the file a registration matched last, without touching what an administrator may be editing.
     *
     * @param id Registration id.
     * @param version Declared mod version, if any.
     * @param sha512 File hash.
     * @param at Match time.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update UserCreatedEntity m set m.lastSeenVersion = :version, m.lastSeenSha512 = :sha512, m.lastSeenAt = :at where m.id = :id")
    fun seen(id: Long, version: String?, sha512: String, at: Instant)
}
