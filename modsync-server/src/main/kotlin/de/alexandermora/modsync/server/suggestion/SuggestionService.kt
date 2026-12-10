package de.alexandermora.modsync.server.suggestion

import de.alexandermora.modsync.curseforge.CurseForgeUnavailable
import de.alexandermora.modsync.domain.CURSEFORGE_ID_PREFIX
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.ModProvider
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.modrinth.ModrinthUnavailable
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.config.CurseForgeProvider
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.inventory.MinecraftServer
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
private const val CURSEFORGE_SITE = "https://www.curseforge.com/"
private val VERSION_SUFFIX = Regex("[-_+ ](v?\\d|mc\\d).*", RegexOption.IGNORE_CASE)

/**
 * A project that may be an unidentified file. It is a hint for a person, never an identification.
 *
 * @property slug Project slug; a CurseForge one starts with `curseforge:`.
 * @property title Project title.
 * @property description Project summary, shortened.
 * @property url Project page on the provider's official site.
 * @property matchesModId Whether the slug equals a mod id the file declares.
 * @property exactFile Whether Modrinth identified this exact file as a file of the project.
 * @property provider `MODRINTH` or `CURSEFORGE`.
 */
@Serializable
data class Candidate(
    val slug: String,
    val title: String,
    val description: String,
    val url: String,
    val matchesModId: Boolean,
    val exactFile: Boolean = false,
    val provider: String = ModProvider.MODRINTH.name
)

/**
 * Hints for one file.
 *
 * @property candidates At most five projects per provider, those matching a mod id first.
 * @property advisorEnabled Whether Claude can be asked to compare them.
 */
@Serializable
data class Suggestions(val candidates: List<Candidate>, val advisorEnabled: Boolean)

/**
 * Looks for likely projects of files nothing identified. Nothing here approves, publishes or records a file.
 *
 * @property inventory Accepted inventories.
 * @property registry User-created registrations, which are excluded from external lookups.
 * @property knowledge Files a provider already verified.
 * @property modrinth Modrinth client.
 * @property advisor Optional Claude advisor.
 * @property audit Audit trail.
 * @property curseForge The optional CurseForge integration.
 */
@Service
class SuggestionService(
    private val inventory: InventoryService,
    private val registry: UserCreatedService,
    private val knowledge: PublicModKnowledge,
    private val modrinth: Modrinth,
    private val advisor: ClaudeAdvisor,
    private val audit: AuditService,
    private val curseForge: CurseForgeProvider
) {
    /**
     * Searches Modrinth, and CurseForge when enabled, for one file.
     *
     * @param server Server UUID.
     * @param sha512 Hash of a file in its accepted inventory.
     * @return The candidates.
     * @throws UiProblem 404 for an unknown file, 409 for a verified or user-created one, 503 when a search failed and
     * the others found nothing.
     */
    fun suggestions(server: String, sha512: String): Suggestions = Suggestions(find(server, sha512).second, advisor.enabled)

    /**
     * Asks Claude which candidate, if any, the file is.
     *
     * @param actor Administrator asking.
     * @param server Server UUID.
     * @param sha512 Hash of a file in its accepted inventory.
     * @return Claude's pick among the candidates, or none; without asking Claude when Modrinth knows the exact file.
     * @throws UiProblem as [suggestions], plus 409 when the advisor is off, 429 past the daily limit and 502 when the call fails.
     */
    fun advise(actor: String, server: String, sha512: String): Advice {
        if (!advisor.enabled) throw UiProblem(HttpStatus.CONFLICT, "ADVISOR_DISABLED", "The Claude advisor is not configured")
        val (entry, candidates) = find(server, sha512)
        if (candidates.isEmpty()) return Advice(null, "No candidate to compare was found")
        candidates.singleOrNull { it.exactFile }?.let { return Advice(it.slug, "Modrinth knows this exact file") }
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
        if (sha512 in knowledge.verifiedHashes(listOf(sha512))) refuse("A mod provider already verified this exact file")
        if (registry.describe(host, listOf(entry)).isNotEmpty()) refuse("User-created files are excluded from external lookups")
        exactFile(sha512)?.let { return entry to listOf(it) }
        val ids = declaredModIds(entry)
        val name = entry.fileName.removeSuffix(".jar").replace(VERSION_SUFFIX, "")

        fun search(query: String) =
            try {
                modrinth.search(query.take(128), host.minecraftVersion, host.loader.lowercase(), CANDIDATES)
            } catch (_: ModrinthUnavailable) {
                null
            }
        val wanted = ids.map(::comparable).toSet()

        fun hints(searches: List<List<JsonObject>?>) =
            searches
                .filterNotNull()
                .flatten()
                .mapNotNull { candidate(it, wanted) }
                .distinctBy { it.slug }
                .sortedByDescending { it.matchesModId }
        var searches =
            ids
                .take(QUERIES)
                .ifEmpty { listOf(name) }
                .filter { it.isNotBlank() }
                .map(::search)
        var candidates = hints(searches)
        // A mod id is not always a name Modrinth knows (klf for KotlinLangForge): the file name is the other clue.
        val nameIsAnotherClue = ids.isNotEmpty() && name.isNotBlank()
        if (candidates.isEmpty() && nameIsAnotherClue && null !in searches) {
            searches = listOf(search(name))
            candidates = hints(searches)
        }
        val elsewhere = curseForgeHints(host, (ids.take(1) + name).filter { it.isNotBlank() }.distinct(), wanted)
        val all = (candidates.take(CANDIDATES) + elsewhere.orEmpty()).sortedByDescending { it.matchesModId }
        // An empty list must not read as "no such project" when a search never answered.
        if (all.isEmpty() && null in searches) unavailable("MODRINTH_UNAVAILABLE", "Modrinth")
        if (all.isEmpty() && elsewhere == null) unavailable("CURSEFORGE_UNAVAILABLE", "CurseForge")
        return entry to all
    }

    /** CurseForge projects matching the queries; none while CurseForge is off, null when it could not answer. */
    private fun curseForgeHints(
        host: MinecraftServer,
        queries: List<String>,
        wanted: Set<String>
    ): List<Candidate>? {
        val client = curseForge.client ?: return emptyList()
        return try {
            queries
                .flatMap { client.search(it.take(128), host.minecraftVersion, host.loader.lowercase(), CANDIDATES) }
                .mapNotNull { curseForgeCandidate(it, wanted) }
                .distinctBy { it.slug }
                .take(CANDIDATES)
        } catch (_: CurseForgeUnavailable) {
            null
        }
    }

    /** A CurseForge search result as a candidate; one without a usable slug or official page is dropped. */
    private fun curseForgeCandidate(
        hit: JsonObject,
        wanted: Set<String>
    ): Candidate? {
        fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()
        val slug = hit.text("slug").takeIf(SLUG::matches) ?: return null
        val page = (hit["links"] as? JsonObject)?.text("websiteUrl")?.takeIf { it.startsWith(CURSEFORGE_SITE) } ?: return null
        return Candidate(
            CURSEFORGE_ID_PREFIX + slug,
            hit.text("name").take(TEXT_LIMIT),
            hit.text("summary").take(TEXT_LIMIT),
            page,
            comparable(slug) in wanted,
            provider = ModProvider.CURSEFORGE.name
        )
    }

    private fun unavailable(code: String, provider: String): Nothing =
        throw UiProblem(HttpStatus.SERVICE_UNAVAILABLE, code, "$provider is temporarily unavailable; try again later")

    /** The project Modrinth says this exact file belongs to, or null when it does not know the file, cannot answer or refuses the project. */
    private fun exactFile(sha512: String): Candidate? =
        try {
            modrinth
                .identify(listOf(sha512))[sha512]
                ?.get("project_id")
                ?.jsonPrimitive
                ?.contentOrNull
                ?.let { candidate(modrinth.project(it), emptySet(), exact = true) }
        } catch (_: ModrinthUnavailable) {
            null
        } catch (_: IllegalStateException) {
            // Modrinth answered a non-retryable status (404 for a project it just identified): the search can still help.
            null
        }

    private fun candidate(hit: JsonObject, wanted: Set<String>, exact: Boolean = false): Candidate? {
        fun text(key: String) = hit[key]?.jsonPrimitive?.contentOrNull.orEmpty()
        val slug = text("slug").takeIf(SLUG::matches) ?: return null
        return Candidate(slug, text("title").take(TEXT_LIMIT), text("description").take(TEXT_LIMIT), "https://modrinth.com/mod/$slug", comparable(slug) in wanted, exact)
    }

    private fun comparable(name: String) = name.lowercase().replace("-", "").replace("_", "")

    private fun refuse(reason: String): Nothing = throw UiProblem(HttpStatus.CONFLICT, "NO_SUGGESTION_NEEDED", reason)
}
