package de.alexandermora.modsync.server.modupdate

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Dependency
import de.alexandermora.modsync.domain.DependencyKind
import de.alexandermora.modsync.domain.ModRelease
import de.alexandermora.modsync.domain.ReleaseChannel
import de.alexandermora.modsync.domain.UpdateStatus
import de.alexandermora.modsync.domain.safeFileName
import de.alexandermora.modsync.domain.validHash
import de.alexandermora.modsync.protocol.UpdateOperation
import de.alexandermora.modsync.protocol.UpdatePlan
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.knowledge.PublicModKnowledge
import kotlinx.serialization.Serializable
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

private val PLAN_LIFETIME: Duration = Duration.ofMinutes(30)
private const val DOWNLOAD_PREFIX = "https://cdn.modrinth.com/data/"
private const val MAX_SELECTIONS = 500
private const val MAX_ADDITIONS = 50

/**
 * One update the administrator ticked.
 *
 * @property sha512 Installed file to replace.
 * @property versionId Release to install instead.
 */
@Serializable
data class UpdateChoice(
    val sha512: String,
    val versionId: String
)

/**
 * Asks for a dry run.
 *
 * @property choices Selected updates.
 * @property channel Which release types the administrator accepts.
 */
@Serializable
data class ModUpdatePlanRequest(
    val choices: List<UpdateChoice>,
    val channel: ReleaseChannel = ReleaseChannel.STABLE_ONLY
)

/**
 * Result of a dry run: either a plan that can be approved, or the reasons there is none.
 *
 * @property plan Exact file operations, including dependencies that must be added; null when there are problems.
 * @property problems Why the selection cannot be installed.
 */
@Serializable
data class ModUpdatePreview(
    val plan: UpdatePlan? = null,
    val problems: List<String> = emptyList()
)

/**
 * Turns a selection into exact file operations and checks the whole resulting mod set. No Minecraft file is touched.
 *
 * @property updates Stored update check the selection refers to.
 * @property inventory Accepted inventories.
 * @property discovery Finds releases of dependencies that have to be added.
 * @property knowledge Dependencies of the files that stay installed.
 * @property plans Stores approved-ready plans.
 */
@Service
class ModUpdatePlans(
    private val updates: ModUpdateService,
    private val inventory: InventoryService,
    private val discovery: ModUpdateDiscovery,
    private val knowledge: PublicModKnowledge,
    private val plans: ModUpdateStore
) {
    /** A file the plan installs, and the installed entry it replaces, if any. */
    private data class Change(
        val project: String,
        val release: ModRelease,
        val replaces: ModUpdateEntry?
    )

    /**
     * Builds and stores a plan.
     *
     * @param actor Administrator asking.
     * @param serverId Server UUID.
     * @param request Selected updates.
     * @return The plan, or every problem found.
     */
    fun preview(
        actor: String,
        serverId: String,
        request: ModUpdatePlanRequest
    ): ModUpdatePreview {
        require(request.choices.size in 1..MAX_SELECTIONS && request.choices.distinctBy { it.sha512 }.size == request.choices.size)
        // Read before the check result, so the plan can never name a newer inventory than the one it was built from.
        val scan = inventory.acceptedSnapshot(serverId)
        val view = updates.view(serverId)
        if (view.checkedAt == null || view.stale) return ModUpdatePreview(problems = listOf("The inventory changed; check for updates again"))
        val problems = mutableListOf<String>()
        val selected = request.choices.mapNotNull { choice -> select(view.entries, choice, request.channel, problems) }
        val target = UpdateTarget(view.minecraftVersion, view.loader)
        val changes = withDependencies(target, view.entries, selected, problems)
        checkResult(view.entries, changes, problems)
        if (problems.isNotEmpty()) return ModUpdatePreview(problems = problems.distinct())
        return ModUpdatePreview(store(actor, scan, view, changes))
    }

    private fun select(
        entries: List<ModUpdateEntry>,
        choice: UpdateChoice,
        channel: ReleaseChannel,
        problems: MutableList<String>
    ): Change? {
        val entry = entries.find { it.sha512 == choice.sha512 }
        val release = listOfNotNull(entry?.stable, entry?.prerelease).find { it.versionId == choice.versionId }
        if (entry?.status != UpdateStatus.UPDATE_AVAILABLE || release == null || entry.projectId == null) {
            problems += "${entry?.name ?: "A selected mod"} has no installable update with that version"
            return null
        }
        if (!channel.allows(release.type)) problems += "${entry.name}: ${release.type.name.lowercase()} releases need explicit approval"
        return Change(entry.projectId, release, entry)
    }

    /** Adds the newest stable release of every required project that is neither installed nor selected. */
    private fun withDependencies(
        target: UpdateTarget,
        entries: List<ModUpdateEntry>,
        selected: List<Change>,
        problems: MutableList<String>
    ): List<Change> {
        val changes = selected.toMutableList()
        val present = (entries.mapNotNull { it.projectId } + selected.map { it.project }).toMutableSet()
        var index = 0
        while (index < changes.size) {
            val required = changes[index++].release.dependencies.filter { it.kind == DependencyKind.REQUIRED && it.projectId !in present }
            for (dependency in required) {
                present += dependency.projectId
                val release = if (changes.size - selected.size < MAX_ADDITIONS) discovery.newestStable(dependency.projectId, target) else null
                if (release == null) {
                    problems += "Required project ${dependency.projectId} could not be added automatically. " +
                        "It may have no stable Modrinth release, or Modrinth did not answer; try again later"
                } else {
                    changes += Change(dependency.projectId, release, null)
                }
            }
        }
        return changes
    }

    /** Validates the mod set as it would be after the plan: dependencies, incompatibilities and file names. */
    private fun checkResult(
        entries: List<ModUpdateEntry>,
        changes: List<Change>,
        problems: MutableList<String>
    ) {
        val replaced = changes.mapNotNull { it.replaces?.sha512 }.toSet()
        val staying = entries.filterNot { it.sha512 in replaced }
        val versions =
            staying.mapNotNull { entry -> entry.projectId?.let { it to entry.installedVersionId } }.toMap() +
                changes.associate { it.project to it.release.versionId }
        val installed: Map<String, Artifact> = knowledge.verified(staying.map { it.sha512 })
        val declared =
            changes.map { it.release.fileName to it.release.dependencies } +
                staying.map { it.fileName to installed[it.sha512]?.dependencies.orEmpty() }
        declared.forEach { (owner, dependencies) -> problems += dependencies.mapNotNull { conflict(owner, it, versions) } }
        checkFiles(staying, changes, problems)
    }

    /** What is wrong with one dependency given the versions that would be installed, or null. */
    private fun conflict(
        owner: String,
        dependency: Dependency,
        versions: Map<String, String?>
    ): String? {
        val project = dependency.projectId
        if (project !in versions) return null
        // null when the dependency does not pin a version
        val pinMatches = dependency.versionId?.let { it == versions[project] }
        return when {
            dependency.kind == DependencyKind.INCOMPATIBLE && pinMatches != false -> "$owner is incompatible with project $project"
            dependency.kind == DependencyKind.REQUIRED && pinMatches == false -> "$owner needs version ${dependency.versionId} of project $project"
            else -> null
        }
    }

    /** Every new file must be verifiable and must not take the name of another file. */
    private fun checkFiles(
        staying: List<ModUpdateEntry>,
        changes: List<Change>,
        problems: MutableList<String>
    ) {
        val taken = staying.map { it.fileName.lowercase() }.toSet()
        changes.forEach { change ->
            val name = change.release.fileName
            if (!installable(change.release)) problems += "$name cannot be downloaded and verified automatically"
            if (name.lowercase() in taken) problems += "$name would overwrite a file that is not being updated"
        }
        changes
            .groupBy { it.release.fileName.lowercase() }
            .filterValues { it.size > 1 }
            .forEach { problems += "Several selected mods use the file name ${it.value.first().release.fileName}" }
    }

    private fun installable(release: ModRelease): Boolean =
        safeFileName(release.fileName) &&
            release.sha512?.let(::validHash) == true &&
            release.url?.startsWith(DOWNLOAD_PREFIX) == true

    private fun store(
        actor: String,
        scan: String,
        view: ModUpdateView,
        changes: List<Change>
    ): UpdatePlan {
        val serverId = view.serverId
        val server = inventory.server(serverId)
        val snapshot = inventory.committedSnapshot(scan)
        val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
        val plan =
            UpdatePlan(
                id = UUID.randomUUID().toString(),
                serverId = serverId,
                scanId = snapshot.id,
                digest = snapshot.digest,
                generation = server.generation,
                minecraftVersion = view.minecraftVersion,
                loader = view.loader,
                operations =
                    changes.map {
                        UpdateOperation(
                            fileName = it.release.fileName,
                            sha512 = requireNotNull(it.release.sha512),
                            size = it.release.size,
                            url = requireNotNull(it.release.url),
                            projectId = it.project,
                            versionId = it.release.versionId,
                            replaces = it.replaces?.fileName,
                            replacesSha512 = it.replaces?.sha512
                        )
                    },
                createdAt = now.toString(),
                expiresAt = now.plus(PLAN_LIFETIME).toString(),
                loaderVersion = view.loaderVersion
            )
        plans.savePlan(actor, plan)
        return plan
    }
}
