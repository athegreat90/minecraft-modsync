package de.alexandermora.modsync.curseforge

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Dependency
import de.alexandermora.modsync.domain.DependencyKind
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.curseForgeId
import de.alexandermora.modsync.domain.safeFileName
import de.alexandermora.modsync.protocol.PROVIDER_USER_AGENT
import de.alexandermora.modsync.protocol.ProviderHttp
import de.alexandermora.modsync.protocol.ProviderHttpError
import de.alexandermora.modsync.protocol.ProviderRateLimited
import de.alexandermora.modsync.protocol.ProviderUnavailable
import de.alexandermora.modsync.protocol.TtlCache
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.atomic.LongAdder

/** CurseForge's id of Minecraft. */
private const val MINECRAFT = 432

/** CurseForge's class id of Minecraft mods. */
private const val MODS_CLASS = 6

/** CurseForge's search sort field for popularity. */
private const val POPULARITY = 2

private const val BATCH = 100
private const val PAGE = 50
private const val MAX_RESULTS = 10_000
private const val UNKNOWN_TTL_MILLIS = 600_000L
private const val SHA1_ALGORITHM = 1
private const val NOT_FOUND = 404
private const val MAX_QUERY = 128
private val REJECTED_KEY = setOf(401, 403)

/** File states that must never count as identified: rejected and malware detected. */
private val UNTRUSTED_FILE_STATES = setOf(5, 6)

/** CurseForge `modLoaderType` by the loader names ModSync uses. */
private val LOADERS = mapOf("forge" to 1, "fabric" to 4, "quilt" to 5, "neoforge" to 6)

/** CurseForge `relationType` values; anything else, including optional and tool, is [DependencyKind.OPTIONAL]. */
private val RELATIONS = mapOf(1 to DependencyKind.EMBEDDED, 3 to DependencyKind.REQUIRED, 5 to DependencyKind.INCOMPATIBLE, 6 to DependencyKind.EMBEDDED)

/** Only links to the official site are passed on. */
private const val OFFICIAL_SITE = "https://www.curseforge.com/"

/**
 * CurseForge could not answer, or refused the API key. Nothing is known about the files asked for.
 *
 * @param message What happened; never contains the key.
 * @param cause Underlying failure, if any.
 */
class CurseForgeUnavailable(
    message: String,
    cause: Throwable? = null
) : ProviderUnavailable(message, cause)

/** Outcome of the latest request, for administrators. */
enum class CurseForgeStatus { OK, UNAUTHORIZED, RATE_LIMITED, UNAVAILABLE }

/**
 * What a client has done since it was created.
 *
 * @property requests HTTP attempts, retries included.
 * @property failures Attempts that met an error status or an I/O failure.
 * @property cacheHits Files identified from the cache.
 * @property cacheMisses Files that had to be asked for.
 */
data class CurseForgeStats(
    val requests: Long,
    val failures: Long,
    val cacheHits: Long,
    val cacheMisses: Long
)

/**
 * Bounded client for the official CurseForge API.
 *
 * Files are identified by CurseForge's fingerprint and then verified by size and SHA-1; the fingerprint alone is never
 * trusted. Nothing is downloaded. Limits, retries and caching are those of [ProviderHttp]; the key is only ever sent
 * in the `x-api-key` header to [endpoint].
 *
 * @param apiKey CurseForge API key.
 * @param endpoint Base URI of the API, ending in a slash.
 */
class CurseForge(
    apiKey: String,
    endpoint: URI = URI("https://api.curseforge.com/v1/")
) {
    init {
        // Checked here so that an invalid header value can never be echoed by the HTTP client.
        require(apiKey.isNotEmpty() && apiKey.all { it in '!'..'~' }) { "The CurseForge API key is empty or contains invalid characters" }
    }

    private val cacheHits = LongAdder()
    private val cacheMisses = LongAdder()
    private val http =
        ProviderHttp("CurseForge", endpoint, mapOf("User-Agent" to PROVIDER_USER_AGENT, "Accept" to "application/json", "x-api-key" to apiKey), ::CurseForgeUnavailable)

    /** Verified artifacts by fingerprint, SHA-1 and size; null means CurseForge knows no such file. */
    private val identities = TtlCache<List<Artifact>>(missingMillis = UNKNOWN_TTL_MILLIS)

    /** How the latest request went. */
    @Volatile
    var status: CurseForgeStatus = CurseForgeStatus.OK
        private set

    /** Counts since this client was created, for monitoring. */
    fun stats() = http.stats().let { CurseForgeStats(it.requests, it.failures, cacheHits.sum(), cacheMisses.sum()) }

    /**
     * Identifies scanned files.
     *
     * A file counts only when CurseForge reports an exact fingerprint match whose size and SHA-1 equal the scanned
     * ones. Entries without a SHA-1 or fingerprint are skipped.
     *
     * @param entries Scanned files.
     * @return By SHA-512, one artifact per project that publishes exactly that file; more than one means the identity
     * is ambiguous. Unknown files are absent.
     * @throws CurseForgeUnavailable when CurseForge could not answer.
     */
    fun identify(entries: List<ModEntry>): Map<String, List<Artifact>> {
        val found = mutableMapOf<String, List<Artifact>>()
        val askable = entries.filter { it.sha1 != null && it.curseForgeFingerprint != null }.distinctBy { it.sha512 }
        val missing =
            askable.filter { entry ->
                val cached = identities[key(entry)]
                cached?.value?.let { artifacts -> found[entry.sha512] = artifacts.map { it.copy(sha512 = entry.sha512) } }
                cached == null
            }
        cacheHits.add((askable.size - missing.size).toLong())
        cacheMisses.add(missing.size.toLong())
        missing.chunked(BATCH).forEach { batch ->
            val matches = http.decode { match(batch) }
            batch.forEach { entry ->
                val artifacts = matches[entry.sha512]
                identities.put(key(entry), artifacts)
                if (artifacts != null) found[entry.sha512] = artifacts
            }
        }
        return found
    }

    /**
     * Lists every file of a project for one Minecraft version and loader, following pagination up to the API's limit of
     * 10000 results.
     *
     * @param modId Numeric project id.
     * @param minecraft Minecraft version.
     * @param loader Loader name such as `neoforge`.
     * @param fresh Ask CurseForge even when the pages are cached.
     * @return File objects in CurseForge's order; empty when there is no compatible file.
     * @throws CurseForgeUnavailable when CurseForge could not answer.
     */
    fun compatibleFiles(
        modId: Long,
        minecraft: String,
        loader: String,
        fresh: Boolean = false
    ): List<JsonObject> {
        val type = loaderType(loader)
        val files = mutableListOf<JsonObject>()
        var index = 0
        while (index + PAGE <= MAX_RESULTS) {
            val page = ask { http.checked("mods/$modId/files?gameVersion=${encode(minecraft)}&modLoaderType=$type&index=$index&pageSize=$PAGE", fresh, ::validateFiles) }
            val data = page.getValue("data").jsonArray.map { it.jsonObject }
            files += data
            if (data.size < PAGE) break
            index += PAGE
        }
        return files
    }

    /**
     * Reads the changelog of one file.
     *
     * @param modId Numeric project id.
     * @param fileId Numeric file id.
     * @return The changelog as CurseForge sends it (HTML, untrusted), or null when there is none.
     * @throws CurseForgeUnavailable when CurseForge could not answer.
     */
    fun changelog(
        modId: Long,
        fileId: Long
    ): String? =
        try {
            ask {
                http.checked("mods/$modId/files/$fileId/changelog") {
                    val data = it.jsonObject.getValue("data")
                    require(data is JsonNull || data.jsonPrimitive.isString)
                }
            }.getValue("data")
                .jsonPrimitive.contentOrNull
                ?.ifBlank { null }
        } catch (error: ProviderHttpError) {
            if (error.status != NOT_FOUND) throw error
            null
        }

    /**
     * Searches mod projects by text, restricted to one loader and Minecraft version.
     *
     * @param query Text to search for, 1 to 128 characters.
     * @param minecraft Minecraft version a result must support.
     * @param loader Loader a result must support.
     * @param limit Most results to return, at most 50.
     * @return Matching project objects, most popular first.
     * @throws CurseForgeUnavailable when CurseForge could not answer.
     */
    fun search(
        query: String,
        minecraft: String,
        loader: String,
        limit: Int
    ): List<JsonObject> {
        require(query.length in 1..MAX_QUERY && limit in 1..PAGE)
        // Without a sort field CurseForge puts unrelated projects above the one searched for.
        val path =
            "mods/search?gameId=$MINECRAFT&classId=$MODS_CLASS&gameVersion=${encode(minecraft)}&modLoaderType=${loaderType(loader)}" +
                "&searchFilter=${encode(query)}&pageSize=$limit&sortField=$POPULARITY&sortOrder=desc"
        return ask { http.checked(path, validate = ::validateProjects) }.getValue("data").jsonArray.map { it.jsonObject }
    }

    /**
     * Reads project metadata in batches.
     *
     * @param ids Numeric project ids.
     * @return Project objects by id; unknown ids are absent.
     * @throws CurseForgeUnavailable when CurseForge could not answer.
     */
    fun mods(ids: Collection<Long>): Map<Long, JsonObject> =
        ids
            .distinct()
            .chunked(BATCH)
            .flatMap { batch ->
                val body = buildJsonObject { put("modIds", JsonArray(batch.map(::JsonPrimitive))) }.toString()
                ask { http.send("mods", body).also { http.decode { validateProjects(it) } } }.getValue("data").jsonArray.map { it.jsonObject }
            }.associateBy { it.getValue("id").jsonPrimitive.long }

    private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.also { require(!it.isString) }.long

    /** Validate the fields consumed by project and search adapters. */
    private fun validateProjects(response: JsonElement) {
        response.jsonObject.getValue("data").jsonArray.forEach { item ->
            val project = item.jsonObject
            project.number("id")
            for (key in listOf("name", "summary", "slug")) project[key]?.let { require(it.jsonPrimitive.isString) }
            project["links"]
                ?.takeUnless { it is JsonNull }
                ?.jsonObject
                ?.get("websiteUrl")
                ?.let { require(it.jsonPrimitive.isString) }
        }
    }

    /** Reject unusable file metadata before a page enters the GET cache. */
    private fun validateFiles(response: JsonElement) {
        response.jsonObject.getValue("data").jsonArray.forEach { item ->
            val file = item.jsonObject
            file.number("id")
            if ("fileLength" in file) file.number("fileLength")
            for (key in listOf("fileStatus", "releaseType")) file[key]?.jsonPrimitive?.int
            for (key in listOf("fileName", "displayName", "fileDate")) file[key]?.let { require(it.jsonPrimitive.isString) }
            file.array("dependencies").forEach {
                it.jsonObject.number("modId")
                it.jsonObject["relationType"]?.jsonPrimitive?.int
            }
        }
    }

    /** One fingerprint request: verified artifacts by SHA-512. */
    private fun match(batch: List<ModEntry>): Map<String, List<Artifact>> {
        val fingerprints = batch.mapNotNull { it.curseForgeFingerprint }.distinct()
        val body = buildJsonObject { put("fingerprints", JsonArray(fingerprints.map(::JsonPrimitive))) }.toString()
        val data = ask { http.send("fingerprints/$MINECRAFT", body) }.getValue("data").jsonObject
        // While CurseForge is rebuilding its fingerprint index, a missing match proves nothing.
        if ("isCacheBuilt" in data && data["isCacheBuilt"] != JsonPrimitive(true)) throw CurseForgeUnavailable("CurseForge is still building its fingerprint index")
        val files = data.getValue("exactMatches").jsonArray.map { it.jsonObject.getValue("file").jsonObject }
        files.forEach { file ->
            for (key in listOf("gameId", "fileFingerprint", "fileLength", "id", "modId", "fileStatus")) file.number(key)
            file.getValue("hashes").jsonArray.forEach {
                it.jsonObject.number("algo")
                require(
                    it.jsonObject
                        .getValue("value")
                        .jsonPrimitive.isString
                )
            }
            file.array("gameVersions").forEach { require(it.jsonPrimitive.isString) }
            file["fileName"]?.let { require(it.jsonPrimitive.isString) }
        }
        val verified = batch.associate { entry -> entry to files.filter { verifies(it, entry) } }.filterValues { it.isNotEmpty() }
        if (verified.isEmpty()) return emptyMap()
        val projects = mods(verified.values.flatten().map { it.getValue("modId").jsonPrimitive.long })
        return verified.entries.associate { (entry, matching) ->
            entry.sha512 to
                matching
                    .groupBy { it.getValue("modId").jsonPrimitive.long }
                    .map { (modId, versions) -> artifact(entry, versions.maxBy { it.getValue("id").jsonPrimitive.long }, projects[modId]) }
        }
    }

    /** Whether a file CurseForge matched really is the scanned file: same fingerprint, size and SHA-1, and not rejected. */
    private fun verifies(
        file: JsonObject,
        entry: ModEntry
    ): Boolean =
        file["gameId"]?.jsonPrimitive?.int == MINECRAFT &&
            file["fileFingerprint"]?.jsonPrimitive?.long == entry.curseForgeFingerprint &&
            file["fileLength"]?.jsonPrimitive?.long == entry.size &&
            file["fileStatus"]?.jsonPrimitive?.int !in UNTRUSTED_FILE_STATES &&
            file.array("hashes").map { it.jsonObject }.any {
                it["algo"]?.jsonPrimitive?.int == SHA1_ALGORITHM && it["value"]?.jsonPrimitive?.content.equals(entry.sha1, ignoreCase = true)
            }

    /** Builds the artifact of a verified file; it has no download URL, only the official page. */
    private fun artifact(
        entry: ModEntry,
        file: JsonObject,
        project: JsonObject?
    ): Artifact {
        val modId = file.getValue("modId").jsonPrimitive.long
        val fileId = file.getValue("id").jsonPrimitive.long
        val tags = file.array("gameVersions").map { it.jsonPrimitive.content }
        val published = file["fileName"]?.jsonPrimitive?.content
        val website =
            (project?.get("links") as? JsonObject)
                ?.get("websiteUrl")
                ?.jsonPrimitive
                ?.contentOrNull
                ?.takeIf { it.startsWith(OFFICIAL_SITE) }
        val dependencies =
            file.array("dependencies").map { it.jsonObject }.map {
                Dependency(curseForgeId(it.getValue("modId").jsonPrimitive.long), null, RELATIONS[it["relationType"]?.jsonPrimitive?.int] ?: DependencyKind.OPTIONAL)
            }
        return Artifact(
            projectId = curseForgeId(modId),
            versionId = curseForgeId(fileId),
            fileName = published?.takeIf(::safeFileName) ?: entry.fileName,
            sha512 = entry.sha512,
            size = entry.size,
            url = null,
            minecraftVersions = tags.filter { it.firstOrNull()?.isDigit() == true }.toSet(),
            loaders = tags.map { it.lowercase() }.filter { it in LOADERS }.toSet(),
            classification = Classification.UNKNOWN,
            dependencies = dependencies,
            pageUrl = website?.let { "${it.trimEnd('/')}/files/$fileId" }
        )
    }

    /**
     * Runs a request and records how it went. A refused key, like any error other than "not found", is reported as
     * unavailable so that nobody concludes a file does not exist.
     */
    private fun ask(request: () -> JsonElement): JsonObject =
        try {
            request().let { http.decode { it.jsonObject } }.also { status = CurseForgeStatus.OK }
        } catch (error: ProviderHttpError) {
            if (error.status == NOT_FOUND) throw error
            val refused = error.status in REJECTED_KEY
            status = if (refused) CurseForgeStatus.UNAUTHORIZED else CurseForgeStatus.UNAVAILABLE
            throw CurseForgeUnavailable(if (refused) "CurseForge rejected the API key" else "CurseForge HTTP ${error.status}", error)
        } catch (error: ProviderUnavailable) {
            status = if (error.cause is ProviderRateLimited) CurseForgeStatus.RATE_LIMITED else CurseForgeStatus.UNAVAILABLE
            throw error
        }

    /** Cache key of a scanned file. */
    private fun key(entry: ModEntry) = "${entry.curseForgeFingerprint}:${entry.sha1}:${entry.size}"

    /** CurseForge's number for a loader. */
    private fun loaderType(loader: String): Int = requireNotNull(LOADERS[loader.lowercase()]) { "CurseForge does not know this mod loader" }

    /** URL-encodes a query value. */
    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

    /** A JSON array member, empty when missing or null. */
    private fun JsonObject.array(name: String): JsonArray = this[name]?.takeIf { it !is JsonNull }?.jsonArray ?: JsonArray(emptyList())
}
