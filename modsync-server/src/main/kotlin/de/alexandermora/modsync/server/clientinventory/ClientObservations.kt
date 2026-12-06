package de.alexandermora.modsync.server.clientinventory

import de.alexandermora.modsync.protocol.ClientModEntry
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.publication.InstallationObservations
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import kotlin.math.ceil

private val MAX_AGE: Duration = Duration.ofHours(24)

/** Fewest compatible clients whose agreement counts as evidence; one client's own taste proves nothing. */
private const val MIN_CLIENTS = 2

/** Share of the compatible clients that must have installed a file for it to count as required. */
private const val SHARE = 0.5

/**
 * Finds the files, out of [hashes], that enough compatible clients installed on their own.
 *
 * Only clients with an inventory at most a day old and the server's Minecraft version and loader are counted; a client
 * that is offline still counts, because what it has installed does not change while it is away. Files ModSync installed
 * itself (`managed`) are ignored, so a published manifest can never confirm itself. A file missing from clients proves
 * nothing and is never reported.
 *
 * @param hashes Exact hashes of files the server has.
 * @param minecraftVersion Minecraft version of the server.
 * @param loader Loader of the server.
 * @param instances Every client instance that selected the server.
 * @param mods Installed mods by instance id.
 * @param now Current time.
 * @return The hashes installed by at least [MIN_CLIENTS] clients and half of the compatible ones.
 */
internal fun observedOnClients(
    hashes: Set<String>,
    minecraftVersion: String,
    loader: String,
    instances: List<StoredInstance>,
    mods: Map<String, List<ClientModEntry>>,
    now: Instant
): Set<String> {
    val applicable = instances.filter { it.minecraftVersion == minecraftVersion && it.loader.equals(loader, ignoreCase = true) && Duration.between(it.verifiedAt, now) <= MAX_AGE }
    val needed = maxOf(MIN_CLIENTS, ceil(applicable.size * SHARE).toInt())
    return applicable
        .flatMap { instance ->
            mods[instance.instanceId]
                .orEmpty()
                .filter { !it.managed && it.sha512 in hashes }
                .map { it.sha512 }
                .toSet()
        }.groupingBy { it }
        .eachCount()
        .filterValues { it >= needed }
        .keys
}

/**
 * [InstallationObservations] read from the stored client inventories.
 *
 * @property persistence Client inventories.
 * @property inventory Server registry, for the platform the clients must match.
 */
@Component
class ClientInstallationObservations(
    private val persistence: ClientInventoryPersistence,
    private val inventory: InventoryService
) : InstallationObservations {
    /**
     * Reads the client inventories of the server in two queries.
     *
     * @param serverId Server UUID.
     * @param hashes Exact hashes of files the server has and nobody classified.
     * @return The hashes enough compatible clients installed on their own.
     */
    override fun observed(serverId: String, hashes: Set<String>): Set<String> {
        val server = inventory.server(serverId)
        return observedOnClients(hashes, server.minecraftVersion, server.loader, persistence.instancesForServer(serverId), persistence.modsForServer(serverId), Instant.now())
    }
}
