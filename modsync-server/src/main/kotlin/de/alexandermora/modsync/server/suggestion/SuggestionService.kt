package de.alexandermora.modsync.server.suggestion

import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.modrinth.ModrinthUnavailable
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.knowledge.PublicModKnowledge
import de.alexandermora.modsync.server.ui.api.UiProblem
import de.alexandermora.modsync.server.usercreated.UserCreatedService
import de.alexandermora.modsync.server.usercreated.declaredModIds
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service

private const val CANDIDATES = 5
private const val QUERIES = 3
private const val TEXT_LIMIT = 300
private val SLUG = Regex("[A-Za-z0-9_-]{1,64}")
private val VERSION_SUFFIX = Regex("[-_+ ](v?\\d|mc\\d).*", RegexOption.IGNORE_CASE)

/**
 * A Modrinth project that may be an unidentified file. It is a hint for a person, never an identification.
 *
 * @property slug Project slug.
 * @property title Project title.
 * @property description Project summary, shortened.
 * @property url Project page on Modrinth.
 * @property matchesModId Whether the slug equals a mod id the file declares.
 */
@Serializable
data class Candidate(val slug: String, val title: String, val description: String, val url: String, val matchesModId: Boolean)

/**
 * Hints for one file.
 *
 * @property candidates At most five projects, those matching a mod id first.
 * @property advisorEnabled Whether Claude can be asked to compare them.
 */
@Serializable
data class Suggestions(val candidates: List<Candidate>, val advisorEnabled: Boolean)

/**
 * Looks for likely Modrinth projects of files nothing identified. Nothing here approves, publishes or records a file.
 *
 * @property inventory Accepted inventories.
 * @property registry User-created registrations, which are excluded from external lookups.
 * @property knowledge Files Modrinth already verified.
 * @property modrinth Modrinth client.
 * @property advisor Optional Claude advisor.
 * @property audit Audit trail.
 */
@Service
class SuggestionService(
    private val inventory: InventoryService,
    private val registry: UserCreatedService,
    private val knowledge: PublicModKnowledge,
    private val modrinth: Modrinth,
    private val advisor: ClaudeAdvisor,
    private val audit: AuditService
) {
    /**
     * Searches Modrinth for one file.
     *
     * @param server Server UUID.
     * @param sha512 Hash of a file in its accepted inventory.
     * @return The candidates.
     * @throws UiProblem 404 for an unknown file, 409 for a verified or user-created one, 503 when a Modrinth search failed
     * and the others found nothing.
     */
    fun suggestions(server: String, sha512: String): Suggestions = Suggestions(find(server, sha512).second, advisor.enabled)

    /**
     * Asks Claude which candidate, if any, the file is.
     *
     * @param actor Administrator asking.
     * @param server Server UUID.
     * @param sha512 Hash of a file in its accepted inventory.
     * @return Claude's pick among the candidates, or none.
     * @throws UiProblem as [suggestions], plus 409 when the advisor is off, 429 past the daily limit and 502 when the call fails.
     */
    fun advise(actor: String, server: String, sha512: String): Advice {
        if (!advisor.enabled) throw UiProblem(HttpStatus.CONFLICT, "ADVISOR_DISABLED", "The Claude advisor is not configured")
        val (entry, candidates) = find(server, sha512)
        if (candidates.isEmpty()) return Advice(null, "Modrinth returned no candidate to compare")
        return advisor.advise(entry, candidates) { audit.record(actor, "suggestion-advised", "sha512:$sha512") }
    }

    private fun find(server: String, sha512: String): Pair<ModEntry, List<Candidate>> {
        val host = inventory.server(server)
        val entry =
            host.snapshotId
                ?.let(inventory::entries)
                .orEmpty()
                .firstOrNull { it.sha512 == sha512 }
                ?: throw UiProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "The file is not in the accepted inventory")
        if (sha512 in knowledge.verifiedHashes(listOf(sha512))) refuse("Modrinth already verified this exact file")
        if (registry.describe(host, listOf(entry)).isNotEmpty()) refuse("User-created files are excluded from external lookups")
        val ids = declaredModIds(entry)
        val queries = ids.take(QUERIES).ifEmpty { listOf(entry.fileName.removeSuffix(".jar").replace(VERSION_SUFFIX, "")) }
        val searches =
            queries.filter { it.isNotBlank() }.map {
                try {
                    modrinth.search(it.take(128), host.minecraftVersion, host.loader.lowercase(), CANDIDATES)
                } catch (_: ModrinthUnavailable) {
                    null
                }
            }
        val wanted = ids.map(::comparable).toSet()
        val candidates =
            searches
                .filterNotNull()
                .flatten()
                .mapNotNull { candidate(it, wanted) }
                .distinctBy { it.slug }
                .sortedByDescending { it.matchesModId }
        // An empty list must not read as "no such project" when a search never answered.
        if (candidates.isEmpty() && null in searches) {
            throw UiProblem(HttpStatus.SERVICE_UNAVAILABLE, "MODRINTH_UNAVAILABLE", "Modrinth is temporarily unavailable; try again later")
        }
        return entry to candidates.take(CANDIDATES)
    }

    private fun candidate(hit: JsonObject, wanted: Set<String>): Candidate? {
        fun text(key: String) = hit[key]?.jsonPrimitive?.contentOrNull.orEmpty()
        val slug = text("slug").takeIf(SLUG::matches) ?: return null
        return Candidate(slug, text("title").take(TEXT_LIMIT), text("description").take(TEXT_LIMIT), "https://modrinth.com/mod/$slug", comparable(slug) in wanted)
    }

    private fun comparable(name: String) = name.lowercase().replace("-", "").replace("_", "")

    private fun refuse(reason: String): Nothing = throw UiProblem(HttpStatus.CONFLICT, "NO_SUGGESTION_NEEDED", reason)
}
