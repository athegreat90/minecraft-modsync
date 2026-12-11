package de.alexandermora.modsync.server.modupdate

import de.alexandermora.modsync.curseforge.CurseForgeStatus
import de.alexandermora.modsync.curseforge.CurseForgeUnavailable
import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.CURSEFORGE_ID_PREFIX
import de.alexandermora.modsync.domain.Dependency
import de.alexandermora.modsync.domain.DependencyKind
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.ModProvider
import de.alexandermora.modsync.domain.ModRelease
import de.alexandermora.modsync.domain.ReleaseType
import de.alexandermora.modsync.domain.UpdateSelection
import de.alexandermora.modsync.domain.UpdateStatus
import de.alexandermora.modsync.domain.curseForgeId
import de.alexandermora.modsync.domain.safeFileName
import de.alexandermora.modsync.domain.selectUpdate
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.protocol.ProviderHttpError
import de.alexandermora.modsync.protocol.ProviderRateLimited
import de.alexandermora.modsync.protocol.ProviderUnavailable
import de.alexandermora.modsync.server.config.CurseForgeProvider
import de.alexandermora.modsync.server.knowledge.PublicModKnowledge
import de.alexandermora.modsync.server.publication.AMBIGUOUS
import de.alexandermora.modsync.server.publication.ArtifactResolver
import de.alexandermora.modsync.server.publication.NO_FINGERPRINT
import de.alexandermora.modsync.server.publication.Resolution
import de.alexandermora.modsync.server.usercreated.UserCreatedLookup
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.springframework.stereotype.Component
import java.time.Instant

private const val MAX_CHANGELOG = 4000
private const val NOT_FOUND = 404
private val UNTRUSTED_CURSEFORGE_STATES = setOf(5, 6)
private val CURSEFORGE_TYPES = mapOf(2 to ReleaseType.BETA, 3 to ReleaseType.ALPHA)
private val CURSEFORGE_RELATIONS = mapOf(3 to DependencyKind.REQUIRED, 5 to DependencyKind.INCOMPATIBLE)

/**
 * The Minecraft installation updates must fit.
 *
 * @property minecraftVersion Exact Minecraft version.
 * @property loader Mod loader name.
 */
data class UpdateTarget(
    val minecraftVersion: String,
    val loader: String
)

/**
 * Finds the updates of one inventory. It only reads from the mod providers; nothing is written anywhere.
 *
 * A file the administrator registered as their own is never sent to a provider. A provider that cannot answer yields a
 * status that says so for each of its files, never "up to date", and is not asked again during the same run.
 *
 * @property modrinth Modrinth API client.
 * @property curseForge The optional CurseForge integration.
 * @property userCreated Registry of the administrator's own mods.
 * @property knowledge Files already verified by earlier publications.
 * @property resolver Identifies the other files.
 */
@Component
class ModUpdateDiscovery(
    private val modrinth: Modrinth,
    private val curseForge: CurseForgeProvider,
    private val userCreated: UserCreatedLookup,
    private val knowledge: PublicModKnowledge,
    private val resolver: ArtifactResolver
) {
    private val logger = KotlinLogging.logger {}

    /** What one run knows besides the file it is looking at. */
    private class Run(
        val target: UpdateTarget,
        val fresh: Boolean,
        val installedProjects: Set<String>
    ) {
        /** Providers that stopped answering, with the status their remaining files get. */
        val down = mutableMapOf<ModProvider, UpdateStatus>()
    }

    /**
     * Checks every file of an inventory.
     *
     * @param serverId Server UUID, for its user-created registrations.
     * @param target Minecraft version and loader of the server.
     * @param entries Files of the accepted snapshot.
     * @param fresh Ignore cached version lists.
     * @return One result per file, in the given order.
     */
    fun discover(
        serverId: String,
        target: UpdateTarget,
        entries: List<ModEntry>,
        fresh: Boolean
    ): List<ModUpdateEntry> {
        val own = userCreated.match(serverId, entries)
        val public = entries.filterNot { it.sha512 in own }
        val verified = knowledge.verified(public.map { it.sha512 })
        val unknown = public.filterNot { it.sha512 in verified }
        val resolved =
            verified.mapValues { Resolution.Identified(it.value) as Resolution } +
                if (unknown.isEmpty()) emptyMap() else resolver.resolve(unknown)
        val run =
            Run(
                target,
                fresh,
                resolved.values
                    .filterIsInstance<Resolution.Identified>()
                    .map { it.artifact.projectId }
                    .toSet()
            )
        val duplicated =
            entries
                .flatMap { it.modIds.distinct() }
                .groupingBy { it }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        return entries.map { entry ->
            val blank = blank(entry)
            if (entry.sha512 in own) {
                blank.copy(status = UpdateStatus.USER_CREATED_EXCLUDED)
            } else {
                guardDuplicates(entry, duplicated, check(blank, resolved[entry.sha512] ?: Resolution.NotFound, run))
            }
        }
    }

    /**
     * Finds the release to add when a selected update requires a project that is not installed.
     *
     * @param projectId Provider-qualified project id.
     * @param target Minecraft version and loader of the server.
     * @return The newest stable release, or null when there is none, the provider does not answer, or the project is
     * on CurseForge and has to be downloaded by hand.
     */
    fun newestStable(
        projectId: String,
        target: UpdateTarget
    ): ModRelease? {
        if (projectId.startsWith(CURSEFORGE_ID_PREFIX)) return null
        return runCatching {
            modrinth
                .compatibleVersions(projectId, target.minecraftVersion, target.loader, false)
                .mapNotNull { modrinthRelease(projectId, it) }
                .filter { it.type == ReleaseType.RELEASE }
                .maxByOrNull { Instant.parse(it.publishedAt) }
        }.onFailure { logger.warn(it) { "Dependency lookup failed for project $projectId" } }
            .getOrNull()
    }

    private fun blank(entry: ModEntry) =
        ModUpdateEntry(
            fileName = entry.fileName,
            sha512 = entry.sha512,
            name = entry.modIds.firstOrNull() ?: entry.fileName,
            status = UpdateStatus.ERROR,
            installedVersion = entry.mods.firstOrNull()?.version
        )

    /** Two installed files with one mod id cannot be updated safely: a person has to pick one first. */
    private fun guardDuplicates(
        entry: ModEntry,
        duplicated: Set<String>,
        result: ModUpdateEntry
    ): ModUpdateEntry {
        val shared = entry.modIds.filter { it in duplicated }
        if (shared.isEmpty() || result.status != UpdateStatus.UPDATE_AVAILABLE) return result
        return result.copy(
            status = UpdateStatus.MANUAL_REVIEW_REQUIRED,
            warnings = result.warnings + "Several installed files provide ${shared.joinToString()}"
        )
    }

    private fun check(
        blank: ModUpdateEntry,
        resolution: Resolution,
        run: Run
    ): ModUpdateEntry =
        when (resolution) {
            is Resolution.Identified -> {
                identified(blank, resolution.artifact, run)
            }

            Resolution.NotFound -> {
                blank.copy(status = UpdateStatus.PROVIDER_NOT_FOUND)
            }

            Resolution.TemporarilyUnavailable -> {
                blank.copy(status = curseForgeFailure())
            }

            is Resolution.Unverified -> {
                blank.copy(
                    status =
                        when (resolution.reason) {
                            NO_FINGERPRINT -> UpdateStatus.AGENT_UNSUPPORTED
                            AMBIGUOUS -> UpdateStatus.MANUAL_REVIEW_REQUIRED
                            else -> UpdateStatus.PROVIDER_NOT_FOUND
                        },
                    warnings = listOf(resolution.reason)
                )
            }
        }

    private fun identified(
        blank: ModUpdateEntry,
        artifact: Artifact,
        run: Run
    ): ModUpdateEntry {
        val provider = if (artifact.projectId.startsWith(CURSEFORGE_ID_PREFIX)) ModProvider.CURSEFORGE else ModProvider.MODRINTH
        val known = blank.copy(provider = provider.name, projectId = artifact.projectId, installedVersionId = artifact.versionId)
        run.down[provider]?.let { return known.copy(status = it) }
        return runCatching {
            if (provider == ModProvider.CURSEFORGE) curseForgeUpdate(known, artifact, run) else modrinthUpdate(known, artifact, run)
        }.getOrElse { error ->
            logger.warn(error) { "Update lookup failed for project ${artifact.projectId}" }
            val status = failureStatus(error)
            if (error is ProviderUnavailable) run.down[provider] = status
            known.copy(status = status)
        }
    }

    private fun modrinthUpdate(
        entry: ModUpdateEntry,
        artifact: Artifact,
        run: Run
    ): ModUpdateEntry {
        val target = run.target
        val releases =
            modrinth
                .compatibleVersions(artifact.projectId, target.minecraftVersion, target.loader, run.fresh)
                .mapNotNull { modrinthRelease(artifact.projectId, it) }
        val installed =
            releases.find { it.versionId == artifact.versionId }
                ?: modrinthRelease(artifact.projectId, modrinth.version(artifact.versionId))
                ?: return entry.copy(status = UpdateStatus.MANUAL_REVIEW_REQUIRED)
        return result(entry.copy(installedVersion = installed.version), selectUpdate(installed, releases, target.minecraftVersion), run)
    }

    /** A Modrinth version as a release; null when it lists no file that could be installed. */
    private fun modrinthRelease(
        project: String,
        version: JsonObject
    ): ModRelease? {
        val files = version.array("files").map { it.jsonObject }
        val file = files.find { it.text("primary") == "true" } ?: files.firstOrNull() ?: return null
        val id = version.getValue("id").jsonPrimitive.content
        return ModRelease(
            versionId = id,
            version = version.text("version_number"),
            type = ReleaseType.entries.find { it.name.equals(version.text("version_type"), true) } ?: ReleaseType.ALPHA,
            publishedAt = version.text("date_published").orEmpty(),
            fileName = file.getValue("filename").jsonPrimitive.content,
            size = file.getValue("size").jsonPrimitive.long,
            sha512 = file.getValue("hashes").jsonObject.text("sha512"),
            url = file.text("url"),
            pageUrl = "https://modrinth.com/mod/$project/version/$id",
            dependencies =
                version.array("dependencies").map { it.jsonObject }.mapNotNull { dependency ->
                    val kind = DependencyKind.entries.find { it.name.equals(dependency.text("dependency_type"), true) }
                    dependency.text("project_id")?.let { Dependency(it, dependency.text("version_id"), kind ?: DependencyKind.OPTIONAL) }
                },
            changelog = version.text("changelog")?.take(MAX_CHANGELOG)
        )
    }

    private fun curseForgeUpdate(
        entry: ModUpdateEntry,
        artifact: Artifact,
        run: Run
    ): ModUpdateEntry {
        val client = curseForge.client ?: return entry.copy(status = UpdateStatus.PROVIDER_DISABLED)
        val project = artifact.projectId.removePrefix(CURSEFORGE_ID_PREFIX).toLong()
        val releases =
            client
                .compatibleFiles(project, run.target.minecraftVersion, run.target.loader, run.fresh)
                .filter { it["fileStatus"]?.jsonPrimitive?.int !in UNTRUSTED_CURSEFORGE_STATES }
                .map { curseForgeRelease(artifact, it) }
        val installed =
            releases.find { it.versionId == artifact.versionId }
                ?: return entry.copy(
                    status = UpdateStatus.MANUAL_REVIEW_REQUIRED,
                    warnings = listOf("CurseForge does not list the installed file for this Minecraft version")
                )
        val selection = selectUpdate(installed, releases, run.target.minecraftVersion, dateOnly = true)
        val checked = result(entry, selection, run)
        if (checked.status != UpdateStatus.UPDATE_AVAILABLE) return checked
        val newest = selection.newer.first()
        val changelog = client.changelog(project, newest.versionId.removePrefix(CURSEFORGE_ID_PREFIX).toLong())?.take(MAX_CHANGELOG)

        fun withChangelog(release: ModRelease?) = if (release?.versionId == newest.versionId) release.copy(changelog = changelog) else release
        return checked.copy(
            status = UpdateStatus.MANUAL_DOWNLOAD_REQUIRED,
            stable = withChangelog(checked.stable),
            prerelease = withChangelog(checked.prerelease)
        )
    }

    /** A CurseForge file as a release. It never carries a download address: CurseForge files are downloaded by hand. */
    private fun curseForgeRelease(
        installed: Artifact,
        file: JsonObject
    ): ModRelease {
        val id = file.getValue("id").jsonPrimitive.long
        val name = file.text("fileName").orEmpty()
        return ModRelease(
            versionId = curseForgeId(id),
            version = file.text("displayName"),
            type = CURSEFORGE_TYPES[file["releaseType"]?.jsonPrimitive?.int] ?: ReleaseType.RELEASE,
            publishedAt = file.text("fileDate").orEmpty(),
            fileName = name.takeIf(::safeFileName) ?: "curseforge-$id.jar",
            size = file["fileLength"]?.jsonPrimitive?.long ?: 0,
            pageUrl = installed.pageUrl?.let { "${it.substringBeforeLast('/')}/$id" },
            dependencies =
                file.array("dependencies").map { it.jsonObject }.map {
                    Dependency(curseForgeId(it.getValue("modId").jsonPrimitive.long), null, CURSEFORGE_RELATIONS[it["relationType"]?.jsonPrimitive?.int] ?: DependencyKind.OPTIONAL)
                }
        )
    }

    /** Fills in the selected releases and what their dependencies mean for this server. */
    private fun result(
        entry: ModUpdateEntry,
        selection: UpdateSelection,
        run: Run
    ): ModUpdateEntry {
        val offered = selection.stable ?: selection.prerelease
        val dependencies = offered?.dependencies.orEmpty()
        val conflicts = dependencies.filter { it.kind == DependencyKind.INCOMPATIBLE && it.projectId in run.installedProjects }
        val missing = dependencies.filter { it.kind == DependencyKind.REQUIRED && it.projectId !in run.installedProjects }
        return entry.copy(
            status = if (conflicts.isEmpty()) selection.status else UpdateStatus.DEPENDENCY_CONFLICT,
            stable = selection.stable,
            prerelease = selection.prerelease,
            warnings =
                conflicts.map { "Incompatible with installed project ${it.projectId}" } +
                    missing.map { "Also requires project ${it.projectId}" }
        )
    }

    private fun failureStatus(error: Throwable): UpdateStatus =
        when {
            error is CurseForgeUnavailable -> curseForgeFailure()
            error is ProviderUnavailable && error.cause is ProviderRateLimited -> UpdateStatus.PROVIDER_RATE_LIMITED
            error is ProviderUnavailable -> UpdateStatus.PROVIDER_UNAVAILABLE
            error is ProviderHttpError && error.status == NOT_FOUND -> UpdateStatus.PROVIDER_NOT_FOUND
            else -> UpdateStatus.ERROR
        }

    /** Why a provider did not answer, as precisely as CurseForge's last request allows. */
    private fun curseForgeFailure(): UpdateStatus =
        when (curseForge.client?.status) {
            CurseForgeStatus.UNAUTHORIZED -> UpdateStatus.PROVIDER_UNAUTHORIZED
            CurseForgeStatus.RATE_LIMITED -> UpdateStatus.PROVIDER_RATE_LIMITED
            else -> UpdateStatus.PROVIDER_UNAVAILABLE
        }

    private fun JsonObject.text(name: String): String? = this[name]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.array(name: String): JsonArray = this[name]?.let { runCatching { it.jsonArray }.getOrNull() } ?: JsonArray(emptyList())
}
