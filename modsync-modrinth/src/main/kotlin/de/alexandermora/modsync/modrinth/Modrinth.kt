package de.alexandermora.modsync.modrinth

import java.net.URLEncoder
import de.alexandermora.modsync.domain.*
import de.alexandermora.modsync.protocol.*

import kotlinx.serialization.json.*
import java.net.URI
import java.util.concurrent.atomic.LongAdder

/** Modrinth could not answer: rate limit, server error, network failure or timeout after retries, or an interrupt. Nothing is known. */
class ModrinthUnavailable(message: String, cause: Throwable? = null) : ProviderUnavailable(message, cause)

private const val UNKNOWN_TTL = 600_000L

/**
 * What a client has done since it was created.
 *
 * @property requests HTTP attempts, retries included.
 * @property failures Attempts that met an error status or an I/O failure.
 * @property cacheHits Hashes identified from the cache.
 * @property cacheMisses Hashes that had to be asked for.
 */
data class ModrinthStats(val requests: Long, val failures: Long, val cacheHits: Long, val cacheMisses: Long)

/**
 * Bounded client for the Modrinth API, used only to identify files by hash and read version metadata.
 *
 * Limits, retries and errors are those of [ProviderHttp]; outages are reported as [ModrinthUnavailable]. Responses are
 * cached for one hour; identification is cached per hash, and hashes Modrinth does not know for ten minutes.
 *
 * @param endpoint Base URI of the Modrinth API, ending in a slash.
 */
class Modrinth(endpoint: URI = URI("https://api.modrinth.com/v2/")) {
    private val cacheHits = LongAdder()
    private val cacheMisses = LongAdder()
    private val http = ProviderHttp("Modrinth", endpoint, mapOf("User-Agent" to PROVIDER_USER_AGENT), ::ModrinthUnavailable)
    /** Identification results keyed by hash; a null version means Modrinth did not know the hash. */
    private val identities = TtlCache<JsonObject>(missingMillis = UNKNOWN_TTL)

    /** Counts since this client was created, for monitoring. */
    fun stats() = http.stats().let { ModrinthStats(it.requests, it.failures, cacheHits.sum(), cacheMisses.sum()) }

    /**
     * Identifies files by SHA-512.
     *
     * Hashes not cached are requested in batches of 100; invalid hashes are rejected.
     *
     * @param hashes Lower-case hex SHA-512 digests.
     * @return Map from each known hash to its Modrinth version; unknown hashes are absent.
     * @throws ModrinthUnavailable when a batch could not be answered.
     */
    fun identify(hashes: List<String>): Map<String, JsonObject> {
        require(hashes.all(::validHash))
        val known = mutableMapOf<String, JsonObject?>()
        val missing = hashes.distinct().filter { hash ->
            val cached = identities[hash]
            if (cached != null) known[hash] = cached.value
            cached == null
        }
        cacheHits.add(known.size.toLong())
        cacheMisses.add(missing.size.toLong())
        missing.chunked(100).forEach { batch ->
            val response = http.send("version_files", buildJsonObject { put("algorithm", "sha512"); put("hashes", JsonArray(batch.map(::JsonPrimitive))) }.toString())
            val answer = http.decode {
                response.jsonObject.also { entries ->
                    entries.forEach { (hash, version) ->
                        require(hash in batch)
                        validateVersion(version.jsonObject, hash)
                    }
                }
            }
            batch.forEach { hash -> val version = answer[hash]?.jsonObject; identities.put(hash, version); known[hash] = version }
        }
        return hashes.distinct().mapNotNull { hash -> known[hash]?.let { hash to it } }.toMap()
    }
    /**
     * Reads a Modrinth version.
     *
     * The id is validated before it reaches the URL.
     *
     * @param id Version id.
     * @return The version object.
     */
    fun version(id: String): JsonObject = http.checked("version/${component(id)}") {
        validateVersion(it.jsonObject)
        require(it.jsonObject.text("id") == id)
    }.jsonObject
    /**
     * Reads a Modrinth project.
     *
     * The id is validated before it reaches the URL.
     *
     * @param id Project id or slug.
     * @return The project object.
     */
    fun project(id: String): JsonObject = http.checked("project/${component(id)}") {
        val project = it.jsonObject
        require("error" !in project)
        require(component(project.text("id")) == id || project["slug"]?.jsonPrimitive?.contentOrNull == id)
        project.strings("client_side", "server_side", "title", "slug", "description")
    }.jsonObject
    /**
     * Reads where a project runs, as Modrinth declares it for the project (answered from the project cache).
     *
     * @param id Project id or slug.
     * @return The declaration, or null when the project declares no side at all.
     * @throws ModrinthUnavailable when Modrinth cannot be asked now.
     */
    fun environment(id: String): ProviderEnvironment? {
        val project = project(id)
        val client = project["client_side"]?.jsonPrimitive?.contentOrNull
        val server = project["server_side"]?.jsonPrimitive?.contentOrNull
        return if (client == null && server == null) null else ProviderEnvironment(SideSupport.parse(client), SideSupport.parse(server))
    }
    /**
     * Lists project versions for one game version and loader.
     *
     * @param project Project id or slug.
     * @param minecraft Minecraft version that must be listed.
     * @param loader Loader that must be listed.
     * @param fresh Ask Modrinth even when the list is cached.
     * @return Matching versions, in the order Modrinth returns them.
     */
    fun compatibleVersions(project: String, minecraft: String, loader: String, fresh: Boolean = false): List<JsonObject> {
        // Filtered by Modrinth so a project with thousands of files stays under the response limit; checked again here.
        fun only(value: String) = URLEncoder.encode(JsonArray(listOf(JsonPrimitive(value))).toString(), Charsets.UTF_8)
        return http.checked("project/${component(project)}/version?loaders=${only(loader)}&game_versions=${only(minecraft)}", fresh) { versions ->
            versions.jsonArray.forEach { validateVersion(it.jsonObject) }
        }.jsonArray.map { it.jsonObject }.filter { v ->
            v.getValue("game_versions").jsonArray.any { it.jsonPrimitive.content == minecraft } && v.getValue("loaders").jsonArray.any { it.jsonPrimitive.content == loader }
        }
    }
    /**
     * Searches mod projects by text, restricted to one loader and Minecraft version.
     *
     * @param query Text to search for, 1 to 128 characters.
     * @param minecraft Minecraft version a result must support.
     * @param loader Loader a result must support.
     * @param limit Most results to return.
     * @return Search hits in Modrinth's order of relevance.
     * @throws ModrinthUnavailable when Modrinth cannot be asked now.
     */
    fun search(query: String, minecraft: String, loader: String, limit: Int): List<JsonObject> {
        require(query.length in 1..128)
        val facets = JsonArray(listOf("project_type:mod", "categories:$loader", "versions:$minecraft").map { JsonArray(listOf(JsonPrimitive(it))) }).toString()
        fun encode(value: String) = URLEncoder.encode(value, Charsets.UTF_8)
        return http.checked("search?query=${encode(query)}&limit=$limit&facets=${encode(facets)}") { result ->
            result.jsonObject.getValue("hits").jsonArray.forEach {
                it.jsonObject.text("slug")
                it.jsonObject.strings("title", "description")
            }
        }.jsonObject.getValue("hits").jsonArray.map { it.jsonObject }
    }
    /**
     * Validates a value for use as one URL path component.
     *
     * @param value Candidate id or slug.
     * @return The same value when it matches `[A-Za-z0-9_-]{1,128}`.
     */
    private fun component(value: String): String { require(value.matches(Regex("[A-Za-z0-9_-]{1,128}"))); return value }
    /**
     * Builds an [Artifact] for a file identified by hash.
     *
     * Fails if Modrinth does not know the hash; dependencies without a project id are resolved through their version.
     *
     * @param hash SHA-512 of the file.
     * @param classification Caller-supplied classification.
     * @param evidence Caller-supplied evidence.
     * @return The artifact with Modrinth's file, version and dependency metadata.
     */
    fun artifact(hash: String, classification: Classification, evidence: List<Evidence>): Artifact =
        artifacts(listOf(hash))[hash]?.copy(classification = classification, evidence = evidence) ?: error("Artifact is not available from Modrinth; manual resolution required")
    /**
     * Builds the artifacts of every file Modrinth knows, identifying them in one batched pass.
     *
     * @param hashes SHA-512 digests.
     * @return Artifacts (classification UNKNOWN, no evidence) by hash; unknown hashes are absent.
     * @throws ModrinthUnavailable when Modrinth could not answer.
     */
    fun artifacts(hashes: List<String>): Map<String, Artifact> = identify(hashes).mapValues { (hash, version) -> toArtifact(hash, version) }
    /**
     * Like [artifacts], but a file whose details cannot be read fails alone.
     *
     * After the first dependency lookup that Modrinth cannot answer, files that would need another request fail with the
     * same [ModrinthUnavailable] without asking.
     *
     * @param hashes SHA-512 digests.
     * @return The artifact, or why it could not be built, by hash; unknown hashes are absent.
     * @throws ModrinthUnavailable when identification could not be answered.
     */
    fun artifactResults(hashes: List<String>): Map<String, Result<Artifact>> {
        var outage: ModrinthUnavailable? = null
        fun dependency(id: String): JsonObject {
            http.cached("version/${component(id)}")?.let { return it.jsonObject }
            outage?.let { throw it }
            return runCatching { version(id) }.onFailure { if (it is ModrinthUnavailable) outage = it }.getOrThrow()
        }
        return identify(hashes).mapValues { (hash, version) -> runCatching { toArtifact(hash, version, ::dependency) } }
    }
    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.also { require(it.isString && it.content.isNotBlank()) }.content

    private fun JsonObject.strings(vararg names: String) {
        names.forEach { name -> this[name]?.let { require(it is JsonNull || it.jsonPrimitive.isString) } }
    }

    /** Check all consumed fields without fetching dependencies or writing a partial cache entry. */
    private fun validateVersion(version: JsonObject, hash: String? = null) {
        require("error" !in version)
        component(version.text("id"))
        component(version.text("project_id"))
        version.strings("version_number", "version_type", "date_published", "changelog")
        for (key in listOf("game_versions", "loaders")) {
            version.getValue(key).jsonArray.forEach { require(it.jsonPrimitive.isString) }
        }
        version.getValue("dependencies").jsonArray.forEach { entry ->
            val dependency = entry.jsonObject
            if (dependency.text("dependency_type") == "required") {
                require(dependency["project_id"]?.jsonPrimitive?.contentOrNull != null || dependency["version_id"]?.jsonPrimitive?.contentOrNull != null)
            }
            dependency.strings("project_id", "version_id")
            for (key in listOf("project_id", "version_id")) dependency[key]?.jsonPrimitive?.contentOrNull?.let(::component)
        }
        val digests = version.getValue("files").jsonArray.map { entry ->
            val file = entry.jsonObject
            file.text("filename")
            file.text("url")
            file["primary"]?.let { require(!it.jsonPrimitive.isString && it.jsonPrimitive.booleanOrNull != null) }
            val size = file.getValue("size").jsonPrimitive
            require(!size.isString && size.long >= 0)
            file.getValue("hashes").jsonObject.text("sha512").also { require(validHash(it)) }
        }
        require(digests.isNotEmpty() && (hash == null || hash in digests))
    }

    /** Reads one identified version into an [Artifact]. */
    private fun toArtifact(hash: String, v: JsonObject, lookup: (String) -> JsonObject = ::version): Artifact {
        val f = v.getValue("files").jsonArray.map { it.jsonObject }.first { it.getValue("hashes").jsonObject["sha512"]?.jsonPrimitive?.content == hash }
        val deps = v.getValue("dependencies").jsonArray.map { it.jsonObject }.mapNotNull { d ->
            val versionId = d["version_id"]?.jsonPrimitive?.contentOrNull
            val projectId = d["project_id"]?.jsonPrimitive?.contentOrNull ?: versionId?.let { lookup(it).getValue("project_id").jsonPrimitive.content }
            projectId?.let { Dependency(it, versionId, when(d["dependency_type"]?.jsonPrimitive?.content) { "required" -> DependencyKind.REQUIRED; "incompatible" -> DependencyKind.INCOMPATIBLE; "embedded" -> DependencyKind.EMBEDDED; else -> DependencyKind.OPTIONAL }) }
        }
        fun names(key: String) = v.getValue(key).jsonArray.map { it.jsonPrimitive.content }.toSet()
        return Artifact(v.getValue("project_id").jsonPrimitive.content, v.getValue("id").jsonPrimitive.content, f.getValue("filename").jsonPrimitive.content, hash,
            f.getValue("size").jsonPrimitive.long, f.getValue("url").jsonPrimitive.content,
            names("game_versions"), names("loaders"), Classification.UNKNOWN, deps, emptyList())
    }
}
