package de.alexandermora.modsync.server.manifest

import de.alexandermora.modsync.curseforge.CurseForgeUnavailable
import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.CURSEFORGE_ID_PREFIX
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Evidence
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.ModProvider
import de.alexandermora.modsync.domain.provider
import de.alexandermora.modsync.domain.safeFileName
import de.alexandermora.modsync.domain.uuid
import de.alexandermora.modsync.domain.validHash
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.modrinth.ModrinthUnavailable
import de.alexandermora.modsync.protocol.PublishRequest
import de.alexandermora.modsync.protocol.SyncReport
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.resolver.Resolver
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.common.notFound
import de.alexandermora.modsync.server.common.reject
import de.alexandermora.modsync.server.common.requireState
import de.alexandermora.modsync.server.config.CurseForgeProvider
import de.alexandermora.modsync.server.inventory.ClassificationOverride
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.inventory.MinecraftServerRepository
import de.alexandermora.modsync.server.knowledge.PublicModKnowledge
import de.alexandermora.modsync.server.usercreated.UserCreatedLookup
import de.alexandermora.modsync.server.usercreated.UserCreatedMatch
import kotlinx.serialization.encodeToString
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.util.UUID

private val REPORT_STATUSES = setOf("SUCCESS", "FAILED", "ROLLED_BACK")

/**
 * Copies the mods declared in the scanned inventory file onto a published artifact.
 *
 * Clients use them to recognize installed files of the same mod under other file names. The identity comes from
 * the very JAR the artifact pins by hash, so it is as trustworthy as the inventory.
 *
 * @receiver Artifact being published.
 * @param scanned Inventory entry with the same hash, or null when the artifact was not scanned.
 * @return The artifact carrying the scanned mods, or unchanged when nothing was scanned.
 */
internal fun Artifact.withInventoryMods(scanned: ModEntry?): Artifact = if (scanned == null || scanned.sha512 != sha512) this else copy(mods = scanned.mods)

/**
 * Builds, publishes and serves immutable manifest revisions and records client sync reports.
 *
 * @property inventory Inventory service providing snapshots and overrides.
 * @property servers Server repository, locked on publication.
 * @property manifests Manifest head repository.
 * @property revisions Manifest revision repository.
 * @property history Synchronization history repository.
 * @property modrinth Modrinth client used to attach verified metadata.
 * @property audit Audit log writer.
 * @property knowledge Files already verified by a provider.
 * @property curseForge The optional CurseForge integration.
 * @property userCreated The administrator's own mods, which are never sent to a provider.
 */
@Service
class ManifestService(
    private val inventory: InventoryService,
    private val servers: MinecraftServerRepository,
    private val manifests: ServerManifestRepository,
    private val revisions: ManifestRevisionRepository,
    private val history: SynchronizationHistoryRepository,
    private val modrinth: Modrinth,
    private val audit: AuditService,
    private val knowledge: PublicModKnowledge,
    private val curseForge: CurseForgeProvider,
    private val userCreated: UserCreatedLookup
) {
    /**
     * Loads a published manifest.
     *
     * @param serverId Server UUID.
     * @param revision Revision number, or null for the latest.
     * @return The manifest; aborts with 404 when absent.
     */
    fun manifest(serverId: String, revision: Long?): Manifest {
        val id = uuid(serverId)
        val number = revision ?: (manifests.findById(id).orElse(null) ?: notFound()).latestRevision
        val stored = revisions.findById(ManifestRevisionId(id, number)).orElse(null) ?: notFound()
        return wire.decodeFromString<Manifest>(stored.payload)
    }

    /**
     * Builds and validates the next manifest without storing it.
     *
     * Requires the request to be based on the server's latest committed snapshot, an explicit approval for every
     * scanned artifact, unique project pins and a dependency/compatibility check by the resolver. Approved
     * classifications always override what the request claims. Downloadable and CurseForge artifacts are rebuilt from
     * what their provider says; a user-created file is only accepted as a manual artifact.
     *
     * @param serverId Server UUID.
     * @param request Scan id and artifact selection.
     * @param pending Approvals automatic publication has not stored yet, by exact hash. They complete the stored ones for
     *   this preview only and, like [InventoryService.approveAutomatically], never replace a stored approval unless
     *   they come from a user-created registration. Manual callers pass none and need stored approvals.
     * @return The candidate manifest with the next revision number.
     */
    fun preview(serverId: String, request: PublishRequest, pending: Map<String, ClassificationOverride> = emptyMap()): Manifest = candidate(serverId, request, pending, userCreated::match)

    /**
     * Builds and validates the next manifest like [preview], but records nothing, not even which build of a
     * user-created mod was matched. A caller that publishes the candidate has to record that match itself.
     *
     * @param serverId Server UUID.
     * @param request Scan id and artifact selection.
     * @return The candidate manifest with the next revision number.
     */
    fun inspect(serverId: String, request: PublishRequest): Manifest = candidate(serverId, request, emptyMap(), userCreated::matchWithoutRecording)

    private fun candidate(
        serverId: String,
        request: PublishRequest,
        pending: Map<String, ClassificationOverride>,
        userCreatedFiles: (String, List<ModEntry>) -> Map<String, UserCreatedMatch>
    ): Manifest {
        val server = inventory.server(serverId)
        requireState(server.snapshotId == request.scanId, "Publish requires latest committed snapshot")
        val snapshot = inventory.committedSnapshot(request.scanId)
        val entries = inventory.entries(request.scanId)
        val stored = inventory.overridesFor(serverId)
        val overrides = stored + pending.filter { (hash, approval) -> hash !in stored || approval.source == ClassificationOverride.SOURCE_USER_CREATED }
        requireState(entries.all { overrides[it.sha512] != null }, "Every inventory artifact needs an explicit classification approval")
        val own = userCreatedFiles(serverId, entries).keys
        val (fromCurseForge, others) = request.artifacts.partition { it.provider == ModProvider.CURSEFORGE }
        val downloadable = others.filter { it.url != null }
        requireState((downloadable + fromCurseForge).none { it.sha512 in own }, "A user-created file can only be published as a manual artifact")
        val verified = verified(downloadable.map { it.sha512 })
        val curseForged = verifiedByCurseForge(fromCurseForge, entries)
        val pinned =
            request.artifacts.map { artifact ->
                require(validHash(artifact.sha512) && safeFileName(artifact.fileName) && artifact.classification != Classification.UNKNOWN)
                val scanned = entries.find { it.sha512 == artifact.sha512 }
                val approval = scanned?.let { overrides.getValue(it.sha512) }
                val classification = approval?.let { Classification.valueOf(it.classification) } ?: artifact.classification
                val evidence = listOf(Evidence("administrator", approval?.reason ?: "Explicit dependency approval"))
                val trusted =
                    when {
                        artifact.provider == ModProvider.CURSEFORGE -> {
                            curseForged.getValue(artifact.sha512)
                        }

                        artifact.url != null -> {
                            verified[artifact.sha512] ?: reject("Artifact is not available from Modrinth; manual resolution required")
                        }

                        else -> {
                            requireState(scanned != null && scanned.size == artifact.size, "Manual artifact must match scanned inventory")
                            // A link nobody verified is never passed on to players.
                            artifact.copy(pageUrl = null)
                        }
                    }
                trusted.copy(classification = classification, evidence = evidence).withInventoryMods(scanned)
            }
        val artifacts = withCrossProviderDependencies(pinned, entries.filterNot { it.sha512 in own })
        requireState(entries.all { e -> artifacts.any { it.sha512 == e.sha512 } }, "Manifest must account for every scanned artifact")
        requireState(artifacts.map { it.projectId }.distinct().size == artifacts.size, "Duplicate project pins")
        val manifest =
            Manifest(
                serverId,
                server.revision + 1,
                server.minecraftVersion,
                server.loader,
                server.loaderVersion,
                artifacts,
                Instant.now().toString(),
                snapshot.digest,
                server.policyRevision
            )
        val validation = Resolver().plan(manifest, emptyList(), artifacts.map { ModEntry(it.fileName, it.sha512, it.size) }, emptyMap(), includeOptional = true)
        requireState(!validation.blocked, "Manifest has unresolved dependencies or compatibility conflicts")
        return manifest
    }

    /** Identifies the downloadable artifacts of a candidate, asking Modrinth only for hashes not yet verified; an outage is a 503, not a refusal. */
    private fun verified(hashes: List<String>): Map<String, Artifact> {
        require(hashes.all(::validHash))
        val known = knowledge.verified(hashes)
        val missing = hashes.filterNot { it in known }
        if (missing.isEmpty()) return known
        return try {
            known + modrinth.artifacts(missing)
        } catch (error: ModrinthUnavailable) {
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Modrinth is temporarily unavailable", error)
        }
    }

    /**
     * Rebuilds the CurseForge artifacts of a candidate from the knowledge base, else from CurseForge itself, so that
     * nothing the request claims about them is trusted. Aborts with 409 when one cannot be confirmed.
     */
    private fun verifiedByCurseForge(
        requested: List<Artifact>,
        entries: List<ModEntry>
    ): Map<String, Artifact> {
        if (requested.isEmpty()) return emptyMap()
        require(requested.all { validHash(it.sha512) })
        val stored = knowledge.verified(requested.map { it.sha512 })
        val missing = requested.filterNot { stored[it.sha512]?.projectId == it.projectId }.map { it.sha512 }.toSet()
        val asked = if (missing.isEmpty()) emptyMap() else askCurseForge(entries.filter { it.sha512 in missing })
        return requested.associate { artifact ->
            val found = stored[artifact.sha512]?.takeIf { it.projectId == artifact.projectId }
            val confirmed = found ?: asked[artifact.sha512]?.find { it.projectId == artifact.projectId }
            artifact.sha512 to (confirmed ?: reject("Artifact is not verified by CurseForge; manual resolution required"))
        }
    }

    /**
     * Points a `curseforge:` dependency at the artifact from another provider that is a file CurseForge publishes for
     * that very project, verified by size and SHA-1. Nothing is matched by name.
     */
    private fun withCrossProviderDependencies(
        artifacts: List<Artifact>,
        entries: List<ModEntry>
    ): List<Artifact> {
        val present = artifacts.map { it.projectId }.toSet()
        val unsatisfied =
            artifacts
                .flatMap { it.dependencies }
                .map { it.projectId }
                .filter { it.startsWith(CURSEFORGE_ID_PREFIX) && it !in present }
                .toSet()
        if (unsatisfied.isEmpty() || curseForge.client == null) return artifacts
        val others = artifacts.filter { it.provider != ModProvider.CURSEFORGE }.associateBy { it.sha512 }
        val aliases =
            askCurseForge(entries.filter { it.sha512 in others })
                .flatMap { (sha512, projects) -> projects.map { it.projectId to others.getValue(sha512).projectId } }
                .filter { it.first in unsatisfied }
                .toMap()
        return artifacts.map { artifact ->
            artifact.copy(dependencies = artifact.dependencies.map { d -> aliases[d.projectId]?.let { d.copy(projectId = it, versionId = null) } ?: d })
        }
    }

    /** Identifies files through CurseForge; an outage is a 503, and a disabled CurseForge confirms nothing. */
    private fun askCurseForge(files: List<ModEntry>): Map<String, List<Artifact>> {
        val client = curseForge.client ?: return emptyMap()
        return try {
            client.identify(files)
        } catch (error: CurseForgeUnavailable) {
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "CurseForge is temporarily unavailable", error)
        }
    }

    /**
     * Stores a previewed manifest as the server's next immutable revision.
     *
     * Under a server lock it rejects the candidate when the policy revision, accepted snapshot or revision number
     * moved since the preview, so revisions are strictly sequential.
     *
     * @param actor Administrator recorded in the audit log.
     * @param candidate Manifest produced by [preview].
     * @param scanId Snapshot the candidate was based on.
     * @return The published manifest.
     */
    @Transactional fun publish(actor: String, candidate: Manifest, scanId: String): Manifest {
        val server = servers.lockById(candidate.serverId) ?: notFound()
        requireState(server.policyRevision == candidate.policyRevision, "Classification policy changed; preview again")
        requireState(server.snapshotId == scanId && server.revision + 1 == candidate.revision, "Inventory or manifest changed; preview again")
        val head = manifests.findById(candidate.serverId).orElse(null) ?: ServerManifest(candidate.serverId)
        head.latestRevision = candidate.revision
        manifests.saveAndFlush(head)
        revisions.saveAndFlush(ManifestRevision(candidate.serverId, candidate.revision, wire.encodeToString(candidate), Instant.parse(candidate.createdAt)))
        server.revision = candidate.revision
        servers.saveAndFlush(server)
        knowledge.record(candidate)
        audit.record(actor, "manifest-published", "${candidate.serverId}:${candidate.revision}")
        return candidate
    }

    /**
     * Records the outcome a client device reports for applying an existing manifest revision.
     *
     * @param deviceId Authenticated device UUID.
     * @param report Server, revision and status; aborts with 404 for unknown revisions.
     */
    @Transactional fun report(deviceId: String, report: SyncReport) {
        require(report.status in REPORT_STATUSES)
        val server = uuid(report.serverId)
        if (!revisions.existsById(ManifestRevisionId(server, report.revision))) notFound()
        history.saveAndFlush(SynchronizationHistory(UUID.randomUUID().toString(), deviceId, report.serverId, report.revision, report.status))
    }
}
