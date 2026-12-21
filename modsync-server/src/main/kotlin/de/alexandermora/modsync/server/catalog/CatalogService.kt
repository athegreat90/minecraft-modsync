package de.alexandermora.modsync.server.catalog

import de.alexandermora.modsync.curseforge.CurseForgeUnavailable
import de.alexandermora.modsync.domain.CURSEFORGE_ID_PREFIX
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.protocol.ProviderBudget
import de.alexandermora.modsync.server.config.CurseForgeProvider
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.usercreated.UserCreatedLookup
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

/**
 * Answers catalog questions from the mod providers.
 *
 * @property modrinth Modrinth API client.
 * @property inventory Inventory service providing the accepted snapshot.
 * @property userCreated The administrator's own mods, which are never looked up externally.
 * @property curseForge The optional CurseForge integration.
 */
@Service
class CatalogService(
    private val modrinth: Modrinth,
    private val inventory: InventoryService,
    private val userCreated: UserCreatedLookup,
    private val curseForge: CurseForgeProvider
) {
    /**
     * Identifies the projects for the hashes of a server's accepted inventory.
     *
     * @param serverId Server UUID.
     * @return Modrinth projects keyed by SHA-512 (unknown and user-created hashes are absent).
     */
    fun identified(serverId: String): Map<String, JsonObject> = ProviderBudget.within { identifySnapshot(serverId) }

    private fun identifySnapshot(serverId: String): Map<String, JsonObject> {
        val entries = inventory.entries(inventory.acceptedSnapshot(serverId))
        val own = userCreated.match(serverId, entries)
        return modrinth.identify(entries.map { it.sha512 }.filterNot { it in own })
    }

    /**
     * Lists the versions of a project compatible with a Minecraft version and loader.
     *
     * @param project Modrinth project id or slug, or `curseforge:<id>`.
     * @param minecraft Minecraft version.
     * @param loader Mod loader name.
     * @return The provider's version objects. For CurseForge the newest one also carries its `changelog` (HTML,
     * untrusted) when there is one.
     * @throws ResponseStatusException 404 when CurseForge is not enabled, 503 when it could not answer.
     */
    fun compatibleVersions(project: String, minecraft: String, loader: String): List<JsonObject> =
        ProviderBudget.within { versions(project, minecraft, loader) }

    private fun versions(project: String, minecraft: String, loader: String): List<JsonObject> {
        if (!project.startsWith(CURSEFORGE_ID_PREFIX)) return modrinth.compatibleVersions(project, minecraft, loader)
        val client = curseForge.client ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "CurseForge is not enabled")
        val id = requireNotNull(project.removePrefix(CURSEFORGE_ID_PREFIX).toLongOrNull()) { "Invalid CurseForge project id" }
        return try {
            val files = client.compatibleFiles(id, minecraft, loader)
            val newest = files.maxByOrNull { it.fileId() } ?: return files
            val changelog = client.changelog(id, newest.fileId()) ?: return files
            files.map { if (it === newest) JsonObject(it + ("changelog" to JsonPrimitive(changelog))) else it }
        } catch (error: CurseForgeUnavailable) {
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "CurseForge is temporarily unavailable", error)
        }
    }

    private fun JsonObject.fileId() = getValue("id").jsonPrimitive.long
}
