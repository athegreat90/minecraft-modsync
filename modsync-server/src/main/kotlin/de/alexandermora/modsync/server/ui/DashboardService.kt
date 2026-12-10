package de.alexandermora.modsync.server.ui

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.ModProvider
import de.alexandermora.modsync.domain.PublicationPolicy
import de.alexandermora.modsync.domain.provider
import de.alexandermora.modsync.domain.uuid
import de.alexandermora.modsync.protocol.PublicationRecord
import de.alexandermora.modsync.protocol.ServerCoverage
import de.alexandermora.modsync.protocol.ServerInfo
import de.alexandermora.modsync.server.clientinventory.CoverageService
import de.alexandermora.modsync.server.config.CurseForgeProvider
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.knowledge.PublicModKnowledge
import de.alexandermora.modsync.server.publication.AUTO_RESOLVED
import de.alexandermora.modsync.server.publication.ManifestGateway
import de.alexandermora.modsync.server.publication.PublicationPersistence
import de.alexandermora.modsync.server.publication.ReviewState
import de.alexandermora.modsync.server.usercreated.UserCreatedMatch
import de.alexandermora.modsync.server.usercreated.UserCreatedService
import de.alexandermora.modsync.server.usercreated.declaredModIds
import kotlinx.serialization.Serializable
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

private const val HISTORY_LIMIT = 20
private const val SHORT_HASH = 12
private const val CURSEFORGE_SITE = "https://www.curseforge.com/"

/**
 * One row of the server overview.
 *
 * @property info Server summary.
 * @property policy Publication policy in force.
 */
@Serializable
data class ServerRow(val info: ServerInfo, val policy: PublicationPolicy)

/**
 * How a scanned file relates to the user-created registry.
 *
 * @property registrationId Matched registration.
 * @property global Whether the registration applies to every server.
 * @property status `EXCLUDED` (no external review), `CLASSIFICATION_REQUIRED` or `INCOMPATIBLE`.
 */
@Serializable
data class UserCreatedState(val registrationId: Long, val global: Boolean, val status: String)

/**
 * One scanned server mod with its approval state.
 *
 * @property fileName Scanned file name.
 * @property sha512 Full artifact hash.
 * @property shortHash Abbreviated hash for display.
 * @property classification Approved classification name, or null when unreviewed.
 * @property modIds Mod ids the file declares.
 * @property modVersion Version of its first mod, if declared.
 * @property userCreated Matching user-created registration, if any.
 * @property provider `MODRINTH` or `CURSEFORGE` when a publication already had that provider verify this exact file.
 * @property projectUrl Official page of that project, if known.
 * @property autoResolved Whether automatic publication recorded the approval from earlier evidence.
 * @property reviewState `APPROVED`, `NEEDS_REVIEW` (a person must classify it), `PENDING_PROVIDER` (a provider could not
 *   answer, retried automatically) or `AWAITING_EVALUATION` (the snapshot has not been evaluated yet).
 */
@Serializable
data class EntryRow(
    val fileName: String,
    val sha512: String,
    val shortHash: String,
    val classification: String?,
    val modIds: List<String>,
    val modVersion: String?,
    val userCreated: UserCreatedState?,
    val provider: String?,
    val projectUrl: String?,
    val autoResolved: Boolean,
    val reviewState: String
)

/**
 * One client-relevant artifact of the latest manifest.
 *
 * @property fileName Artifact file name.
 * @property projectId Provider project id.
 * @property versionId Provider version id.
 * @property classification Artifact classification.
 * @property provider `MODRINTH`, `CURSEFORGE` or `UNKNOWN`.
 * @property projectUrl Official page of the project or file, if known.
 * @property manualDownload Whether players have to get the file themselves.
 */
@Serializable
data class ManifestRow(
    val fileName: String,
    val projectId: String,
    val versionId: String,
    val classification: Classification,
    val provider: String,
    val projectUrl: String?,
    val manualDownload: Boolean
)

/**
 * Everything shown on a server page.
 *
 * @property info Server summary.
 * @property policy Publication policy in force.
 * @property entries Scanned mods with approval state.
 * @property unreviewed Number of entries only a person can classify.
 * @property pending Number of entries without an approval that automatic publication is still to settle.
 * @property manifestRevision Latest published revision, or null.
 * @property manifest Artifacts of the latest manifest.
 * @property coverage Client coverage, or null without a manifest.
 * @property history Recent publication attempts.
 * @property curseForgeStatus `DISABLED`, else how the latest CurseForge request went: `OK`, `UNAUTHORIZED`,
 *   `RATE_LIMITED` or `UNAVAILABLE`.
 */
@Serializable
data class ServerPage(
    val info: ServerInfo,
    val policy: PublicationPolicy,
    val entries: List<EntryRow>,
    val unreviewed: Int,
    val pending: Int,
    val manifestRevision: Long?,
    val manifest: List<ManifestRow>,
    val coverage: ServerCoverage?,
    val history: List<PublicationRecord>,
    val curseForgeStatus: String
)

/**
 * Assembles dashboard view models from persisted data only.
 *
 * @property inventory Inventory service.
 * @property manifests Manifest operations.
 * @property coverage Coverage computation.
 * @property persistence Publication policy and history storage.
 * @property registry User-created mods, read without recording anything.
 * @property knowledge Files a provider already verified.
 * @property curseForge The optional CurseForge integration.
 */
@Service
class DashboardService(
    private val inventory: InventoryService,
    private val manifests: ManifestGateway,
    private val coverage: CoverageService,
    private val persistence: PublicationPersistence,
    private val registry: UserCreatedService,
    private val knowledge: PublicModKnowledge,
    private val curseForge: CurseForgeProvider
) {
    /**
     * Lists all servers with their publication policies, using two queries.
     *
     * @return Rows ordered by server name.
     */
    fun overview(): List<ServerRow> {
        val policies = persistence.policies()
        return inventory.listServers().map { ServerRow(it, policies[it.id] ?: PublicationPolicy.MANUAL) }
    }

    /**
     * Builds the page of one server.
     *
     * Servers without an accepted inventory or published manifest yield empty sections instead of errors.
     *
     * Every read runs in one read-only transaction, so the database sees a single begin and commit instead of one per
     * repository call. Nothing under it writes: the services only read servers, inventory, overrides, manifests,
     * coverage and history.
     *
     * @param serverId Server UUID.
     * @return The page model.
     * @throws org.springframework.web.server.ResponseStatusException with 404 when the server does not exist.
     */
    @Transactional(readOnly = true)
    fun server(serverId: String): ServerPage {
        val id = uuid(serverId)
        val server = inventory.server(id)
        val approvals = inventory.overridesFor(id)
        val policy = persistence.policy(id) ?: PublicationPolicy.MANUAL
        val scanned = server.snapshotId?.let { scan -> inventory.entries(scan) }.orEmpty()
        val own = registry.describe(server, scanned)
        val verified = knowledge.verified(scanned.map { it.sha512 })
        val open = server.snapshotId?.takeIf { policy != PublicationPolicy.MANUAL && scanned.any { approvals[it.sha512] == null } }?.let { persistence.unresolved(id, it) }
        val entries =
            scanned.map { entry ->
                val override = approvals[entry.sha512]
                val approval = override?.classification
                val state = own[entry.sha512]?.let { (mod, match) -> UserCreatedState(mod.id, mod.serverId == null, statusOf(policy, match, approval)) }
                EntryRow(
                    entry.fileName,
                    entry.sha512,
                    entry.sha512.take(SHORT_HASH),
                    approval,
                    declaredModIds(entry),
                    entry.mods.firstOrNull()?.version,
                    state,
                    verified[entry.sha512]?.provider?.name,
                    verified[entry.sha512]?.let(::pageOf),
                    override?.reason?.startsWith(AUTO_RESOLVED) == true,
                    reviewStateOf(approval, policy, open, entry.fileName)
                )
            }
        val manifest: Manifest? = manifests.latest(id)
        return ServerPage(
            inventory.info(server),
            policy,
            entries,
            entries.count { it.reviewState == ReviewState.NEEDS_REVIEW },
            entries.count { it.reviewState == ReviewState.PENDING_PROVIDER || it.reviewState == ReviewState.AWAITING_EVALUATION },
            manifest?.revision,
            manifest?.artifacts.orEmpty().map { ManifestRow(it.fileName, it.projectId, it.versionId, it.classification, it.provider.name, pageOf(it), it.url == null) },
            manifest?.let { coverage.forManifest(id, it) },
            persistence.history(id, HISTORY_LIMIT),
            curseForge.client?.status?.name ?: "DISABLED"
        )
    }

    // Only links to the providers' own sites are shown.
    private fun pageOf(artifact: Artifact): String? =
        when (artifact.provider) {
            ModProvider.MODRINTH -> "https://modrinth.com/mod/${artifact.projectId}"
            ModProvider.CURSEFORGE -> artifact.pageUrl?.takeIf { it.startsWith(CURSEFORGE_SITE) }
            ModProvider.UNKNOWN -> null
        }

    // Under MANUAL nobody classifies automatically; otherwise what the newest evaluation of this snapshot left open decides,
    // and a snapshot nobody evaluated yet is simply waiting (null).
    private fun reviewStateOf(approval: String?, policy: PublicationPolicy, open: Map<String, String>?, file: String): String =
        when {
            approval != null -> ReviewState.APPROVED
            policy == PublicationPolicy.MANUAL -> ReviewState.NEEDS_REVIEW
            else -> open?.get(file) ?: ReviewState.AWAITING_EVALUATION
        }

    // Mirrors decidePublication: REVIEW_UNKNOWN needs an approval of the exact file, other policies also accept the registration's.
    private fun statusOf(policy: PublicationPolicy, match: UserCreatedMatch, approval: String?): String {
        val classified = approval != null || (policy != PublicationPolicy.REVIEW_UNKNOWN && match.classification != null)
        return when {
            match.artifact == null -> "INCOMPATIBLE"
            classified -> "EXCLUDED"
            else -> "CLASSIFICATION_REQUIRED"
        }
    }
}
