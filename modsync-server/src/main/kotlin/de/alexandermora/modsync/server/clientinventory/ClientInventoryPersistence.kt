package de.alexandermora.modsync.server.clientinventory

import de.alexandermora.modsync.domain.ClientActivity
import de.alexandermora.modsync.protocol.ClientInventoryReport
import de.alexandermora.modsync.protocol.ClientModEntry
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Instant

/**
 * Latest stored metadata of a client instance.
 *
 * @property instanceId Instance UUID.
 * @property name Instance display name.
 * @property minecraftVersion Reported Minecraft version.
 * @property loader Reported loader name.
 * @property activity Reported client activity.
 * @property appliedRevision Manifest revision applied by the instance, or null.
 * @property verifiedAt Server time at which the inventory was accepted.
 * @property detail Why the last pass is pending or failed, as the client reported it, or null.
 */
data class StoredInstance(
    val instanceId: String,
    val name: String,
    val minecraftVersion: String,
    val loader: String,
    val activity: ClientActivity,
    val appliedRevision: Long?,
    val verifiedAt: Instant,
    val detail: String? = null
)

/**
 * Persistence for registered client instances and their verified mod inventories: writes use plain JDBC, reads go through [ClientInventoryReads].
 *
 * @property db JDBC access for the statements that change data.
 * @property reads Spring Data repository for every read.
 */
@Repository
class ClientInventoryPersistence(private val db: JdbcTemplate, private val reads: ClientInventoryReads) {
    /**
     * Registers the instance for the device when it is unknown and locks its row for the current transaction.
     *
     * @param instanceId Instance UUID.
     * @param deviceId Device UUID that is reporting.
     * @param name Instance display name; stored only on first registration.
     * @return The UUID of the device that owns the instance, which may differ from [deviceId].
     */
    fun registerAndLock(instanceId: String, deviceId: String, name: String): String {
        db.update("INSERT IGNORE INTO client_instances (id, device_id, name) VALUES (?, ?, ?)", instanceId, deviceId, name)
        return reads.lockOwner(instanceId) ?: error("Instance $instanceId vanished after registration")
    }

    /**
     * Reads the last accepted sequence number of an instance.
     *
     * @param instanceId Instance UUID.
     * @return The stored sequence, or null when no inventory was ever accepted.
     */
    fun sequence(instanceId: String): Long? = reads.sequenceOf(instanceId)

    /**
     * Reads when the stored inventory of an instance was accepted.
     *
     * @param instanceId Instance UUID.
     * @return The acceptance time, or null when no inventory was ever accepted.
     */
    fun verifiedAt(instanceId: String): Instant? = reads.verifiedAtOf(instanceId)

    /**
     * Reports whether a Minecraft server with the supplied id exists.
     *
     * @param serverId Server UUID.
     * @return True when the server is registered.
     */
    fun serverExists(serverId: String): Boolean = reads.serverExists(serverId)

    /**
     * Loads every instance that selected the given server together with its latest inventory metadata.
     *
     * @param serverId Server UUID.
     * @return One row per instance; mods are loaded separately by [modsForServer] to avoid per-row queries.
     */
    fun instancesForServer(serverId: String): List<StoredInstance> = reads.instancesForServer(serverId)

    /**
     * Reads the hashes an instance installed itself (not ModSync), the only files that count as evidence.
     *
     * @param instanceId Instance UUID.
     * @return The unmanaged hashes of the stored inventory; empty when none was stored.
     */
    fun unmanagedHashes(instanceId: String): Set<String> = reads.unmanagedHashes(instanceId).toSet()

    /**
     * Loads the installed mods of all instances that selected the given server in a single query.
     *
     * @param serverId Server UUID.
     * @return Installed mods grouped by instance UUID.
     */
    fun modsForServer(serverId: String): Map<String, List<ClientModEntry>> = reads.modsForServer(serverId).groupBy({ it.instanceId }, { it.mod })

    /**
     * Replaces the stored inventory of an instance with the report content.
     *
     * Must run inside the transaction that holds the instance lock obtained by [registerAndLock].
     *
     * @param report Validated report.
     * @param verifiedAt Server time at which the inventory was accepted.
     */
    fun replace(report: ClientInventoryReport, verifiedAt: Instant) {
        db.update("DELETE FROM client_instance_mods WHERE instance_id = ?", report.instanceId)
        db.update("DELETE FROM client_instance_inventory WHERE instance_id = ?", report.instanceId)
        db.update(
            "INSERT INTO client_instance_inventory (instance_id, server_id, minecraft_version, loader, loader_version, " +
                "sync_policy, activity, applied_revision, sequence, mod_count, verified_at, profile_id, activity_detail) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
            report.instanceId,
            report.serverId,
            report.minecraftVersion,
            report.loader,
            report.loaderVersion,
            report.syncPolicy.name,
            report.activity.name,
            report.appliedRevision,
            report.sequence,
            report.mods.size,
            Timestamp.from(verifiedAt),
            report.profileId,
            report.detail
        )
        db.batchUpdate(
            "INSERT INTO client_instance_mods (instance_id, sha512, file_name, project_id, version_id, managed) VALUES (?,?,?,?,?,?)",
            report.mods.map { mod: ClientModEntry ->
                arrayOf<Any?>(report.instanceId, mod.sha512, mod.fileName, mod.projectId, mod.versionId, mod.managed)
            }
        )
    }
}
