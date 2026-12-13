package de.alexandermora.modsync.client

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.ClientActivity
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.OperationKind
import de.alexandermora.modsync.domain.SyncPlan
import de.alexandermora.modsync.domain.SyncPolicy
import de.alexandermora.modsync.domain.safeFileName
import de.alexandermora.modsync.domain.validHash
import de.alexandermora.modsync.protocol.ClientInventoryReport
import de.alexandermora.modsync.protocol.ClientModEntry
import de.alexandermora.modsync.protocol.SyncReport
import de.alexandermora.modsync.protocol.failureReason
import de.alexandermora.modsync.resolver.Resolver
import de.alexandermora.modsync.scanner.Scanner
import de.alexandermora.modsync.scanner.directoryFingerprint
import de.alexandermora.modsync.scanner.duplicateMods
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Clock
import java.time.Duration

private val logger = KotlinLogging.logger {}
private val MUTATING = setOf(OperationKind.INSTALL, OperationKind.UPDATE, OperationKind.REMOVE_MANAGED, OperationKind.QUARANTINE_DUPLICATE)
private val FULL_CHECK_INTERVAL: Duration = Duration.ofHours(24)
private const val MAX_REPORTED_MODS = 2000

/** Result of one automatic synchronization pass. */
sealed interface AutoOutcome {
    /** Synchronization is disabled for the instance. */
    data object Disabled : AutoOutcome

    /** Nothing to do; the published revision is already applied. */
    data class UpToDate(val revision: Long) : AutoOutcome

    /** Changes exist but the consented policy or a conflict forbids applying them automatically. */
    data class Pending(val reason: String) : AutoOutcome

    /** Changes are approved but Minecraft is running; installation is deferred until the game exits. */
    data object DeferredGameRunning : AutoOutcome

    /** The manifest revision was installed and verified. */
    data class Applied(val revision: Long) : AutoOutcome

    /** The pass failed; local files were rolled back or untouched. */
    data class Failed(val reason: String) : AutoOutcome
}

/** Detects whether Minecraft is using an instance directory. */
fun interface GameRunningCheck {
    /**
     * Checks for a running game.
     *
     * @return True when a game process appears to use the instance.
     */
    fun isRunning(): Boolean
}

/**
 * Process-based [GameRunningCheck]: a Java process whose command line references the instance directory.
 *
 * Launchers that do not pass the game directory on the command line cannot be detected; the check
 * never inspects or signals the process.
 *
 * @property instanceDir Real path of the instance directory.
 */
class ProcessGameCheck(private val instanceDir: String) : GameRunningCheck {
    /**
     * Scans visible processes for one running Java against the instance directory.
     *
     * @return True when such a process exists.
     */
    override fun isRunning(): Boolean =
        ProcessHandle.allProcesses().anyMatch { process ->
            val command = process.info().commandLine().orElse("")
            command.contains(instanceDir) && command.contains("java", ignoreCase = true)
        }
}

/** Server operations needed by automatic synchronization, abstracted from HTTP for the runner. */
interface AutoSyncGateway {
    /**
     * Reads the latest published manifest revision without downloading the manifest.
     *
     * @param serverId Server UUID.
     * @return Published revision, or null when nothing is published.
     */
    fun publishedRevision(serverId: String): Long?

    /**
     * Downloads the latest published manifest.
     *
     * @param serverId Server UUID.
     * @return The manifest.
     */
    fun manifest(serverId: String): Manifest

    /**
     * Uploads an inventory report.
     *
     * @param report Report to upload.
     */
    fun reportInventory(report: ClientInventoryReport)

    /**
     * Uploads the outcome of an installation.
     *
     * @param report Outcome report.
     */
    fun reportSync(report: SyncReport)

    /**
     * Loads the client-only artifacts of one of the user's personal profiles.
     *
     * @param profileId Personal profile UUID.
     * @return The profile's artifacts, as currently authorized by the server.
     */
    fun personalArtifacts(profileId: String): List<Artifact>
}

/**
 * Decides whether a plan may be applied without further approval under a consented policy.
 *
 * Plans containing conflicts or manual actions are never allowed. Each policy permits a
 * strictly larger set of file-changing operations than the previous one.
 *
 * @param plan Deterministic plan.
 * @param policy Policy the user consented to.
 * @return True when every file-changing operation is covered by the policy.
 */
fun policyAllows(plan: SyncPlan, policy: SyncPolicy): Boolean {
    if (plan.blocked) return false
    val allowed = allowedKinds(policy)
    return plan.operations.filter { it.kind in MUTATING }.all { it.kind in allowed }
}

/**
 * Operations a policy lets an automatic pass carry out.
 *
 * A planned removal of an unmanaged duplicate exists only for a file the user approved by name, so it needs no wider policy.
 *
 * @param policy Consented policy.
 * @return The mutating operation kinds the policy allows.
 */
private fun allowedKinds(policy: SyncPolicy): Set<OperationKind> =
    when (policy) {
        SyncPolicy.MANUAL -> emptySet()
        SyncPolicy.AUTO_APPROVED_INSTALL -> setOf(OperationKind.INSTALL, OperationKind.QUARANTINE_DUPLICATE)
        SyncPolicy.AUTO_APPROVED_UPDATE -> setOf(OperationKind.INSTALL, OperationKind.UPDATE, OperationKind.QUARANTINE_DUPLICATE)
        SyncPolicy.AUTO_ALL_MANAGED -> MUTATING
    }

/**
 * Runs one safe automatic synchronization pass for a registered instance.
 *
 * The runner reuses [Installer] for planning-compatible application, journaling, backups and rollback.
 * It never installs while the game runs, never exceeds the consented policy, and uploads a fresh inventory
 * after every pass that inspected local files.
 *
 * @property installer Installer bound to the instance.
 * @property instanceName Registered instance name.
 * @property settings Persisted automatic-sync settings of the instance.
 * @property gateway Server access.
 * @property gameRunning Running-game detection.
 * @property clock Time source.
 * @property apply Applies an approved plan; defaults to [Installer.apply].
 */
class AutoSyncRunner(
    private val installer: Installer,
    private val instanceName: String,
    private val settings: AutoSettings,
    private val gateway: AutoSyncGateway,
    private val gameRunning: GameRunningCheck,
    private val clock: Clock = Clock.systemUTC(),
    private val apply: (SyncPlan) -> Unit = installer::apply
) {
    /**
     * Executes one pass.
     *
     * Order: policy gate, cheap revision check, manifest retrieval, target validation, deterministic plan,
     * policy check, running-game check, application with verification, inventory upload.
     *
     * @return The outcome together with the updated settings to persist.
     */
    @Suppress("TooGenericExceptionCaught") // a pass boundary must turn any failure into a reported outcome
    fun runOnce(): Pair<AutoOutcome, AutoSettings> {
        if (settings.policy == SyncPolicy.MANUAL) return AutoOutcome.Disabled to settings
        val now = clock.instant().epochSecond
        val published =
            gateway.publishedRevision(settings.serverId)
                ?: return AutoOutcome.Failed("No manifest published") to settings
        if (canSkipFullPass(published, now)) return checkIn(published, now)
        return runCatching { synchronize(gateway.manifest(settings.serverId), now) }
            .getOrElse {
                logger.warn(it) { "Automatic pass for $instanceName failed against published revision $published" }
                AutoOutcome.Failed(failureReason(it)) to settings.copy(lastOutcome = FAILED, lastReason = failureReason(it))
            }
    }

    /**
     * Ends a pass that changed nothing by telling the server the client is alive, without planning or installing.
     *
     * The server calls a client online only while its last inventory report is recent, so a pass that reported
     * nothing made an idle client look offline. The last revision, the full-check time and the folder fingerprint
     * stay as they were, so the 24 hour full check still happens on schedule.
     *
     * shortcut: the report rescans the mods folder, like a full pass; add a server check-in call when folders grow large.
     *
     * @param published Published revision, already applied.
     * @param now Current epoch seconds.
     * @return Up to date, with the report outcome recorded in the settings.
     */
    private fun checkIn(published: Long, now: Long): Pair<AutoOutcome, AutoSettings> {
        val sequence = maxOf(settings.lastSequence + 1, clock.millis())
        val age = Duration.ofSeconds(now - settings.lastFullCheckEpoch).toMinutes()
        logger.info { "Pass for $instanceName skipped: revision $published is applied, the last full check was $age min ago and the mods folder is unchanged; sending a check-in" }
        val result = upload { inventoryReport(gateway.manifest(settings.serverId), ClientActivity.IDLE, sequence, settings.lastRevision, null) }
        return AutoOutcome.UpToDate(published) to settings.copy(lastSequence = sequence, lastReportAt = now, lastReportResult = result)
    }

    /**
     * Builds and uploads an inventory report, never failing the pass: the outcome is returned for `auto status`.
     *
     * @param build Builds the report; it scans local files, so it runs inside the same guard as the upload.
     * @return `OK`, or `FAILED: <cause>` after logging the failure.
     */
    @Suppress("TooGenericExceptionCaught") // a report is best effort; any failure must be recorded, not thrown
    private fun upload(build: () -> ClientInventoryReport): String =
        try {
            gateway.reportInventory(build())
            "OK"
        } catch (e: Exception) {
            logger.warn(e) { "Inventory report of $instanceName failed" }
            "FAILED: ${failureReason(e)}"
        }

    /**
     * Decides whether the last successful pass still proves the instance is up to date.
     *
     * Requires the same published revision, a recent full check and a mods folder whose names, sizes and times
     * match the fingerprint of that pass, so a mod added or changed since then forces a full pass.
     *
     * @param published Currently published revision.
     * @param now Current epoch seconds.
     * @return True when the full pass can be skipped.
     */
    private fun canSkipFullPass(published: Long, now: Long): Boolean {
        val recent = published == settings.lastRevision && settings.lastOutcome == SUCCESS && now - settings.lastFullCheckEpoch < FULL_CHECK_INTERVAL.seconds
        return recent && settings.modsFingerprint != null && settings.modsFingerprint == directoryFingerprint(installer.mods)
    }

    /**
     * Plans and, when permitted, applies the manifest.
     *
     * @param manifest Retrieved manifest.
     * @param now Current epoch seconds.
     * @return Outcome and updated settings.
     */
    private fun synchronize(manifest: Manifest, now: Long): Pair<AutoOutcome, AutoSettings> {
        installer.validateTarget(manifest)
        val personal = settings.profileId?.let(gateway::personalArtifacts).orEmpty()
        val (plan, duplicates) =
            installer.locked {
                val local = Scanner().scan(installer.mods)
                Resolver().plan(manifest, personal, local, installer.state().hashes, false, settings.approvedRemovals, settings.autoRemoveOlderDuplicates) to duplicateMods(local)
            }
        val changes = plan.operations.any { it.kind in MUTATING }
        if (!changes && !plan.blocked) {
            // Never report UpToDate while two files still provide the same mod, even when the manifest cannot link them.
            if (duplicates.isNotEmpty()) return finish(AutoOutcome.Pending("Duplicate mods installed: ${duplicates.first()}"), manifest, ClientActivity.SYNC_PENDING, now)
            return finish(AutoOutcome.UpToDate(manifest.revision), manifest, ClientActivity.IDLE, now, applied = manifest.revision)
        }
        if (!policyAllows(plan, settings.policy) || removesNonServerFile(plan)) {
            return finish(AutoOutcome.Pending(pendingReason(plan)), manifest, ClientActivity.SYNC_PENDING, now)
        }
        if (gameRunning.isRunning()) {
            return finish(AutoOutcome.DeferredGameRunning, manifest, ClientActivity.PENDING_GAME_EXIT, now)
        }
        return runCatching {
            apply(plan)
            runCatching { gateway.reportSync(SyncReport(manifest.serverId, manifest.revision, "SUCCESS")) }
            finish(AutoOutcome.Applied(manifest.revision), manifest, ClientActivity.IDLE, now, applied = manifest.revision)
        }.getOrElse { error ->
            // A refused duplicate is the user's to resolve and changed nothing, so it is pending, not a failed sync.
            if (error is DuplicateModsException) return finish(AutoOutcome.Pending(error.message.orEmpty()), manifest, ClientActivity.SYNC_PENDING, now)
            runCatching { gateway.reportSync(SyncReport(manifest.serverId, manifest.revision, "FAILED")) }
            finish(AutoOutcome.Failed(failureReason(error)), manifest, ClientActivity.SYNC_FAILED, now)
        }
    }

    /**
     * Explains why a plan is not applied automatically, naming the first files that need the user.
     *
     * @param plan Candidate plan.
     * @return Reason with up to three blocking operations, or the generic policy reason.
     */
    private fun pendingReason(plan: SyncPlan): String {
        val blocking = plan.operations.filter { it.kind == OperationKind.CONFLICT || it.kind == OperationKind.MANUAL_ACTION_REQUIRED }
        val allowed = allowedKinds(settings.policy)
        val refused = plan.operations.filter { it.kind in MUTATING && it.kind !in allowed }
        if (blocking.isEmpty() && refused.isEmpty()) return "Plan exceeds the approved policy or needs manual action"
        val parts = mutableListOf<String>()
        if (blocking.isNotEmpty()) parts += "Needs your action: " + blocking.take(MAX_REASONS).joinToString("; ") { "${it.fileName}: ${it.reason}" }
        blocking.firstOrNull { it.kind == OperationKind.MANUAL_ACTION_REQUIRED && "removing it needs your approval" in it.reason }?.let {
            val approve = "modsync auto approve-removal --instance $instanceName"
            parts += "approve its removal with: $approve ${it.fileName} (or for every older duplicate: $approve --always)"
        }
        if (refused.isNotEmpty()) {
            val list = refused.take(MAX_REASONS).joinToString(", ") { "${it.kind} ${it.fileName}" }
            val needed = if (refused.any { it.kind != OperationKind.UPDATE }) SyncPolicy.AUTO_ALL_MANAGED else SyncPolicy.AUTO_APPROVED_UPDATE
            parts += "Not allowed by policy ${settings.policy}: $list; widen it with: modsync auto enable --instance $instanceName --server ${settings.serverId} --policy $needed"
        }
        return parts.joinToString(". ")
    }

    /**
     * Detects removals of managed files that the previously applied server manifest never listed.
     *
     * Such files come from personal profiles, which automatic mode does not resolve, so removing them
     * automatically could destroy personal mods.
     *
     * @param plan Candidate plan.
     * @return True when the plan would remove a file not owned by the previous server manifest.
     */
    private fun removesNonServerFile(plan: SyncPlan): Boolean {
        val serverFiles =
            installer
                .state()
                .manifest
                ?.artifacts
                ?.map { it.fileName }
                .orEmpty()
                .toSet()
        return plan.operations.any { it.kind == OperationKind.REMOVE_MANAGED && it.fileName !in serverFiles }
    }

    /**
     * Uploads a fresh inventory (best effort) and computes the settings to persist.
     *
     * @param outcome Outcome of the pass.
     * @param manifest Manifest the pass worked against.
     * @param activity Activity to report.
     * @param now Current epoch seconds.
     * @param applied Revision now applied, or null when unchanged.
     * @return Outcome and updated settings.
     */
    private fun finish(outcome: AutoOutcome, manifest: Manifest, activity: ClientActivity, now: Long, applied: Long? = null): Pair<AutoOutcome, AutoSettings> {
        val sequence = maxOf(settings.lastSequence + 1, clock.millis())
        logger.info { "Automatic pass for $instanceName against manifest r${manifest.revision}: $outcome (activity $activity)" }
        val success = outcome is AutoOutcome.UpToDate || outcome is AutoOutcome.Applied
        val updated =
            settings.copy(
                lastSequence = sequence,
                lastRevision = if (success) manifest.revision else settings.lastRevision,
                lastFullCheckEpoch = if (success) now else settings.lastFullCheckEpoch,
                lastOutcome = if (success) SUCCESS else outcome.javaClass.simpleName.uppercase(),
                modsFingerprint = if (success) directoryFingerprint(installer.mods) else settings.modsFingerprint,
                lastReason =
                    when (outcome) {
                        is AutoOutcome.Pending -> outcome.reason
                        is AutoOutcome.Failed -> outcome.reason
                        else -> null
                    }
            )
        val result = upload { inventoryReport(manifest, activity, sequence, applied ?: installer.state().manifest?.revision, updated.lastReason) }
        return outcome to updated.copy(lastReportAt = now, lastReportResult = result)
    }

    /**
     * Builds the inventory report from the current files.
     *
     * Only file names, hashes and recognized identifiers leave the machine; managed ownership
     * requires that the file still carries the hash recorded at installation.
     *
     * @param manifest Manifest used to recognize project and version identifiers by hash.
     * @param activity Activity to report.
     * @param sequence Report sequence.
     * @param applied Applied manifest revision, if any.
     * @param detail Why the pass is pending or failed, or null; the server shows it next to the status.
     * @return Report ready for upload.
     */
    private fun inventoryReport(manifest: Manifest, activity: ClientActivity, sequence: Long, applied: Long?, detail: String?): ClientInventoryReport {
        val target = installer.target()
        val managed = installer.state().hashes
        val known = manifest.artifacts.associateBy { it.sha512 }
        val mods =
            Scanner()
                .scan(installer.mods)
                .filter { validHash(it.sha512) && safeFileName(it.fileName) }
                .distinctBy { it.sha512 }
                .take(MAX_REPORTED_MODS)
                .map { ClientModEntry(it.sha512, it.fileName, known[it.sha512]?.projectId, known[it.sha512]?.versionId, managed[it.fileName] == it.sha512) }
        return ClientInventoryReport(
            instanceId = settings.instanceId,
            instanceName = instanceName,
            serverId = settings.serverId,
            minecraftVersion = target.minecraftVersion,
            loader = target.loader,
            loaderVersion = target.loaderVersion,
            sequence = sequence,
            appliedRevision = applied,
            syncPolicy = settings.policy,
            profileId = settings.profileId,
            activity = activity,
            mods = mods,
            detail = detail
        )
    }

    private companion object {
        const val SUCCESS = "SUCCESS"
        const val FAILED = "FAILED"
        const val MAX_REASONS = 3
    }
}
