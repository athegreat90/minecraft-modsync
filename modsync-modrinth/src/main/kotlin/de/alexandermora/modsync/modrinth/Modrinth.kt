package de.alexandermora.modsync.modrinth

import java.net.URLEncoder
import de.alexandermora.modsync.domain.*
import de.alexandermora.modsync.protocol.*

import kotlinx.serialization.json.*
import java.io.IOException
import java.net.URI
import java.net.http.*
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder

/** Modrinth could not answer: rate limit, server error, network failure or timeout after retries, or an interrupt. Nothing is known. */
class ModrinthUnavailable(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

private const val HOUR = 3_600_000L
private const val UNKNOWN_TTL = 600_000L
private const val CACHE_LIMIT = 4096
private const val ATTEMPTS = 4
private const val MAX_WAIT_SECONDS = 60L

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
 * Redirects are never followed and responses are capped at 8 MiB. At most four requests run at once; 429, 5xx and I/O
 * failures are retried with jittered backoff and then reported as [ModrinthUnavailable]. When Modrinth reports no
 * remaining requests, later calls wait for the announced reset. Responses are cached for one hour; identification is
 * cached per hash, and hashes Modrinth does not know for ten minutes.
 *
 * @property endpoint Base URI of the Modrinth API, ending in a slash.
 */
class Modrinth(private val endpoint: URI = URI("https://api.modrinth.com/v2/")) {
    private val requests = LongAdder()
    private val failures = LongAdder()
    private val cacheHits = LongAdder()
    private val cacheMisses = LongAdder()
    /** HTTP client without redirect following. */
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()
    /** Parsed GET responses keyed by path, with their fetch time in epoch milliseconds. */
    private val cache = ConcurrentHashMap<String, Pair<Long, JsonElement>>()
    /** Identification results keyed by hash; a null version means Modrinth did not know the hash. */
    private val identities = ConcurrentHashMap<String, Pair<Long, JsonObject?>>()
    /** Limits requests in flight. */
    private val slots = Semaphore(4)
    /** No request is sent before this time, in epoch milliseconds. */
    private val resumeAt = AtomicLong()

    /** Counts since this client was created, for monitoring. */
    fun stats() = ModrinthStats(requests.sum(), failures.sum(), cacheHits.sum(), cacheMisses.sum())

    /**
     * Sends one request, retrying what may pass.
     *
     * @param path Path relative to the endpoint.
     * @param body JSON body for a POST, or null for a GET.
     * @return The parsed JSON response.
     * @throws ModrinthUnavailable when every attempt met a rate limit, server error or I/O failure, or the thread was
     * interrupted; the interrupt flag is kept.
     */
    private fun send(path: String, body: String? = null): JsonElement =
        try {
            retrying(path, body)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ModrinthUnavailable("Interrupted while asking Modrinth", error)
        }

    /** The attempts behind [send]. */
    private fun retrying(path: String, body: String?): JsonElement {
        var failure: Throwable? = null
        repeat(ATTEMPTS) { attempt ->
            var delay = 500L shl attempt
            try {
                requests.increment()
                val response = exchange(path, body)
                if (response.first !in 200..299) failures.increment()
                if (response.first != 429 && response.first < 500) {
                    check(response.first in 200..299) { "Modrinth HTTP ${response.first}" }
                    return wire.parseToJsonElement(response.second)
                }
                response.third?.let { delay = it * 1000 }
                failure = IOException("Modrinth HTTP ${response.first}")
            } catch (error: IOException) {
                failures.increment()
                failure = error
            }
            if (attempt < ATTEMPTS - 1) Thread.sleep(delay + kotlin.random.Random.nextLong(250))
        }
        throw ModrinthUnavailable("Modrinth temporarily unavailable", failure)
    }

    /** One HTTP exchange: status, body and the bounded `Retry-After` seconds, if any. */
    private fun exchange(path: String, body: String?): Triple<Int, String, Long?> {
        val wait = resumeAt.get() - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        val builder = HttpRequest.newBuilder(endpoint.resolve(path)).timeout(Duration.ofSeconds(30))
            .header("User-Agent", "Minecraft-ModSync/0.12.0 (self-hosted mod inventory)")
        if (body != null) builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
        slots.acquire()
        try {
            val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
            val text = response.body().use { stream -> val bytes = stream.readNBytes(8 * 1024 * 1024 + 1); require(bytes.size <= 8 * 1024 * 1024); bytes.toString(Charsets.UTF_8) }
            val headers = response.headers()
            fun seconds(name: String) = headers.firstValue(name).orElse("").toLongOrNull()?.coerceIn(1, MAX_WAIT_SECONDS)
            if (headers.firstValue("X-Ratelimit-Remaining").orElse("") == "0") {
                seconds("X-Ratelimit-Reset")?.let { resumeAt.set(System.currentTimeMillis() + it * 1000) }
            }
            return Triple(response.statusCode(), text, seconds("Retry-After"))
        } finally {
            slots.release()
        }
    }

    /** The cached response for a path, if it is at most one hour old. */
    private fun cached(path: String): JsonElement? = cache[path]?.takeIf { System.currentTimeMillis() - it.first < HOUR }?.second

    /** A GET answered from the cache for one hour. */
    private fun get(path: String): JsonElement {
        cached(path)?.let { return it }
        val parsed = send(path)
        if (cache.size >= CACHE_LIMIT) cache.clear()
        cache[path] = System.currentTimeMillis() to parsed
        return parsed
    }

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
        val now = System.currentTimeMillis()
        val known = mutableMapOf<String, JsonObject?>()
        val missing = hashes.distinct().filter { hash ->
            val cached = identities[hash]?.takeIf { now - it.first < if (it.second == null) UNKNOWN_TTL else HOUR }
            if (cached != null) known[hash] = cached.second
            cached == null
        }
        cacheHits.add(known.size.toLong())
        cacheMisses.add(missing.size.toLong())
        missing.chunked(100).forEach { batch ->
            val answer = send("version_files", buildJsonObject { put("algorithm", "sha512"); put("hashes", JsonArray(batch.map(::JsonPrimitive))) }.toString()).jsonObject
            if (identities.size >= CACHE_LIMIT) identities.clear()
            batch.forEach { hash -> val version = answer[hash]?.jsonObject; identities[hash] = System.currentTimeMillis() to version; known[hash] = version }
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
    fun version(id: String): JsonObject = get("version/${component(id)}").jsonObject
    /**
     * Reads a Modrinth project.
     *
     * The id is validated before it reaches the URL.
     *
     * @param id Project id or slug.
     * @return The project object.
     */
    fun project(id: String): JsonObject = get("project/${component(id)}").jsonObject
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
     * @return Matching versions, in the order Modrinth returns them.
     */
    fun compatibleVersions(project: String, minecraft: String, loader: String): List<JsonObject> =
        get("project/${component(project)}/version").jsonArray.map { it.jsonObject }.filter { v ->
            v.getValue("game_versions").jsonArray.any { it.jsonPrimitive.content == minecraft } && v.getValue("loaders").jsonArray.any { it.jsonPrimitive.content == loader }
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
        return get("search?query=${encode(query)}&limit=$limit&facets=${encode(facets)}").jsonObject.getValue("hits").jsonArray.map { it.jsonObject }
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
            cached("version/${component(id)}")?.let { return it.jsonObject }
            outage?.let { throw it }
            return runCatching { version(id) }.onFailure { if (it is ModrinthUnavailable) outage = it }.getOrThrow()
        }
        return identify(hashes).mapValues { (hash, version) -> runCatching { toArtifact(hash, version, ::dependency) } }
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
