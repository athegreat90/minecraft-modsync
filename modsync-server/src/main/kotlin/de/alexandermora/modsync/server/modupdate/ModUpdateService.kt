package de.alexandermora.modsync.server.modupdate

import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.server.inventory.InventoryService
import io.github.oshai.kotlinlogging.KotlinLogging
import jakarta.annotation.PreDestroy
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import kotlinx.serialization.encodeToString
import org.hibernate.Length
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * The latest update check of a server.
 *
 * @property serverId Server UUID.
 * @property scanId Inventory snapshot that was checked.
 * @property checkedAt When the check finished.
 * @property payload Serialized results.
 */
@Entity
@Table(name = "mod_update_check")
class ModUpdateCheck(
    @Id @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "server_id", length = 36) var serverId: String = "",
    @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "scan_id", nullable = false, length = 36) var scanId: String = "",
    @Column(name = "checked_at", nullable = false) var checkedAt: Instant = Instant.EPOCH,
    @Column(nullable = false, length = Length.LONG32) var payload: String = ""
)

/** Repository of [ModUpdateCheck] rows. */
@Repository
interface ModUpdateCheckRepository : JpaRepository<ModUpdateCheck, String>

/**
 * Runs update checks in the background and answers with the stored result.
 *
 * One worker runs the checks one at a time, and a server that is already waiting is not queued twice.
 *
 * @property inventory Accepted inventories.
 * @property discovery Asks the providers.
 * @property checks Stored results.
 */
@Service
class ModUpdateService(
    private val inventory: InventoryService,
    private val discovery: ModUpdateDiscovery,
    private val checks: ModUpdateCheckRepository
) {
    private val logger = KotlinLogging.logger {}
    private val executor = Executors.newSingleThreadExecutor()
    private val running = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap.newKeySet<String>()

    /**
     * Queues a check of the server's accepted inventory.
     *
     * @param serverId Server UUID.
     * @param force Ignore cached provider answers.
     * @return False when a check of this server is already queued or running.
     */
    fun requestCheck(
        serverId: String,
        force: Boolean
    ): Boolean {
        inventory.acceptedSnapshot(serverId)
        if (!running.add(serverId)) return false
        failed.remove(serverId)
        executor.execute {
            runCatching { check(serverId, force) }
                .onFailure {
                    failed.add(serverId)
                    logger.warn(it) { "update check of server $serverId failed" }
                }
            running.remove(serverId)
        }
        return true
    }

    /**
     * Checks the accepted inventory now and stores the result.
     *
     * @param serverId Server UUID.
     * @param force Ignore cached provider answers.
     */
    fun check(
        serverId: String,
        force: Boolean
    ) {
        val server = inventory.server(serverId)
        val scan = inventory.acceptedSnapshot(serverId)
        val target = UpdateTarget(server.minecraftVersion, server.loader)
        val results = discovery.discover(serverId, target, inventory.entries(scan), force)
        checks.save(ModUpdateCheck(serverId, scan, Instant.now().truncatedTo(ChronoUnit.MICROS), wire.encodeToString(results)))
    }

    /**
     * Reads the stored result; no provider is contacted.
     *
     * @param serverId Server UUID.
     * @return The server's update state; empty before the first check.
     */
    fun view(serverId: String): ModUpdateView {
        val server = inventory.server(serverId)
        val last = checks.findById(serverId).orElse(null)
        return ModUpdateView(
            serverId = serverId,
            minecraftVersion = server.minecraftVersion,
            loader = server.loader,
            loaderVersion = server.loaderVersion,
            checking = serverId in running,
            checkedAt = last?.checkedAt?.toString(),
            stale = last != null && last.scanId != server.snapshotId,
            failed = serverId in failed,
            entries = last?.let { wire.decodeFromString<List<ModUpdateEntry>>(it.payload) }.orEmpty()
        )
    }

    /** Stops the worker on shutdown; an unfinished check is simply requested again later. */
    @PreDestroy
    fun shutdown() {
        executor.shutdownNow()
    }
}
