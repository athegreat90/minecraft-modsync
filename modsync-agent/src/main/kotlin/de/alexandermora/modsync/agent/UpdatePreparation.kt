package de.alexandermora.modsync.agent

import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.ModVersion
import de.alexandermora.modsync.domain.VersionRange
import de.alexandermora.modsync.domain.inventoryDigest
import de.alexandermora.modsync.domain.safeFileName
import de.alexandermora.modsync.protocol.UpdateOperation
import de.alexandermora.modsync.protocol.UpdatePlan
import de.alexandermora.modsync.scanner.FileChange
import de.alexandermora.modsync.scanner.Scanner
import de.alexandermora.modsync.scanner.duplicateMods
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

private const val SPARE_BYTES = 64L * 1024 * 1024

/** The agent will not apply an update; the message is safe to show to an administrator. */
class UpdateRefused(
    message: String
) : IllegalStateException(message)

/** Stops the update with an explanation unless the condition holds. */
fun refuseUnless(
    condition: Boolean,
    message: String
) {
    if (!condition) throw UpdateRefused(message)
}

/**
 * Turns the approved operations into file changes, removals first.
 *
 * @param operations Operations of the plan.
 * @return One change per touched file name.
 */
fun fileChanges(operations: List<UpdateOperation>): List<FileChange> {
    val changes =
        operations.flatMap { op ->
            val replaced = op.replaces
            when (replaced) {
                null -> listOf(FileChange(op.fileName, null, op.sha512))
                op.fileName -> listOf(FileChange(op.fileName, op.replacesSha512, op.sha512))
                else -> listOf(FileChange(replaced, op.replacesSha512, null), FileChange(op.fileName, null, op.sha512))
            }
        }
    refuseUnless(changes.all { safeFileName(it.fileName) }, "The plan contains an unsafe file name")
    refuseUnless(changes.map { it.fileName.lowercase() }.toSet().size == changes.size, "The plan touches one file twice")
    return changes.sortedBy { it.after != null }
}

/**
 * Checks that the mods directory is still the one the plan was approved for, with room for the new files.
 *
 * @param plan Approved plan.
 * @param changes Its file changes.
 * @param mods Mods directory.
 * @param state Directory that receives the backups.
 * @return Current inventory.
 */
fun checkDirectory(
    plan: UpdatePlan,
    changes: List<FileChange>,
    mods: Path,
    state: Path
): List<ModEntry> {
    val current = Scanner().scan(mods)
    refuseUnless(inventoryDigest(current) == plan.digest, "The mods changed since the preview")
    changes.filter { it.before == null }.forEach {
        refuseUnless(!Files.exists(mods.resolve(it.fileName), NOFOLLOW_LINKS), "A file named ${it.fileName} already exists")
    }
    val replaced = changes.mapNotNull { change -> current.find { it.fileName == change.fileName }?.size }.sum()
    val downloaded = plan.operations.sumOf { it.size }
    refuseUnless(Files.getFileStore(mods).usableSpace > downloaded + SPARE_BYTES, "Not enough free space for the downloads")
    refuseUnless(Files.getFileStore(state).usableSpace > replaced + SPARE_BYTES, "Not enough free space for the backups")
    return current
}

/**
 * Checks what only the downloaded JARs can tell: no mod ends up installed twice, and none declares that it does not
 * run on this Minecraft or loader version.
 *
 * @param plan Approved plan.
 * @param changes Its file changes.
 * @param current Inventory before the update.
 * @param staging Directory holding the downloads.
 */
fun checkDownloads(
    plan: UpdatePlan,
    changes: List<FileChange>,
    current: List<ModEntry>,
    staging: Path
) {
    val incoming = Scanner().scan(staging)
    val touched = changes.map { it.fileName }.toSet()
    val duplicates = duplicateMods(current.filter { it.fileName !in touched } + incoming) - duplicateMods(current).toSet()
    refuseUnless(duplicates.isEmpty(), "The update would install a mod twice: ${duplicates.joinToString("; ")}")
    incoming.forEach { entry ->
        val fits = entry.mods.all { allows(it.minecraftRange, plan.minecraftVersion) && allows(it.loaderRange, plan.loaderVersion) }
        refuseUnless(fits, "${entry.fileName} does not support this Minecraft or loader version")
    }
}

/** False only when the range definitely excludes the version; unknown formats rely on the provider's compatibility data. */
private fun allows(
    range: String?,
    version: String?
): Boolean {
    val parsed = ModVersion.parse(version) ?: return true
    return VersionRange.parse(range)?.contains(parsed) != false
}
