package de.alexandermora.modsync.agent

import de.alexandermora.modsync.domain.inventoryDigest
import de.alexandermora.modsync.domain.uuid
import de.alexandermora.modsync.protocol.UpdateClaim
import de.alexandermora.modsync.protocol.UpdateJobKind
import de.alexandermora.modsync.protocol.UpdateJobState
import de.alexandermora.modsync.protocol.UpdateJobState.APPLYING
import de.alexandermora.modsync.protocol.UpdateJobState.COMPLETED
import de.alexandermora.modsync.protocol.UpdateJobState.FAILED
import de.alexandermora.modsync.protocol.UpdateJobState.MANUAL_INTERVENTION_REQUIRED
import de.alexandermora.modsync.protocol.UpdateJobState.PREPARING
import de.alexandermora.modsync.protocol.UpdateJobState.RECONCILING
import de.alexandermora.modsync.protocol.UpdateJobState.ROLLED_BACK
import de.alexandermora.modsync.protocol.UpdateJobState.ROLLING_BACK
import de.alexandermora.modsync.protocol.UpdateJobState.WAITING_FOR_SERVER_STOP
import de.alexandermora.modsync.protocol.UpdateReport
import de.alexandermora.modsync.protocol.secureWrite
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.scanner.ExpectedDownload
import de.alexandermora.modsync.scanner.FileChange
import de.alexandermora.modsync.scanner.ModDirectoryTransaction
import de.alexandermora.modsync.scanner.Scanner
import de.alexandermora.modsync.scanner.downloadMod
import de.alexandermora.modsync.scanner.fileHash
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.Duration

private const val KEPT_BACKUPS = 3

/** States in which files may already differ from what they were before the job. */
private val STARTED = setOf(APPLYING, RECONCILING, ROLLING_BACK)

/**
 * Local directories of a server the agent may update.
 *
 * @property mods Mods directory.
 * @property world World directory, used to detect whether the server is running.
 */
data class UpdateTarget(
    val mods: Path,
    val world: Path
)

/** One file change as stored in the journal, see [FileChange]. */
@Serializable
data class JournaledChange(
    val fileName: String,
    val before: String? = null,
    val after: String? = null
)

/**
 * Record of a job's file changes, written before the first one so that an interrupted job can be undone.
 *
 * @property serverId Server the job belongs to.
 * @property changes Planned changes.
 * @property applied True once every change was made and verified.
 */
@Serializable
data class UpdateJournal(
    val serverId: String,
    val changes: List<JournaledChange>,
    val applied: Boolean = false
)

/**
 * Applies or undoes one claimed update job.
 *
 * The order is what makes it safe: nothing in the mods directory changes before every download is verified, the
 * originals are copied, the journal is written and the server has accepted `APPLYING`; and the Minecraft server is kept
 * stopped for the whole time. Calling [run] again with the same job after a crash finishes it or restores the originals.
 *
 * @property journals Directory in the agent state holding one folder of journal and backups per job.
 * @property send Reports progress; throws when the server refuses, which stops the job.
 * @property rescan Uploads a new inventory of a server and returns its scan id, or null when nothing was uploaded.
 * @property newHttp Creates the client used for a download; it must not follow redirects.
 */
@Suppress("TooGenericExceptionCaught") // Whatever fails, the originals must be restored and the server told.
class UpdateExecutor(
    private val journals: Path,
    private val send: (jobId: String, report: UpdateReport) -> Unit,
    private val rescan: (serverId: String) -> String?,
    private val newHttp: () -> HttpClient = {
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()
    }
) {
    /**
     * Does as much of the job as is currently possible.
     *
     * @param claim Job handed out by the server.
     * @param target Directories of its server, or null when this agent is not configured to update it.
     */
    fun run(
        claim: UpdateClaim,
        target: UpdateTarget?
    ) {
        val started = claim.state in STARTED
        if (target == null) {
            report(claim, if (started) MANUAL_INTERVENTION_REQUIRED else FAILED, "This agent is not configured to update this server")
        } else if (claim.state == RECONCILING) {
            // The files are final; only the new inventory is missing.
            finish(claim)
        } else {
            val waiting = if (started) claim.state else WAITING_FOR_SERVER_STOP
            try {
                val ran = whileServerStopped(target.world) { perform(claim, target) }
                if (ran == null) report(claim, waiting, "Waiting for the Minecraft server to stop")
            } catch (e: ServerStateUnknown) {
                report(claim, waiting, e.message)
            }
        }
    }

    private fun perform(
        claim: UpdateClaim,
        target: UpdateTarget
    ) {
        when {
            claim.kind == UpdateJobKind.ROLLBACK -> rollBack(claim, target)
            claim.state in STARTED -> recover(claim, target)
            else -> update(claim, target)
        }
    }

    private fun update(
        claim: UpdateClaim,
        target: UpdateTarget
    ) {
        val work = folder(claim.jobId)
        val staging = target.mods.resolve(".modsync-staging").resolve(uuid(claim.jobId))
        val transaction = ModDirectoryTransaction(target.mods, staging, work.resolve("backup"))
        report(claim, PREPARING)
        val journal =
            try {
                prepare(claim, target, staging, work, transaction)
            } catch (e: Exception) {
                delete(staging)
                delete(work)
                report(claim, FAILED, explain(e))
                return
            }
        try {
            // The server must know files are about to change, or it could offer to cancel or to roll back past this job.
            report(claim, APPLYING)
            try {
                val changes = journal.changes.map { FileChange(it.fileName, it.before, it.after) }
                transaction.apply(changes)
                changes.forEach { change -> change.after?.let { require(fileHash(target.mods.resolve(change.fileName)) == it) } }
                save(work, journal.copy(applied = true))
            } catch (e: Exception) {
                restore(claim, transaction, journal, explain(e))
                return
            }
        } finally {
            delete(staging)
        }
        finish(claim)
    }

    /** Downloads, verifies and backs up everything; the mods directory is only read. */
    private fun prepare(
        claim: UpdateClaim,
        target: UpdateTarget,
        staging: Path,
        work: Path,
        transaction: ModDirectoryTransaction
    ): UpdateJournal {
        val plan = claim.plan
        val changes = fileChanges(plan.operations)
        delete(staging)
        delete(work)
        require(!Files.isSymbolicLink(staging.parent))
        Files.createDirectories(staging)
        Files.createDirectories(work.resolve("backup"))
        val current = checkDirectory(plan, changes, target.mods, work)
        plan.operations.forEachIndexed { index, op ->
            // Progress only: a lost report must not fail the job, and a cancelled job is still refused at APPLYING.
            runCatching { send(claim.jobId, UpdateReport(claim.fence, plan.generation, PREPARING, index, plan.operations.size, op.fileName)) }
            downloadMod(newHttp(), ExpectedDownload(op.url, op.size, op.sha512), staging.resolve(op.fileName))
        }
        checkDownloads(plan, changes, current, staging)
        refuseUnless(inventoryDigest(Scanner().scan(target.mods)) == plan.digest, "The mods changed during the download")
        transaction.backUp(changes)
        val journal = UpdateJournal(plan.serverId, changes.map { JournaledChange(it.fileName, it.before, it.after) })
        save(work, journal)
        return journal
    }

    /** Continues an update that was interrupted after the server accepted `APPLYING`. */
    private fun recover(
        claim: UpdateClaim,
        target: UpdateTarget
    ) {
        val work = folder(claim.jobId)
        val journal = journal(work)
        delete(target.mods.resolve(".modsync-staging").resolve(uuid(claim.jobId)))
        when {
            journal == null -> report(claim, MANUAL_INTERVENTION_REQUIRED, "The agent has no record of this update; check the mods folder")
            claim.state == APPLYING && journal.applied -> finish(claim)
            else -> restore(claim, ModDirectoryTransaction(target.mods, work, work.resolve("backup")), journal, "The update was interrupted")
        }
    }

    /** Puts the originals back after a failed or interrupted update. */
    private fun restore(
        claim: UpdateClaim,
        transaction: ModDirectoryTransaction,
        journal: UpdateJournal,
        reason: String
    ) {
        // The files are restored even when the server cannot be told; the next claim reports it.
        val told = runCatching { report(claim, ROLLING_BACK, reason) }
        try {
            transaction.restore(journal.changes.map { FileChange(it.fileName, it.before, it.after) })
        } catch (e: Exception) {
            report(claim, MANUAL_INTERVENTION_REQUIRED, "$reason. Restoring the original files also failed: ${explain(e)}")
            return
        }
        told.getOrThrow()
        report(claim, ROLLED_BACK, reason)
        rescan(journal.serverId)
    }

    /** Undoes an earlier update from its journal. Repeating it after a crash finishes the remaining files. */
    private fun rollBack(
        claim: UpdateClaim,
        target: UpdateTarget
    ) {
        val started = claim.state in STARTED
        val source = folder(requireNotNull(claim.sourceJobId))
        val journal = journal(source)?.takeIf { it.serverId == claim.plan.serverId }
        if (journal == null) {
            report(claim, if (started) MANUAL_INTERVENTION_REQUIRED else FAILED, "The backups of that update are not on this agent")
            return
        }
        val changes = journal.changes.map { FileChange(it.fileName, it.before, it.after) }
        if (!started) {
            report(claim, PREPARING)
            if (!changes.all { unchangedSince(target.mods.resolve(it.fileName), it.after) }) {
                report(claim, FAILED, "A file changed after that update, so it cannot be rolled back automatically")
                return
            }
            report(claim, APPLYING)
        }
        try {
            ModDirectoryTransaction(target.mods, source, source.resolve("backup")).restore(changes)
        } catch (e: Exception) {
            report(claim, MANUAL_INTERVENTION_REQUIRED, "Restoring the original files failed: ${explain(e)}")
            return
        }
        finish(claim)
    }

    private fun unchangedSince(
        file: Path,
        hash: String?
    ): Boolean = if (Files.exists(file, NOFOLLOW_LINKS)) !Files.isSymbolicLink(file) && fileHash(file) == hash else hash == null

    /** Uploads the resulting inventory, then completes the job. */
    private fun finish(claim: UpdateClaim) {
        report(claim, RECONCILING)
        val scanId = rescan(claim.plan.serverId)
        send(claim.jobId, UpdateReport(claim.fence, claim.plan.generation, COMPLETED, scanId = scanId))
        if (claim.kind == UpdateJobKind.UPDATE) prune(claim.plan.serverId)
    }

    /**
     * Keeps the backups of the newest applied updates of a server and deletes older ones, along with what failed
     * attempts left behind. Only called once a job is complete, so no other job of the server is unfinished.
     */
    private fun prune(serverId: String) {
        val folders = Files.list(journals).use { it.toList() }
        val (applied, abandoned) =
            folders
                .mapNotNull { folder -> journal(folder)?.takeIf { it.serverId == serverId }?.let { folder to it.applied } }
                .partition { it.second }
        val old = applied.map { it.first }.sortedByDescending { Files.getLastModifiedTime(it.resolve("journal.json")) }.drop(KEPT_BACKUPS)
        (old + abandoned.map { it.first }).forEach(::delete)
    }

    private fun report(
        claim: UpdateClaim,
        state: UpdateJobState,
        detail: String? = null
    ) = send(claim.jobId, UpdateReport(claim.fence, claim.plan.generation, state, detail = detail))

    private fun folder(jobId: String): Path = journals.resolve(uuid(jobId))

    private fun journal(folder: Path): UpdateJournal? {
        val file = folder.resolve("journal.json")
        return if (Files.isRegularFile(file, NOFOLLOW_LINKS)) wire.decodeFromString<UpdateJournal>(Files.readString(file)) else null
    }

    private fun save(
        folder: Path,
        journal: UpdateJournal
    ) = secureWrite(folder.resolve("journal.json"), wire.encodeToString(journal))
}

/** Text for the administrator; other messages may contain local paths, so only the kind of failure is passed on. */
private fun explain(e: Exception): String = if (e is UpdateRefused) e.message.orEmpty() else "The agent could not complete the update (${e.javaClass.simpleName})"

/** Deletes a directory the agent created, without following symbolic links. */
private fun delete(directory: Path) {
    if (!Files.exists(directory, NOFOLLOW_LINKS)) return
    Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
}
