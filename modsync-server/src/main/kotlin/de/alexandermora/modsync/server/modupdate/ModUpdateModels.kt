package de.alexandermora.modsync.server.modupdate

import de.alexandermora.modsync.domain.ModRelease
import de.alexandermora.modsync.domain.UpdateStatus
import kotlinx.serialization.Serializable

/**
 * What the last check established about one installed file.
 *
 * @property fileName Installed file name.
 * @property sha512 Installed file hash.
 * @property name Declared mod id, or the file name when the JAR declares none.
 * @property status Outcome for this file.
 * @property provider `MODRINTH` or `CURSEFORGE` once the file is identified.
 * @property projectId Provider-qualified project id.
 * @property installedVersion Version the JAR declares.
 * @property installedVersionId Provider version id of the installed file.
 * @property stable Newest stable update.
 * @property prerelease Newest alpha or beta that is newer than [stable].
 * @property warnings Things the administrator should read before selecting the update.
 */
@Serializable
data class ModUpdateEntry(
    val fileName: String,
    val sha512: String,
    val name: String,
    val status: UpdateStatus,
    val provider: String? = null,
    val projectId: String? = null,
    val installedVersion: String? = null,
    val installedVersionId: String? = null,
    val stable: ModRelease? = null,
    val prerelease: ModRelease? = null,
    val warnings: List<String> = emptyList()
)

/**
 * The update state of one server as last checked; reading it never contacts a provider.
 *
 * @property serverId Server UUID.
 * @property minecraftVersion Minecraft version of the server.
 * @property loader Mod loader of the server.
 * @property loaderVersion Loader version, when the server pins one.
 * @property checking True while a check is queued or running.
 * @property checkedAt ISO-8601 time of the last finished check, or null before the first.
 * @property stale True when the inventory changed since that check.
 * @property failed True when the latest requested check could not finish; [entries] are then from an earlier one.
 * @property entries Results per installed file.
 */
@Serializable
data class ModUpdateView(
    val serverId: String,
    val minecraftVersion: String,
    val loader: String,
    val loaderVersion: String?,
    val checking: Boolean,
    val checkedAt: String?,
    val stale: Boolean,
    val failed: Boolean,
    val entries: List<ModUpdateEntry>
)

/**
 * Asks for a new check.
 *
 * @property force Ignore cached provider answers.
 */
@Serializable
data class ModUpdateCheckRequest(
    val force: Boolean = false
)

/**
 * Allows or forbids updates of a server.
 *
 * @property enabled New setting.
 */
@Serializable
data class ModUpdateEnableRequest(
    val enabled: Boolean
)

/**
 * Approves a previewed plan.
 *
 * @property planId Plan from the preview.
 * @property idempotencyKey Chosen by the caller; repeating it returns the same job.
 */
@Serializable
data class ModUpdateJobRequest(
    val planId: String,
    val idempotencyKey: String
)

/**
 * Asks to undo an update.
 *
 * @property idempotencyKey Chosen by the caller; repeating it returns the same job.
 */
@Serializable
data class ModUpdateRollbackRequest(
    val idempotencyKey: String
)

/**
 * A job that was created.
 *
 * @property jobId Job UUID.
 */
@Serializable
data class ModUpdateJobCreated(
    val jobId: String
)
