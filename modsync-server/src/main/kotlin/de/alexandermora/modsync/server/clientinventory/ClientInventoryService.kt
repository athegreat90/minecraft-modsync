package de.alexandermora.modsync.server.clientinventory

import de.alexandermora.modsync.domain.safeFileName
import de.alexandermora.modsync.domain.uuid
import de.alexandermora.modsync.domain.validHash
import de.alexandermora.modsync.protocol.ClientInventoryAck
import de.alexandermora.modsync.protocol.ClientInventoryReport
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.common.notFound
import de.alexandermora.modsync.server.publication.ClientEvidenceListener
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Duration
import java.time.Instant

private val logger = KotlinLogging.logger {}

private val INSTANCE_NAME = Regex("[A-Za-z0-9_-]{1,80}")
private val PLATFORM_TOKEN = Regex("[A-Za-z0-9._+-]{1,80}")
private const val MAX_MODS = 2000
private const val MAX_ID_LENGTH = 128
private const val MAX_DETAIL = 300

/**
 * Accepts authenticated, revisioned and idempotent client inventory reports.
 *
 * @property persistence Inventory persistence.
 * @property audit Audit log writer.
 * @property evidence Told, once the report is stored, when the files the instance installed itself changed.
 */
@Service
class ClientInventoryService(
    private val persistence: ClientInventoryPersistence,
    private val audit: AuditService,
    private val evidence: ClientEvidenceListener
) {
    /**
     * Stores the inventory of one client instance.
     *
     * Reports carry a per-instance sequence: a higher sequence replaces the stored inventory, an equal
     * sequence is an idempotent retry and changes nothing, and a lower sequence is rejected as stale
     * without overwriting newer data.
     *
     * @param deviceId Authenticated device UUID taken from the credential, never from the payload.
     * @param report Report to validate and store.
     * @return Acknowledgement stating whether this report became the current inventory.
     * @throws IllegalArgumentException when the payload is malformed.
     * @throws org.springframework.web.server.ResponseStatusException with 404 when the instance belongs to another
     * device or the referenced server does not exist.
     */
    @Transactional fun report(deviceId: String, report: ClientInventoryReport): ClientInventoryAck {
        val device = uuid(deviceId)
        validate(report)
        val owner = persistence.registerAndLock(report.instanceId, device, report.instanceName)
        if (owner != device) notFound()
        report.serverId?.let { if (!persistence.serverExists(it)) notFound() }
        val current = persistence.sequence(report.instanceId)
        val now = Instant.now()
        val who = "instance ${report.instanceName} (${report.instanceId})"
        if (current != null && report.sequence <= current) {
            logger.info { "Client report ignored: $who sequence ${report.sequence} is not newer than $current" }
            return ClientInventoryAck(report.instanceId, current, accepted = report.sequence == current, verifiedAt = now.toString())
        }
        val silence = persistence.verifiedAt(report.instanceId)?.let { Duration.between(it, now) }
        if (silence != null && silence > ONLINE_WINDOW) logger.info { "Client back online: $who was silent for ${silence.toMinutes()} min" }
        val before = persistence.unmanagedHashes(report.instanceId)
        persistence.replace(report.copy(detail = cleanDetail(report.detail)), now)
        logger.info { "Client report accepted: $who sequence ${report.sequence}, activity ${report.activity}, ${report.mods.size} mods" }
        val serverId = report.serverId
        if (serverId != null && report.mods.filter { !it.managed }.mapTo(mutableSetOf()) { it.sha512 } != before) afterCommit { evidence.onClientEvidenceChanged(serverId) }
        audit.record(device, "client-inventory-reported", report.instanceId)
        return ClientInventoryAck(report.instanceId, report.sequence, accepted = true, verifiedAt = now.toString())
    }

    /** Runs [action] once the surrounding transaction committed, so it sees the stored report. */
    private fun afterCommit(action: () -> Unit) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return action()
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun afterCommit() = action()
            }
        )
    }

    /**
     * Validates identity, platform and mod entries of a report.
     *
     * @param report Report received from a client.
     * @throws IllegalArgumentException when any field violates the protocol limits.
     */
    private fun validate(report: ClientInventoryReport) {
        uuid(report.instanceId)
        report.serverId?.let { uuid(it) }
        report.profileId?.let { uuid(it) }
        require(report.instanceName.matches(INSTANCE_NAME))
        require(report.minecraftVersion.matches(PLATFORM_TOKEN) && report.loader.matches(PLATFORM_TOKEN))
        require(report.loaderVersion?.matches(PLATFORM_TOKEN) ?: true)
        require(report.sequence >= 0 && (report.appliedRevision ?: 0) >= 0)
        require(
            report.mods.size <= MAX_MODS && report.mods
                .map { it.sha512 }
                .toSet()
                .size == report.mods.size
        )
        report.mods.forEach { mod ->
            require(validHash(mod.sha512) && safeFileName(mod.fileName))
            require((mod.projectId?.length ?: 0) <= MAX_ID_LENGTH && (mod.versionId?.length ?: 0) <= MAX_ID_LENGTH)
        }
    }
}

/**
 * Cleans the reason a client gave before it is stored and shown: control characters and runs of white space become one
 * space, and the text is cut at 300 characters. The server never trusts it.
 *
 * @param raw Text from the client, or null.
 * @return One printable line, or null when nothing is left.
 */
internal fun cleanDetail(raw: String?): String? =
    raw
        ?.map { if (it.isISOControl() || it.isWhitespace()) ' ' else it }
        ?.joinToString("")
        ?.replace(Regex(" +"), " ")
        ?.trim()
        ?.take(MAX_DETAIL)
        ?.ifEmpty { null }
