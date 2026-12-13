package de.alexandermora.modsync.client

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.PersonalProfile
import de.alexandermora.modsync.domain.SyncPolicy
import de.alexandermora.modsync.domain.safeFileName
import de.alexandermora.modsync.domain.uuid
import de.alexandermora.modsync.protocol.Api
import de.alexandermora.modsync.protocol.ClientInventoryAck
import de.alexandermora.modsync.protocol.ClientInventoryReport
import de.alexandermora.modsync.protocol.ServerInfo
import de.alexandermora.modsync.protocol.SyncReport
import de.alexandermora.modsync.protocol.secureWrite
import de.alexandermora.modsync.protocol.wire
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.nio.file.Files
import java.nio.file.Path

private val logger = KotlinLogging.logger {}

/**
 * Per-instance automatic synchronization settings, created only after explicit user consent.
 *
 * @property instanceId Stable instance UUID; the central inventory never identifies an instance by path.
 * @property serverId Selected Minecraft server UUID.
 * @property policy Consented synchronization policy.
 * @property consentedAt ISO-8601 time of the consent.
 * @property lastRevision Last manifest revision known to be applied.
 * @property lastFullCheckEpoch Epoch seconds of the last full local verification.
 * @property lastSequence Last inventory sequence sent.
 * @property lastOutcome Short result name of the last pass.
 * @property profileId Personal profile UUID whose client-only mods are kept and installed, or null for none.
 * @property modsFingerprint Fingerprint of the mods folder after the last successful pass; a different folder forces a full pass.
 * @property lastReason Why the last pass stayed pending or failed, or null.
 * @property approvedRemovals File names of unmanaged older duplicates the user approved for removal to a recoverable backup.
 * @property autoRemoveOlderDuplicates Standing approval: every unmanaged older duplicate is moved to a recoverable backup without naming it.
 * @property lastReportAt Epoch seconds of the last attempt to report the inventory to the server, or null.
 * @property lastReportResult `OK`, or `FAILED: <cause>` when that attempt failed; null before the first attempt.
 */
@Serializable
data class AutoSettings(
    val instanceId: String,
    val serverId: String,
    val policy: SyncPolicy,
    val consentedAt: String,
    val lastRevision: Long? = null,
    val lastFullCheckEpoch: Long = 0,
    val lastSequence: Long = 0,
    val lastOutcome: String = "NONE",
    val profileId: String? = null,
    val modsFingerprint: String? = null,
    val lastReason: String? = null,
    val approvedRemovals: Set<String> = emptySet(),
    val autoRemoveOlderDuplicates: Boolean = false,
    val lastReportAt: Long? = null,
    val lastReportResult: String? = null
)

/** Persists [AutoSettings] per instance name in the client state directory. */
class AutoStore(stateDir: Path) {
    private val file = stateDir.resolve("auto.json")

    /**
     * Loads all settings.
     *
     * @return Settings keyed by instance name, empty when none exist.
     */
    fun load(): Map<String, AutoSettings> =
        if (Files.exists(file)) wire.decodeFromString(Files.readString(file)) else emptyMap()

    /**
     * Stores the settings of one instance atomically.
     *
     * @param name Instance name.
     * @param settings Settings to persist.
     */
    fun save(name: String, settings: AutoSettings) = secureWrite(file, wire.encodeToString(load() + (name to settings)))

    /**
     * Removes the settings of one instance.
     *
     * @param name Instance name.
     * @return True when settings existed.
     */
    fun remove(name: String): Boolean {
        val current = load()
        if (name !in current) return false
        secureWrite(file, wire.encodeToString(current - name))
        return true
    }

    /**
     * Records files whose removal the user approved, so that automatic passes may move them to a recoverable backup.
     *
     * @param name Instance name; automatic synchronization must be enabled for it.
     * @param files File names inside the mods folder.
     * @return The updated settings.
     */
    fun approveRemovals(name: String, files: Set<String>): AutoSettings {
        files.forEach { require(safeFileName(it)) { "Invalid file name for removal approval" } }
        val settings = enabled(name)
        return settings.copy(approvedRemovals = settings.approvedRemovals + files).also { save(name, it) }
    }

    /**
     * Approves in advance the removal of every unmanaged older duplicate of one instance.
     *
     * @param name Instance name; automatic synchronization must be enabled for it.
     * @return The updated settings.
     */
    fun approveAllOlderDuplicates(name: String): AutoSettings = enabled(name).copy(autoRemoveOlderDuplicates = true).also { save(name, it) }

    /**
     * Forgets every removal approval of one instance, named or standing.
     *
     * @param name Instance name; automatic synchronization must be enabled for it.
     * @return The updated settings.
     */
    fun clearApprovals(name: String): AutoSettings = enabled(name).copy(approvedRemovals = emptySet(), autoRemoveOlderDuplicates = false).also { save(name, it) }

    private fun enabled(name: String): AutoSettings = load()[name] ?: error("Automatic synchronization is not enabled for $name")
}

/**
 * HTTPS-backed [AutoSyncGateway].
 *
 * @property api Authenticated API client with control-plane identity already verified.
 */
class ApiGateway(private val api: Api) : AutoSyncGateway {
    /**
     * Reads the published revision from the server list, avoiding a manifest download.
     *
     * @param serverId Server UUID.
     * @return Published revision or null.
     */
    override fun publishedRevision(serverId: String): Long? =
        wire.decodeFromString<List<ServerInfo>>(api.request("/api/v1/servers")).firstOrNull { it.id == uuid(serverId) }?.publishedRevision

    /**
     * Downloads the latest manifest.
     *
     * @param serverId Server UUID.
     * @return Manifest.
     */
    override fun manifest(serverId: String): Manifest = wire.decodeFromString(api.request("/api/v1/servers/${uuid(serverId)}/manifest"))

    /**
     * Uploads an inventory report.
     *
     * @param report Report.
     */
    override fun reportInventory(report: ClientInventoryReport) {
        val ack = wire.decodeFromString<ClientInventoryAck>(api.request("/api/v1/client/inventory", "POST", wire.encodeToString(report)))
        // accepted=false means the server already holds a newer report from this instance, so this one changed nothing.
        logger.info { "Inventory report ${ack.sequence} for ${report.instanceName}: accepted=${ack.accepted}, server time ${ack.verifiedAt}" }
    }

    /**
     * Uploads an installation outcome.
     *
     * @param report Outcome.
     */
    override fun reportSync(report: SyncReport) {
        api.request("/api/v1/sync/reports", "POST", wire.encodeToString(report))
    }

    /**
     * Loads a personal profile's artifacts as currently authorized by the server.
     *
     * @param profileId Personal profile UUID.
     * @return The profile's artifacts.
     */
    override fun personalArtifacts(profileId: String): List<Artifact> =
        wire.decodeFromString<List<PersonalProfile>>(api.request("/api/v1/personal")).first { it.id == uuid(profileId) }.artifacts
}

/** Generates OS scheduler definitions that run `modsync auto run --once` periodically without a permanent service. */
object SchedulerTemplates {
    /**
     * Renders a systemd user service and timer pair.
     *
     * @param executable Absolute path of the modsync executable.
     * @param intervalMinutes Check interval in minutes.
     * @return Service and timer unit files separated by a marker line.
     */
    fun systemd(executable: String, intervalMinutes: Int): String {
        require(intervalMinutes in 5..1440 && executable.none { it == '\n' || it == '"' })
        return """
            # modsync-auto.service
            [Unit]
            Description=Minecraft ModSync automatic synchronization

            [Service]
            Type=oneshot
            ExecStart="$executable" auto run --once

            # modsync-auto.timer
            [Unit]
            Description=Run Minecraft ModSync periodically

            [Timer]
            OnBootSec=2min
            OnUnitActiveSec=${intervalMinutes}min
            RandomizedDelaySec=60

            [Install]
            WantedBy=timers.target
            """.trimIndent()
    }

    /**
     * Renders a Windows Task Scheduler registration command.
     *
     * @param executable Absolute path of the modsync executable.
     * @param intervalMinutes Check interval in minutes.
     * @return A PowerShell command creating a per-user task. The S4U logon type runs it non-interactively, so the
     * console executable never opens a visible window (plain `schtasks /TR` flashes one on every run).
     */
    fun windows(executable: String, intervalMinutes: Int): String {
        require(intervalMinutes in 5..1439 && executable.none { it == '\n' || it == '"' || it == '\'' })
        return "Register-ScheduledTask -TaskName 'ModSync Auto' -Force " +
            "-Action (New-ScheduledTaskAction -Execute '$executable' -Argument 'auto run --once') " +
            "-Trigger (New-ScheduledTaskTrigger -Once -At (Get-Date) -RepetitionInterval (New-TimeSpan -Minutes $intervalMinutes)) " +
            "-Principal (New-ScheduledTaskPrincipal -UserId \"\$env:USERDOMAIN\\\$env:USERNAME\" -LogonType S4U)"
    }
}

/** Size above which the pass log starts over, so an unattended scheduler cannot fill the disk. */
internal const val AUTO_LOG_LIMIT_BYTES = 256 * 1024

/**
 * Appends one line to the pass log, starting a new file once it is larger than [AUTO_LOG_LIMIT_BYTES].
 *
 * A scheduler throws the console output away, so this file is the only trace of an unattended pass.
 *
 * @param file Log file.
 * @param line One line of text.
 */
internal fun appendAutoLog(file: java.nio.file.Path, line: String) {
    if (java.nio.file.Files
            .exists(file) && java.nio.file.Files
            .size(file) > AUTO_LOG_LIMIT_BYTES
    ) {
        java.nio.file.Files
            .delete(file)
    }
    java.nio.file.Files
        .writeString(file, line + System.lineSeparator(), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)
}
