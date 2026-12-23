package de.alexandermora.modsync.server.usercreated

import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.validHash
import de.alexandermora.modsync.protocol.OverrideRequest
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.common.notFound
import de.alexandermora.modsync.server.common.reject
import de.alexandermora.modsync.server.common.requireState
import de.alexandermora.modsync.server.inventory.ClassificationOverride
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.inventory.MinecraftServer
import kotlinx.serialization.Serializable
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.temporal.ChronoUnit

private const val PAGE_SIZE = 50

private val SORTS = mapOf("name" to Sort.by("displayName", "id"), "updated" to Sort.by(Sort.Order.desc("updatedAt"), Sort.Order.desc("id")))

/**
 * Registry counters.
 *
 * @property total All registrations.
 * @property enabled Registrations that currently apply.
 */
@Serializable
data class UserCreatedSummary(val total: Long, val enabled: Long)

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
 * @property registrations Registry storage.
 * @property inventory Inventory service providing the scanned files and approvals.
 * @property audit Audit log writer.
 */
@Service
class UserCreatedService(
    private val registrations: UserCreatedRepository,
    private val inventory: InventoryService,
    private val audit: AuditService
) : UserCreatedLookup {
    override fun match(serverId: String, entries: List<ModEntry>): Map<String, UserCreatedMatch> {
        val server = inventory.server(serverId)
        return matching(server, entries).associate { (entry, mod, match) ->
            if (mod.lastSeenSha512 != entry.sha512) {
                registrations.seen(
                    mod.id,
                    entry.mods
                        .firstOrNull()
                        ?.version
                        ?.take(100),
                    entry.sha512,
                    now()
                )
            }
            entry.sha512 to match
        }
    }

    override fun matchWithoutRecording(serverId: String, entries: List<ModEntry>): Map<String, UserCreatedMatch> = describe(inventory.server(serverId), entries).mapValues { it.value.second }

    /**
     * Matches a server's files like [match], but records nothing; used to display them.
     *
     * @param server Server whose loader and Minecraft version apply.
     * @param entries Scanned entries.
     * @return Registration and match keyed by exact hash.
     */
    fun describe(server: MinecraftServer, entries: List<ModEntry>): Map<String, Pair<UserCreatedMod, UserCreatedMatch>> =
        matching(server, entries).associate { (entry, mod, match) -> entry.sha512 to (mod to match) }

    private fun matching(server: MinecraftServer, entries: List<ModEntry>): List<Triple<ModEntry, UserCreatedMod, UserCreatedMatch>> {
        // Server registrations sort last and later entries win in associateBy, so they override global ones.
        val applicable =
            registrations
                .findByEnabledTrueAndLoaderAndScopeKeyIn(server.loader.lowercase(), listOf(GLOBAL_SCOPE, server.id))
                .map { it.view() }
                .sortedBy { it.serverId != null }
                .associateBy { it.identityKey }
        if (applicable.isEmpty()) return emptyList()
        return entries.mapNotNull { entry ->
            val ids = declaredModIds(entry).ifEmpty { return@mapNotNull null }
            val mod = applicable[identityKey(server.loader, ids)] ?: return@mapNotNull null
            Triple(entry, mod, userCreatedMatch(mod.id, mod.classification, entry, server.minecraftVersion, server.loader))
        }
    }

    /**
     * Counts registrations.
     *
     * @return Total and enabled registrations.
     */
    fun summary() = UserCreatedSummary(registrations.count(), registrations.countByEnabledTrue())

    /**
     * Searches the registry.
     *
     * @param query Text matched against name and mod ids.
     * @param serverId Only this server's own registrations.
     * @param enabled Filter by state.
     * @param page Zero-based page of 50.
     * @param sort `name` (default) or `updated` for the last changed first.
     * @return One page of registrations.
     */
    fun search(query: String?, serverId: String?, enabled: Boolean?, page: Int, sort: String = "name"): List<UserCreatedMod> {
        require(page in 0..10_000 && (query?.length ?: 0) <= 200 && sort in SORTS)
        return registrations.search(query?.trim()?.ifEmpty { null }, serverId, enabled, PageRequest.of(page, PAGE_SIZE, SORTS.getValue(sort))).map { it.view() }
    }

    /**
     * Reads one registration.
     *
     * @param id Registration id.
     * @return The registration; aborts with 404 when absent.
     */
    fun get(id: Long): UserCreatedMod = entity(id).view()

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
        val scope = if (request.global) GLOBAL_SCOPE else server.id
        val identity = identityKey(server.loader, ids)
        registrations.findByScopeKeyAndIdentityKey(scope, identity)?.let { return registeredAgain(actor, it.view(), request, server.id, entry.sha512) }
        val now = now()
        val draft =
            UserCreatedEntity(
                scopeKey = scope,
                serverId = server.id.takeUnless { request.global },
                identityKey = identity,
                loader = server.loader.lowercase(),
                displayName = request.displayName.trim(),
                sourceRepository = request.sourceRepository.blankToNull(),
                classification = request.classification?.name,
                lastSeenVersion =
                    entry.mods
                        .firstOrNull()
                        ?.version
                        ?.take(100),
                lastSeenSha512 = entry.sha512,
                lastSeenAt = now,
                notes = request.notes.blankToNull(),
                createdBy = actor,
                updatedBy = actor,
                createdAt = now,
                updatedAt = now,
                modIds = ids.map { UserCreatedModId(scope, it) }.toMutableSet()
            )
        val created =
            try {
                registrations.saveAndFlush(draft).view()
            } catch (_: DataIntegrityViolationException) {
                reject("A mod id of this file is already registered in this scope")
            }
        request.classification?.let { approve(actor, server.id, entry.sha512, it, created.id) }
        return changed(actor, "user-created-registered", created)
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
        val mod = entity(id)
        val wasEnabled = mod.enabled
        request.displayName?.let { mod.displayName = it.trim() }
        request.classification?.let { wanted -> mod.classification = wanted.takeIf { it != Classification.UNKNOWN }?.name }
        request.sourceRepository?.let { mod.sourceRepository = it.blankToNull() }
        request.notes?.let { mod.notes = it.blankToNull() }
        request.enabled?.let { mod.enabled = it }
        mod.updatedBy = actor
        mod.updatedAt = now()
        validate(mod.displayName, mod.sourceRepository, mod.notes)
        val action = if (wasEnabled && !mod.enabled) "user-created-disabled" else "user-created-updated"
        return changed(actor, action, registrations.saveAndFlush(mod).view())
    }

    /**
     * Removes a registration. Approvals already recorded for individual files stay.
     *
     * @param actor Administrator.
     * @param id Registration id.
     * @return The removed registration.
     */
    @Transactional fun remove(actor: String, id: Long): RegistryChange {
        val mod = entity(id)
        val removed = mod.view()
        registrations.delete(mod)
        registrations.flush()
        return changed(actor, "user-created-removed", removed)
    }

    private fun entity(id: Long): UserCreatedEntity = registrations.findById(id).orElse(null) ?: notFound()

    // The database keeps microseconds; truncating makes the returned view equal to what is read back.
    private fun now(): Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)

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
        inventory.classify(actor, serverId, OverrideRequest(sha512, classification, "User-created registration #$id"), ClassificationOverride.SOURCE_USER_CREATED)

    private fun changed(actor: String, action: String, mod: UserCreatedMod): RegistryChange {
        val snapshots = inventory.invalidatePolicy(mod.serverId)
        audit.record(actor, action, "user-created:${mod.id}")
        return RegistryChange(mod, snapshots)
    }

    private fun validate(displayName: String, sourceRepository: String?, notes: String?) {
        require(displayName.isNotBlank() && displayName.length <= 200)
        require((sourceRepository?.length ?: 0) <= 500 && (notes?.length ?: 0) <= 1000)
    }

    private fun String?.blankToNull() = this?.trim()?.ifEmpty { null }
}
