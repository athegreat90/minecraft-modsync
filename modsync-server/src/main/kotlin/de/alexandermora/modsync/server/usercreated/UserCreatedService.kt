package de.alexandermora.modsync.server.usercreated

import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.validHash
import de.alexandermora.modsync.protocol.OverrideRequest
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.common.notFound
import de.alexandermora.modsync.server.common.reject
import de.alexandermora.modsync.server.common.requireState
import de.alexandermora.modsync.server.inventory.InventoryService
import kotlinx.serialization.Serializable
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

private const val PAGE_SIZE = 50

/**
 * Request to register a scanned file as a user-created mod.
 *
 * @property serverId Server whose accepted inventory contains the file.
 * @property sha512 Hash of that file; mod ids and loader are read from the stored inventory, not from the caller.
 * @property displayName Name shown to administrators.
 * @property global Whether the registration applies to every server with the same loader.
 * @property classification Client/server classification, when already known.
 * @property sourceRepository Where the source lives.
 * @property notes Free text.
 */
@Serializable
data class RegisterUserCreated(
    val serverId: String,
    val sha512: String,
    val displayName: String,
    val global: Boolean = false,
    val classification: Classification? = null,
    val sourceRepository: String? = null,
    val notes: String? = null
)

/**
 * Partial change of a registration; absent fields stay as they are.
 *
 * @property displayName New name.
 * @property classification New classification; `UNKNOWN` clears it.
 * @property sourceRepository New source location; blank clears it.
 * @property notes New notes; blank clears them.
 * @property enabled Whether the registration applies.
 */
@Serializable
data class UpdateUserCreated(
    val displayName: String? = null,
    val classification: Classification? = null,
    val sourceRepository: String? = null,
    val notes: String? = null,
    val enabled: Boolean? = null
)

/**
 * Outcome of a registry change.
 *
 * @property mod The registration after the change.
 * @property snapshots Accepted snapshots whose publication should be evaluated again.
 */
data class RegistryChange(val mod: UserCreatedMod, val snapshots: List<String>)

/**
 * Administrator-controlled registry of personally developed mods.
 *
 * @property persistence Registry storage.
 * @property inventory Inventory service providing the scanned files and approvals.
 * @property audit Audit log writer.
 */
@Service
class UserCreatedService(
    private val persistence: UserCreatedPersistence,
    private val inventory: InventoryService,
    private val audit: AuditService
) : UserCreatedLookup {
    override fun match(serverId: String, entries: List<ModEntry>): Map<String, UserCreatedMatch> {
        val server = inventory.server(serverId)
        // Later entries win in associateBy, so a server registration overrides a global one.
        val registrations = persistence.enabledFor(server.id, server.loader.lowercase()).associateBy { it.identityKey }
        if (registrations.isEmpty()) return emptyMap()
        return entries
            .mapNotNull { entry ->
                val ids = declaredModIds(entry).ifEmpty { return@mapNotNull null }
                val mod = registrations[identityKey(server.loader, ids)] ?: return@mapNotNull null
                if (mod.lastSeenSha512 != entry.sha512) persistence.seen(mod.id, entry.mods.firstOrNull()?.version, entry.sha512)
                entry.sha512 to userCreatedMatch(mod.id, mod.classification, entry, server.minecraftVersion, server.loader)
            }.toMap()
    }

    /**
     * Searches the registry.
     *
     * @param query Text matched against name and mod ids.
     * @param serverId Only this server's own registrations.
     * @param enabled Filter by state.
     * @param page Zero-based page of 50.
     * @return One page of registrations.
     */
    fun search(query: String?, serverId: String?, enabled: Boolean?, page: Int): List<UserCreatedMod> {
        require(page in 0..10_000 && (query?.length ?: 0) <= 200)
        return persistence.search(query, serverId, enabled, PAGE_SIZE, page * PAGE_SIZE)
    }

    /**
     * Reads one registration.
     *
     * @param id Registration id.
     * @return The registration; aborts with 404 when absent.
     */
    fun get(id: Long): UserCreatedMod = persistence.find(id) ?: notFound()

    /**
     * Registers a file of a server's accepted inventory. Repeating a registration with matching details returns it, and
     * with a classification also approves the named file; differing details or a disabled registration are refused.
     *
     * @param actor Administrator.
     * @param request File and description.
     * @return The registration; aborts with 409 when the file is not in the inventory, declares no mod id or one of
     *   its mod ids is already registered in the scope.
     */
    @Transactional fun register(actor: String, request: RegisterUserCreated): RegistryChange {
        require(validHash(request.sha512) && request.classification != Classification.UNKNOWN)
        validate(request.displayName, request.sourceRepository, request.notes)
        val server = inventory.server(request.serverId)
        val entry =
            inventory.entries(inventory.acceptedSnapshot(server.id)).find { it.sha512 == request.sha512 }
                ?: reject("File is not in the server's accepted inventory")
        val ids = declaredModIds(entry)
        requireState(ids.isNotEmpty() && ids.all { it.length <= 128 }, "File declares no usable mod id")
        val now = Instant.now().toString()
        val draft =
            UserCreatedMod(
                0,
                server.id.takeUnless { request.global },
                identityKey(server.loader, ids),
                server.loader.lowercase(),
                ids,
                request.displayName.trim(),
                request.sourceRepository.blankToNull(),
                request.classification,
                true,
                entry.mods
                    .firstOrNull()
                    ?.version
                    ?.take(100),
                entry.sha512,
                now,
                request.notes.blankToNull(),
                actor,
                actor,
                now,
                now
            )
        persistence.findByIdentity(draft.scopeKey, draft.identityKey)?.let { return registeredAgain(actor, it, request, server.id, entry.sha512) }
        val id =
            try {
                persistence.insert(draft)
            } catch (_: DuplicateKeyException) {
                reject("A mod id of this file is already registered in this scope")
            }
        request.classification?.let { approve(actor, server.id, entry.sha512, it, id) }
        return changed(actor, "user-created-registered", get(id))
    }

    /**
     * Changes a registration. It never approves a file: the request names no hash, and the last matched one may be
     * an unreviewed build.
     *
     * @param actor Administrator.
     * @param id Registration id.
     * @param request Fields to change.
     * @return The updated registration.
     */
    @Transactional fun update(actor: String, id: Long, request: UpdateUserCreated): RegistryChange {
        val current = get(id)
        val next =
            current.copy(
                displayName = request.displayName?.trim() ?: current.displayName,
                classification = if (request.classification == null) current.classification else request.classification.takeIf { it != Classification.UNKNOWN },
                sourceRepository = if (request.sourceRepository == null) current.sourceRepository else request.sourceRepository.blankToNull(),
                notes = if (request.notes == null) current.notes else request.notes.blankToNull(),
                enabled = request.enabled ?: current.enabled,
                updatedBy = actor,
                updatedAt = Instant.now().toString()
            )
        validate(next.displayName, next.sourceRepository, next.notes)
        persistence.update(next)
        val action = if (current.enabled && !next.enabled) "user-created-disabled" else "user-created-updated"
        return changed(actor, action, get(id))
    }

    /**
     * Removes a registration. Approvals already recorded for individual files stay.
     *
     * @param actor Administrator.
     * @param id Registration id.
     * @return The removed registration.
     */
    @Transactional fun remove(actor: String, id: Long): RegistryChange {
        val current = get(id)
        persistence.delete(id)
        return changed(actor, "user-created-removed", current)
    }

    // A repeat may approve the file it names; anything it would change goes through update and is never dropped silently.
    private fun registeredAgain(actor: String, current: UserCreatedMod, request: RegisterUserCreated, serverId: String, sha512: String): RegistryChange {
        requireState(current.enabled, "This mod's registration is disabled; enable or remove it")
        requireState(current.describes(request), "This mod is already registered with different details; change the registration instead")
        val unchanged = RegistryChange(current, emptyList())
        val classification = request.classification ?: return unchanged
        if (inventory.overridesFor(serverId)[sha512]?.classification == classification.name) return unchanged
        approve(actor, serverId, sha512, classification, current.id)
        return changed(actor, "user-created-file-approved", current)
    }

    private fun UserCreatedMod.describes(request: RegisterUserCreated): Boolean {
        val optional =
            listOf(
                request.classification to classification,
                request.sourceRepository.blankToNull() to sourceRepository,
                request.notes.blankToNull() to notes
            )
        return displayName == request.displayName.trim() && optional.all { (wanted, stored) -> wanted == null || wanted == stored }
    }

    private fun approve(actor: String, serverId: String, sha512: String, classification: Classification, id: Long) =
        inventory.classify(actor, serverId, OverrideRequest(sha512, classification, "User-created registration #$id"))

    // Runs after any approve(): the JDBC revision bump must not be overwritten by a later JPA flush of the server row.
    private fun changed(actor: String, action: String, mod: UserCreatedMod): RegistryChange {
        val snapshots = persistence.invalidatePolicy(mod.serverId)
        audit.record(actor, action, "user-created:${mod.id}")
        return RegistryChange(mod, snapshots)
    }

    private fun validate(displayName: String, sourceRepository: String?, notes: String?) {
        require(displayName.isNotBlank() && displayName.length <= 200)
        require((sourceRepository?.length ?: 0) <= 500 && (notes?.length ?: 0) <= 1000)
    }

    private fun String?.blankToNull() = this?.trim()?.ifEmpty { null }
}
