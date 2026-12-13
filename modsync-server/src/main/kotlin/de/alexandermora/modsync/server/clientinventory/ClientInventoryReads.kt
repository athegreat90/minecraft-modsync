package de.alexandermora.modsync.server.clientinventory

import de.alexandermora.modsync.domain.ClientActivity
import de.alexandermora.modsync.protocol.ClientModEntry
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.IdClass
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import org.hibernate.annotations.Immutable
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository
import java.io.Serializable
import java.time.Instant

/**
 * A registered client instance, read-only: [ClientInventoryPersistence] writes it with plain JDBC.
 *
 * @property id Instance UUID.
 * @property deviceId UUID of the device that owns the instance.
 * @property name Display name given at first registration.
 */
@Entity
@Immutable
@Table(name = "client_instances")
class ClientInstance(
    @Id @JdbcTypeCode(SqlTypes.CHAR) @Column(length = 36) var id: String = "",
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "device_id", nullable = false, length = 36) var deviceId: String = "",
    @Column(nullable = false, length = 200) var name: String = ""
)

/**
 * The latest accepted inventory of an instance, read-only (written with plain JDBC); only the columns that are read are mapped.
 *
 * @property instanceId Instance UUID.
 * @property serverId Server the instance selected, or null.
 * @property minecraftVersion Reported Minecraft version.
 * @property loader Reported loader name.
 * @property activity Reported client activity.
 * @property appliedRevision Manifest revision applied by the instance, or null.
 * @property sequence Sequence number of the report.
 * @property verifiedAt Server time at which the inventory was accepted.
 * @property activityDetail Why the last pass is pending or failed, or null.
 */
@Entity
@Immutable
@Table(name = "client_instance_inventory")
class ClientInstanceInventory(
    @Id @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "instance_id", length = 36) var instanceId: String = "",
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "server_id", length = 36) var serverId: String? = null,
    @Column(name = "minecraft_version", nullable = false, length = 80) var minecraftVersion: String = "",
    @Column(nullable = false, length = 80) var loader: String = "",
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 30) var activity: ClientActivity = ClientActivity.IDLE,
    @Column(name = "applied_revision") var appliedRevision: Long? = null,
    @Column(nullable = false) var sequence: Long = 0,
    @Column(name = "verified_at", nullable = false) var verifiedAt: Instant = Instant.EPOCH,
    @Column(name = "activity_detail", length = 300) var activityDetail: String? = null
)

/**
 * Composite key of [ClientInstanceMod].
 *
 * @property instanceId Instance UUID.
 * @property sha512 File SHA-512.
 */
class ClientInstanceModId(var instanceId: String = "", var sha512: String = "") : Serializable {
    override fun equals(other: Any?) = other is ClientInstanceModId && other.instanceId == instanceId && other.sha512 == sha512

    override fun hashCode() = 31 * instanceId.hashCode() + sha512.hashCode()

    private companion object {
        const val serialVersionUID = 1L
    }
}

/**
 * One installed mod file of an instance, read-only (written with plain JDBC).
 *
 * @property instanceId Instance UUID.
 * @property sha512 File SHA-512.
 * @property fileName File name as installed.
 * @property projectId Provider project id, or null.
 * @property versionId Provider version id, or null.
 * @property managed Whether ModSync installed it.
 */
@Entity
@Immutable
@Table(name = "client_instance_mods")
@IdClass(ClientInstanceModId::class)
class ClientInstanceMod(
    @Id @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "instance_id", length = 36) var instanceId: String = "",
    @Id @JdbcTypeCode(SqlTypes.CHAR) @Column(length = 128) var sha512: String = "",
    @Column(name = "file_name", nullable = false, length = 240) var fileName: String = "",
    @Column(name = "project_id", length = 128) var projectId: String? = null,
    @Column(name = "version_id", length = 128) var versionId: String? = null,
    @Column(nullable = false) var managed: Boolean = false
)

/**
 * One installed mod together with the instance it belongs to.
 *
 * @property instanceId Instance UUID.
 * @property mod The installed file.
 */
data class InstanceMod(val instanceId: String, val mod: ClientModEntry) {
    /** Built by the JPQL constructor expression of [ClientInventoryReads.modsForServer]. */
    constructor(instanceId: String, sha512: String, fileName: String, projectId: String?, versionId: String?, managed: Boolean) :
        this(instanceId, ClientModEntry(sha512, fileName, projectId, versionId, managed))
}

/** Read side of the client inventory; every statement that changes data stays in [ClientInventoryPersistence]. */
@Repository
interface ClientInventoryReads : JpaRepository<ClientInstanceInventory, String> {
    /**
     * Row-locks an instance for the current transaction and reads its owner.
     *
     * @param id Instance UUID.
     * @return The UUID of the owning device, or null when the instance does not exist.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c.deviceId from ClientInstance c where c.id = :id")
    fun lockOwner(id: String): String?

    /**
     * Reads the last accepted sequence number of an instance.
     *
     * @param id Instance UUID.
     * @return The stored sequence, or null.
     */
    @Query("select i.sequence from ClientInstanceInventory i where i.instanceId = :id")
    fun sequenceOf(id: String): Long?

    /**
     * Reads when the stored inventory of an instance was accepted.
     *
     * @param id Instance UUID.
     * @return The acceptance time, or null.
     */
    @Query("select i.verifiedAt from ClientInstanceInventory i where i.instanceId = :id")
    fun verifiedAtOf(id: String): Instant?

    /**
     * Reports whether a Minecraft server exists.
     *
     * @param id Server UUID.
     * @return True when it is registered.
     */
    @Query("select count(s) > 0 from MinecraftServer s where s.id = :id")
    fun serverExists(id: String): Boolean

    /**
     * Loads every instance that selected a server with its latest inventory metadata.
     *
     * @param serverId Server UUID.
     * @return One row per instance, ordered by name and then id.
     */
    @Query(
        "select new de.alexandermora.modsync.server.clientinventory.StoredInstance(" +
            "i.instanceId, c.name, i.minecraftVersion, i.loader, i.activity, i.appliedRevision, i.verifiedAt, i.activityDetail) " +
            "from ClientInstanceInventory i join ClientInstance c on c.id = i.instanceId " +
            "where i.serverId = :serverId order by c.name, i.instanceId"
    )
    fun instancesForServer(serverId: String): List<StoredInstance>

    /**
     * Reads the hashes an instance installed itself.
     *
     * @param id Instance UUID.
     * @return Their SHA-512 values.
     */
    @Query("select m.sha512 from ClientInstanceMod m where m.instanceId = :id and m.managed = false")
    fun unmanagedHashes(id: String): List<String>

    /**
     * Loads the installed mods of all instances that selected a server in one query.
     *
     * @param serverId Server UUID.
     * @return One row per installed file.
     */
    @Query(
        "select new de.alexandermora.modsync.server.clientinventory.InstanceMod(m.instanceId, m.sha512, m.fileName, m.projectId, m.versionId, m.managed) " +
            "from ClientInstanceMod m join ClientInstanceInventory i on i.instanceId = m.instanceId where i.serverId = :serverId"
    )
    fun modsForServer(serverId: String): List<InstanceMod>
}
