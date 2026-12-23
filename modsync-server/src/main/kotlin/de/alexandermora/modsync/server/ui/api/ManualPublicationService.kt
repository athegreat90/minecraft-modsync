package de.alexandermora.modsync.server.ui.api

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.ModProvider
import de.alexandermora.modsync.domain.PublicationPolicy
import de.alexandermora.modsync.domain.provider
import de.alexandermora.modsync.domain.sha512
import de.alexandermora.modsync.protocol.ProviderBudget
import de.alexandermora.modsync.protocol.PublishRequest
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.server.common.Conflict
import de.alexandermora.modsync.server.common.ServiceUnavailable
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.inventory.MinecraftServer
import de.alexandermora.modsync.server.knowledge.PublicModKnowledge
import de.alexandermora.modsync.server.manifest.ManifestService
import de.alexandermora.modsync.server.publication.ArtifactResolver
import de.alexandermora.modsync.server.publication.AutoPublicationService
import de.alexandermora.modsync.server.publication.ManifestGateway
import de.alexandermora.modsync.server.publication.PublicationPersistence
import de.alexandermora.modsync.server.publication.Resolution
import de.alexandermora.modsync.server.publication.UNAVAILABLE
import de.alexandermora.modsync.server.usercreated.UserCreatedMatch
import de.alexandermora.modsync.server.usercreated.UserCreatedService
import kotlinx.serialization.encodeToString
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

/** Below the 30 seconds the dashboard waits, so a slow provider gives a typed refusal instead of an unknown outcome. */
private const val BUDGET_MILLIS = 25_000L

private const val MANUAL_SOURCE = "MANUAL"
private const val MANUAL_ID_LENGTH = 32
private const val VERSION_ID_LENGTH = 12
private const val NOT_APPROVED = "Not approved yet: classify this file first"
private const val INCOMPATIBLE = "User-created: the declared Minecraft range does not include this server's version"
private const val INVALID_CANDIDATE = "The manifest is invalid: a file has a name or hash that cannot be published"

/** What one scanned file contributes: the artifact to publish, or why there is none. */
private class Judged(val artifact: Artifact? = null, val problem: String? = null)

/**
 * A preview with the server state, scanned files, user-created matches and validated manifest behind it; [unavailable]
 * when a provider could not answer.
 */
private class Draft(
    val view: ManualPreview,
    val server: MinecraftServer,
    val entries: List<ModEntry>,
    val own: Map<String, UserCreatedMatch>,
    val manifest: Manifest?,
    val unavailable: Boolean
)

/**
 * Publishes the accepted inventory of a server on an administrator's explicit confirmation.
 *
 * It selects one artifact per scanned file and leaves every rule to the manifest validation that scripts and automatic
 * publication use. A file becomes a manual artifact only when the providers answered that they do not know it; an outage or a
 * file that could not be checked blocks the publication instead.
 *
 * @property inventory Inventory service providing snapshots, approvals and the server lock.
 * @property manifests Manifest operations.
 * @property validator The manifest validation, used without recording anything.
 * @property resolver Hash-based artifact identification.
 * @property persistence Publication history storage.
 * @property registry User-created mods, which are never looked up externally; only a confirmation records their match.
 * @property knowledge Files a provider already verified.
 */
@Service
class ManualPublicationService(
    private val inventory: InventoryService,
    private val manifests: ManifestGateway,
    private val validator: ManifestService,
    private val resolver: ArtifactResolver,
    private val persistence: PublicationPersistence,
    private val registry: UserCreatedService,
    private val knowledge: PublicModKnowledge
) {
    /**
     * Builds the preview of the next revision without publishing anything.
     *
     * @param serverId Server UUID.
     * @return The preview; aborts with 404 for an unknown server and 409 without an accepted inventory.
     */
    fun preview(serverId: String): ManualPreview = draft(serverId).view

    /**
     * Publishes the next revision, provided a fresh preview still has the confirmed identity.
     *
     * Providers are asked before the transaction. Under the server lock the state is compared again, then the user-created
     * matches, the revision, its history row and the audit event are written together, so of two confirmations of one preview
     * only the first publishes.
     *
     * @param actor Administrator recorded in the history and the audit log.
     * @param serverId Server UUID.
     * @param previewId Identity of the preview the administrator confirmed.
     * @return The published revision.
     */
    fun publish(actor: String, serverId: String, previewId: String): ManualPublished {
        val draft = draft(serverId)
        if (draft.unavailable) throw ServiceUnavailable("PROVIDER_UNAVAILABLE", "The provider is temporarily unavailable")
        if (draft.view.blockers.isNotEmpty()) throw Conflict("PUBLICATION_BLOCKED", "Some files block this publication. Preview again to see them.")
        val manifest = draft.manifest?.takeIf { draft.view.previewId == previewId } ?: throw stale()
        val before = draft.server
        val scanId = draft.view.scanId
        val unchanged = { now: MinecraftServer ->
            now.snapshotId == scanId &&
                now.policyRevision == before.policyRevision &&
                now.revision == before.revision &&
                now.publicationPolicy == before.publicationPolicy
        }
        val revision =
            inventory.withLockedServer(before.id, unchanged) {
                // Records which build each registration matched; matches that differ from the preview roll that back.
                if (registry.match(before.id, draft.entries) != draft.own) throw stale()
                val published = manifests.publish(actor, manifest, scanId)
                val policy = PublicationPolicy.valueOf(before.publicationPolicy)
                persistence.record(before.id, scanId, policy, AutoPublicationService.PUBLISHED, published.revision, "Published manually (preview $previewId)", actor)
                published.revision
            }
        return ManualPublished(revision ?: throw stale())
    }

    private fun stale() = Conflict("PREVIEW_STALE", "The server changed since the preview. Preview again.")

    private fun draft(serverId: String): Draft = ProviderBudget.within(BUDGET_MILLIS) { draftWithinBudget(serverId) }

    private fun draftWithinBudget(serverId: String): Draft {
        // Read first: a change after this fails the comparison below or the one under the lock instead of slipping through.
        val server = inventory.server(serverId)
        val scanId = server.snapshotId ?: throw Conflict("NO_INVENTORY", "The server has no accepted inventory yet.")
        val entries = inventory.entries(scanId)
        val approvals =
            inventory
                .overridesFor(server.id)
                .mapValues { Classification.valueOf(it.value.classification) }
                .filterValues { it != Classification.UNKNOWN }
        val latest = manifests.latest(server.id)
        val own = registry.describe(server, entries).mapValues { (_, registered) -> registered.second }
        val judged = judge(server, entries, own, latest)
        val open =
            entries.flatMap { entry ->
                listOfNotNull(NOT_APPROVED.takeIf { entry.sha512 !in approvals }, judged.getValue(entry.sha512).problem).map { ManualBlocker(entry.fileName, it) }
            }
        val (manifest, refusal) = if (open.isEmpty()) validated(server.id, scanId, entries, judged, approvals) else Pair(null, null)
        // The rows shown come from the state read above, so a manifest built from a later one must not be offered with them.
        if (manifest != null && (manifest.policyRevision != server.policyRevision || manifest.revision != server.revision + 1)) throw stale()
        val published = latest?.artifacts.orEmpty().associateBy { it.sha512 }
        val unchanged = manifest != null && manifest.content() == latest?.content()
        val scanned = entries.map { it.sha512 }.toSet()
        val view =
            ManualPreview(
                previewId = manifest?.takeUnless { unchanged }?.let { identityOf(it, scanId, server.publicationPolicy) },
                serverId = server.id,
                serverName = server.name,
                minecraftVersion = server.minecraftVersion,
                loader = server.loader,
                loaderVersion = server.loaderVersion,
                scanId = scanId,
                currentRevision = latest?.revision,
                revision = server.revision + 1,
                unchanged = unchanged,
                blockers = open + listOfNotNull(refusal?.let { ManualBlocker(null, it) }),
                files = manifest?.let { publishedRows(it, published) } ?: scannedRows(entries, judged, approvals, published),
                removed = published.values.filterNot { it.sha512 in scanned }.map { ManualRemoval(it.fileName, it.sha512, it.classification) }
            )
        return Draft(view, server, entries, own, manifest, judged.values.any { it.problem == UNAVAILABLE })
    }

    /** Exactly what a confirmation publishes: the provider or an earlier manifest may name a file differently than the scan. */
    private fun publishedRows(manifest: Manifest, published: Map<String, Artifact>): List<ManualFile> =
        manifest.artifacts.map { ManualFile(it.fileName, it.sha512, it.classification, sourceOf(it), changeOf(published[it.sha512], it, it.classification)) }

    /** Without a valid manifest, what is known about each scanned file. */
    private fun scannedRows(
        entries: List<ModEntry>,
        judged: Map<String, Judged>,
        approvals: Map<String, Classification>,
        published: Map<String, Artifact>
    ): List<ManualFile> =
        entries.map { entry ->
            val hash = entry.sha512
            val approved = approvals[hash]
            ManualFile(entry.fileName, hash, approved, judged.getValue(hash).artifact?.let(::sourceOf), changeOf(published[hash], null, approved))
        }

    /** Runs the existing manifest validation; a refusal is returned as its reason, a provider failure is thrown. */
    private fun validated(
        serverId: String,
        scanId: String,
        entries: List<ModEntry>,
        judged: Map<String, Judged>,
        approvals: Map<String, Classification>
    ): Pair<Manifest?, String?> {
        val artifacts = entries.mapNotNull { judged.getValue(it.sha512).artifact?.copy(classification = approvals.getValue(it.sha512)) }
        return try {
            Pair(validator.inspect(serverId, PublishRequest(scanId, artifacts)), null)
        } catch (error: ResponseStatusException) {
            if (error.statusCode.value() != HttpStatus.CONFLICT.value()) throw error
            Pair(null, error.reason ?: INVALID_CANDIDATE)
        } catch (_: IllegalArgumentException) {
            Pair(null, INVALID_CANDIDATE)
        }
    }

    /** Finds the artifact of every scanned file, by exact hash. A published manual file keeps the project id players already have. */
    private fun judge(
        server: MinecraftServer,
        entries: List<ModEntry>,
        own: Map<String, UserCreatedMatch>,
        latest: Manifest?
    ): Map<String, Judged> {
        val external = entries.filterNot { it.sha512 in own }
        val verified = knowledge.verified(external.map { it.sha512 })
        val unknown = external.filterNot { it.sha512 in verified }
        val found = if (unknown.isEmpty()) emptyMap() else resolver.resolve(unknown)
        val published =
            latest
                ?.artifacts
                .orEmpty()
                .filter { it.url == null }
                .associateBy { it.sha512 }
        return entries.associate { entry ->
            val hash = entry.sha512
            val match = own[hash]
            val known = verified[hash]
            hash to
                when {
                    match != null -> match.artifact?.let { Judged(it) } ?: Judged(problem = INCOMPATIBLE)
                    known != null -> Judged(known)
                    else -> judged(found[hash]) { published[hash]?.copy(fileName = entry.fileName) ?: manualArtifact(server, entry) }
                }
        }
    }

    /** Only the answer that no provider knows the file makes it [manual]. */
    private fun judged(resolution: Resolution?, manual: () -> Artifact): Judged =
        when (resolution) {
            is Resolution.Identified -> Judged(resolution.artifact)
            is Resolution.Unverified -> Judged(problem = resolution.reason)
            Resolution.NotFound -> Judged(manual())
            Resolution.TemporarilyUnavailable, null -> Judged(problem = UNAVAILABLE)
        }

    /** A file only the administrator vouches for, named after its bytes because nothing else about it is verified. */
    private fun manualArtifact(server: MinecraftServer, entry: ModEntry) =
        Artifact(
            projectId = "manual:${entry.sha512.take(MANUAL_ID_LENGTH)}",
            versionId = "local-${entry.sha512.take(VERSION_ID_LENGTH)}",
            fileName = entry.fileName,
            sha512 = entry.sha512,
            size = entry.size,
            minecraftVersions = setOf(server.minecraftVersion),
            loaders = setOf(server.loader),
            classification = Classification.UNKNOWN
        )

    private fun sourceOf(artifact: Artifact): String = if (artifact.provider == ModProvider.UNKNOWN) MANUAL_SOURCE else artifact.provider.name

    /** Compares a file with the latest manifest; while the next one is blocked only the classification can be compared. */
    private fun changeOf(before: Artifact?, after: Artifact?, approved: Classification?): ManualChange {
        if (before == null) return ManualChange.ADDED
        val same = if (after == null) before.classification == approved else before.content() == after.content()
        return if (same) ManualChange.UNCHANGED else ManualChange.CHANGED
    }

    /** What an artifact means to a client: everything except the wording of its approval. */
    private fun Artifact.content(): Artifact = copy(evidence = emptyList())

    /** What a manifest says, server-only files included, apart from when and from which state it was built. */
    private fun Manifest.content(): Manifest =
        copy(revision = 0, artifacts = artifacts.map { it.content() }.sortedBy { it.sha512 }, createdAt = "", inventoryDigest = "", policyRevision = 0)

    /** The manifest already names its server, revision and classification policy revision; only its creation time is left out. */
    private fun identityOf(manifest: Manifest, scanId: String, policy: String): String =
        sha512("$scanId\n$policy\n${wire.encodeToString(manifest.copy(createdAt = ""))}".toByteArray())
}
