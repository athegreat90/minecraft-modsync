package de.alexandermora.modsync.server.ui.api

import de.alexandermora.modsync.domain.Classification
import kotlinx.serialization.Serializable

/** How the next revision treats a file compared with the latest one. */
@Serializable
enum class ManualChange { ADDED, CHANGED, UNCHANGED }

/**
 * One file in a manual publication preview.
 *
 * @property fileName Name the manifest will publish; the scanned name while the publication is blocked.
 * @property sha512 Full artifact hash.
 * @property classification Approved classification, or null when nobody approved the file.
 * @property source `MODRINTH` or `CURSEFORGE` when that provider identified the file, `MANUAL` when no provider knows it, or
 *   null when that could not be established.
 * @property change Difference from the latest manifest.
 */
@Serializable
data class ManualFile(
    val fileName: String,
    val sha512: String,
    val classification: Classification?,
    val source: String?,
    val change: ManualChange
)

/**
 * A file of the latest manifest that the next revision no longer lists.
 *
 * @property fileName Published file name.
 * @property sha512 Full artifact hash.
 * @property classification Published classification.
 */
@Serializable
data class ManualRemoval(
    val fileName: String,
    val sha512: String,
    val classification: Classification
)

/**
 * Why a manifest cannot be published.
 *
 * @property fileName Scanned file concerned, or null when the manifest as a whole was refused.
 * @property reason Text safe to show to an administrator.
 */
@Serializable
data class ManualBlocker(
    val fileName: String?,
    val reason: String
)

/**
 * What publishing the accepted inventory by hand would do; nothing is stored for it.
 *
 * @property previewId Identifies everything the publication depends on except the clock, or null when there is nothing to confirm.
 * @property serverId Target server UUID.
 * @property serverName Target server name.
 * @property minecraftVersion Minecraft version of the server.
 * @property loader Mod loader of the server.
 * @property loaderVersion Loader version, if known.
 * @property scanId Accepted snapshot the preview was built from.
 * @property currentRevision Latest published revision, or null when nothing was published yet.
 * @property revision Revision a confirmation would publish.
 * @property unchanged Whether the latest manifest already says the same.
 * @property blockers Why nothing can be published; empty when the manifest is valid.
 * @property files Every file of the manifest a confirmation would publish, or every scanned file while blocked, in scan order.
 * @property removed Files only the latest manifest lists.
 */
@Serializable
data class ManualPreview(
    val previewId: String?,
    val serverId: String,
    val serverName: String,
    val minecraftVersion: String,
    val loader: String,
    val loaderVersion: String?,
    val scanId: String,
    val currentRevision: Long?,
    val revision: Long,
    val unchanged: Boolean,
    val blockers: List<ManualBlocker>,
    val files: List<ManualFile>,
    val removed: List<ManualRemoval>
)

/**
 * Request body that confirms a preview.
 *
 * @property previewId Identity of the confirmed [ManualPreview].
 */
@Serializable
data class ManualPublishRequest(
    val previewId: String
)

/**
 * Result of a manual publication.
 *
 * @property revision The new immutable revision.
 */
@Serializable
data class ManualPublished(
    val revision: Long
)
