package de.alexandermora.modsync.curseforge

import com.sun.net.httpserver.HttpServer
import de.alexandermora.modsync.domain.DependencyKind
import de.alexandermora.modsync.domain.ModEntry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Runs the client against a loopback stand-in for the CurseForge API; no live calls. */
class CurseForgeTest {
    private class Request(
        val line: String,
        val key: String?,
        val body: String
    )

    private val requests = mutableListOf<Request>()
    private var reply: (String) -> Pair<Int, String> = { 404 to "" }
    private lateinit var server: HttpServer
    private lateinit var curseForge: CurseForge

    @BeforeEach
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val uri = exchange.requestURI.toString()
            val body = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            requests += Request("${exchange.requestMethod} $uri", exchange.requestHeaders.getFirst("x-api-key"), body)
            val (status, text) = reply(uri)
            if (status == 429 || status == 503) exchange.responseHeaders.add("Retry-After", "1")
            val bytes = text.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        curseForge = CurseForge("test-key", URI("http://127.0.0.1:${server.address.port}/v1/"))
    }

    @AfterEach
    fun stop() = server.stop(0)

    private val sha1 = "a".repeat(40)
    private val entry = ModEntry("local.jar", "b".repeat(128), 100, sha1 = sha1, curseForgeFingerprint = 3376380438L)

    /** A file object as CurseForge returns it. */
    private fun file(
        id: Long = 11,
        modId: Long = 238222,
        length: Long = 100,
        hash: String = sha1.uppercase(),
        algo: Int = 1,
        status: Int = 4,
        fingerprint: Long = 3376380438L,
        fileName: String = "jei-1.0.jar"
    ) = """{"id":$id,"gameId":432,"modId":$modId,"fileName":"$fileName","fileLength":$length,"fileStatus":$status,
        "fileFingerprint":$fingerprint,"hashes":[{"value":"$hash","algo":$algo}],"gameVersions":["1.21.1","NeoForge","Client"],
        "dependencies":[{"modId":1,"relationType":3},{"modId":2,"relationType":2},{"modId":3,"relationType":5},
        {"modId":4,"relationType":1},{"modId":5,"relationType":6},{"modId":6,"relationType":4}]}"""

    /** Answers fingerprint requests with the given files and describes their projects. */
    private fun knows(
        vararg files: String,
        website: String = "https://www.curseforge.com/minecraft/mc-mods/jei"
    ) {
        reply = { uri ->
            when {
                uri == "/v1/fingerprints/432" -> {
                    200 to """{"data":{"isCacheBuilt":true,"exactMatches":[${files.joinToString { """{"id":1,"file":$it}""" }}]}}"""
                }

                uri == "/v1/mods" -> {
                    200 to """{"data":[{"id":238222,"links":{"websiteUrl":"$website"}},{"id":999,"links":null}]}"""
                }

                else -> {
                    404 to ""
                }
            }
        }
    }

    @Test
    fun identifiesAVerifiedFileWithoutADownloadUrl() {
        knows(file())
        val artifact = curseForge.identify(listOf(entry)).getValue(entry.sha512).single()
        assertEquals("curseforge:238222", artifact.projectId)
        assertEquals("curseforge:11", artifact.versionId)
        assertEquals("jei-1.0.jar", artifact.fileName)
        assertEquals(entry.sha512, artifact.sha512)
        assertNull(artifact.url)
        assertEquals("https://www.curseforge.com/minecraft/mc-mods/jei/files/11", artifact.pageUrl)
        assertEquals(setOf("1.21.1"), artifact.minecraftVersions)
        assertEquals(setOf("neoforge"), artifact.loaders)
        assertEquals(
            listOf(
                DependencyKind.REQUIRED,
                DependencyKind.OPTIONAL,
                DependencyKind.INCOMPATIBLE,
                DependencyKind.EMBEDDED,
                DependencyKind.EMBEDDED,
                DependencyKind.OPTIONAL
            ),
            artifact.dependencies.map { it.kind }
        )
        assertEquals("curseforge:1", artifact.dependencies.first().projectId)
        assertTrue(requests.all { it.key == "test-key" })
        assertTrue(requests.first().body.contains("3376380438"))
    }

    @Test
    fun aMatchingFingerprintAloneIsNotTrusted() {
        listOf(file(length = 99), file(hash = "c".repeat(40)), file(algo = 2), file(status = 6), file(status = 5), file(fingerprint = 7)).forEach {
            knows(it)
            val fresh = CurseForge("test-key", URI("http://127.0.0.1:${server.address.port}/v1/"))
            assertEquals(emptyMap(), fresh.identify(listOf(entry)))
        }
    }

    @Test
    fun twoProjectsWithTheSameFileAreBothReportedAndReuploadsKeepTheNewest() {
        knows(file(id = 11), file(id = 12), file(id = 13, modId = 999, fileName = "../evil.jar"))
        val artifacts = curseForge.identify(listOf(entry)).getValue(entry.sha512)
        assertEquals(listOf("curseforge:12", "curseforge:13"), artifacts.map { it.versionId }.sorted())
        val other = artifacts.single { it.projectId == "curseforge:999" }
        assertEquals("local.jar", other.fileName)
        assertNull(other.pageUrl)
    }

    @Test
    fun linksOutsideTheOfficialSiteAreDropped() {
        knows(file(), website = "https://evil.example/jei")
        assertNull(
            curseForge
                .identify(listOf(entry))
                .getValue(entry.sha512)
                .single()
                .pageUrl
        )
    }

    @Test
    fun answersAreCachedIncludingUnknownFiles() {
        knows(file())
        val unknown = entry.copy(sha512 = "d".repeat(128), sha1 = "e".repeat(40))
        repeat(2) { assertEquals(setOf(entry.sha512), curseForge.identify(listOf(entry, unknown)).keys) }
        assertEquals(2, requests.size)
        assertEquals(CurseForgeStats(2, 0, 2, 2), curseForge.stats())
    }

    @Test
    fun entriesFromOldAgentsAreNotAskedFor() {
        assertEquals(emptyMap(), curseForge.identify(listOf(entry.copy(sha1 = null), entry.copy(curseForgeFingerprint = null))))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aRefusedKeyIsNotAMissingFileAndNeverLeaks() {
        listOf(401, 403).forEach { code ->
            reply = { code to "" }
            val error = assertFailsWith<CurseForgeUnavailable> { curseForge.identify(listOf(entry)) }
            assertEquals("CurseForge rejected the API key", error.message)
            assertEquals(CurseForgeStatus.UNAUTHORIZED, curseForge.status)
        }
        knows(file())
        assertEquals(1, curseForge.identify(listOf(entry)).size)
        assertEquals(CurseForgeStatus.OK, curseForge.status)
    }

    @Test
    fun outagesAndRateLimitsAreToldApartAndNotCached() {
        reply = { 503 to "" }
        assertFailsWith<CurseForgeUnavailable> { curseForge.identify(listOf(entry)) }
        assertEquals(CurseForgeStatus.UNAVAILABLE, curseForge.status)
        reply = { 429 to "" }
        assertFailsWith<CurseForgeUnavailable> { curseForge.identify(listOf(entry)) }
        assertEquals(CurseForgeStatus.RATE_LIMITED, curseForge.status)
        knows(file())
        assertEquals(1, curseForge.identify(listOf(entry)).size)
    }

    @Test
    fun anUnbuiltFingerprintIndexOrABadRequestIsAnOutage() {
        reply = { 200 to """{"data":{"isCacheBuilt":false,"exactMatches":[]}}""" }
        assertFailsWith<CurseForgeUnavailable> { curseForge.identify(listOf(entry)) }
        reply = { 400 to "" }
        assertFailsWith<CurseForgeUnavailable> { curseForge.identify(listOf(entry)) }
    }

    @Test
    fun listsEveryPageOfCompatibleFiles() {
        reply = { uri ->
            val count = if (uri.contains("index=0&")) 50 else 3
            200 to """{"data":[${List(count) { """{"id":$it}""" }.joinToString()}]}"""
        }
        assertEquals(53, curseForge.compatibleFiles(238222, "1.21.1", "NeoForge").size)
        assertEquals("GET /v1/mods/238222/files?gameVersion=1.21.1&modLoaderType=6&index=0&pageSize=50", requests.first().line)
        assertEquals(2, requests.size)
    }

    @Test
    fun freshBypassesTheCacheForCompatibleFiles() {
        reply = { 200 to """{"data":[]}""" }
        curseForge.compatibleFiles(1, "1.21.1", "neoforge")
        curseForge.compatibleFiles(1, "1.21.1", "neoforge")
        assertEquals(1, requests.size)

        curseForge.compatibleFiles(1, "1.21.1", "neoforge", fresh = true)

        assertEquals(2, requests.size)
    }

    @Test
    fun paginationStopsAtTheApiLimit() {
        reply = { 200 to """{"data":[${List(50) { """{"id":$it}""" }.joinToString()}]}""" }
        assertEquals(10_000, curseForge.compatibleFiles(1, "1.21.1", "neoforge").size)
        assertEquals(200, requests.size)
    }

    @Test
    fun noCompatibleFileIsAnEmptyList() {
        reply = { 200 to """{"data":[]}""" }
        assertTrue(curseForge.compatibleFiles(1, "1.21.1", "neoforge").isEmpty())
        assertFailsWith<IllegalArgumentException> { curseForge.compatibleFiles(1, "1.21.1", "rift") }
    }

    @Test
    fun readsChangelogsWhereThereAreAny() {
        reply = { uri ->
            when {
                uri.startsWith("/v1/mods/1/files/2/") -> 200 to """{"data":"<p>Fixed</p>"}"""
                uri.startsWith("/v1/mods/1/files/3/") -> 200 to """{"data":""}"""
                else -> 404 to ""
            }
        }
        assertEquals("<p>Fixed</p>", curseForge.changelog(1, 2))
        assertNull(curseForge.changelog(1, 3))
        assertNull(curseForge.changelog(1, 4))
    }

    @Test
    fun searchesMinecraftModsForOneTargetMostPopularFirst() {
        reply = { 200 to """{"data":[{"id":238222,"slug":"jei"}]}""" }
        assertEquals(1, curseForge.search("just enough", "1.21.1", "neoforge", 5).size)
        assertEquals(
            "GET /v1/mods/search?gameId=432&classId=6&gameVersion=1.21.1&modLoaderType=6&searchFilter=just+enough&pageSize=5" +
                "&sortField=2&sortOrder=desc",
            requests.single().line
        )
    }

    @Test
    fun invalidKeysAreRejectedWithoutEchoingThem() {
        listOf("", "two words", "line\nbreak").forEach {
            val error = assertFailsWith<IllegalArgumentException> { CurseForge(it) }
            assertEquals("The CurseForge API key is empty or contains invalid characters", error.message)
        }
    }

    /** A malformed file page must not outlive the fault. */
    @Test
    fun malformedPageIsNotCached() {
        reply = { 200 to """{"data":[{"id":1,"dependencies":[{}]}]}""" }
        assertFailsWith<CurseForgeUnavailable> { curseForge.compatibleFiles(1, "1.21.1", "neoforge") }
        reply = { 200 to """{"data":[${file()}]}""" }
        assertEquals(1, curseForge.compatibleFiles(1, "1.21.1", "neoforge").size)
        assertEquals(2, requests.size)
    }

    /** A broken match is not a cacheable negative fingerprint. */
    @Test
    fun malformedFingerprintIsRetried() {
        reply = { 200 to """{"data":{"exactMatches":[{"file":{}}]}}""" }
        assertFailsWith<CurseForgeUnavailable> { curseForge.identify(listOf(entry)) }
        knows(file())
        assertEquals(1, curseForge.identify(listOf(entry)).size)
    }
}
