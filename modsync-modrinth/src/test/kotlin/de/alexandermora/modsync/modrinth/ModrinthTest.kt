package de.alexandermora.modsync.modrinth

import com.sun.net.httpserver.HttpServer
import de.alexandermora.modsync.domain.ProviderEnvironment
import de.alexandermora.modsync.domain.SideSupport
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

class ModrinthTest {
    @Volatile private var overrideBody: String? = null
    private lateinit var server: HttpServer
    private val requests = CopyOnWriteArrayList<Triple<String, String?, String>>()
    private val queries = CopyOnWriteArrayList<String>()

    private fun validVersion(id: String, project: String, hash: String, dependency: String = "") =
        """{"id":"$id","project_id":"$project","game_versions":["1.21.1"],"loaders":["neoforge"],"dependencies":[$dependency],
        "files":[{"primary":true,"filename":"p.jar","size":1,"url":"https://cdn.modrinth.com/p.jar","hashes":{"sha512":"$hash"}}]}"""

    @BeforeTest
    fun startServer() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            requests += Triple(exchange.requestMethod + " " + exchange.requestURI.path, exchange.requestHeaders.getFirst("User-Agent"), body)
            exchange.requestURI.rawQuery?.let { queries += it }
            val path = exchange.requestURI.path
            val answer =
                (
                    overrideBody ?: if (path.endsWith("version_files")) {
                        "{}"
                    } else if (path.endsWith("search")) {
                        """{"hits":[]}"""
                    } else if (path.endsWith("/version")) {
                        "[]"
                    } else if (path.endsWith("/version/abc")) {
                        validVersion("abc", "p", "a".repeat(128))
                    } else if (path.endsWith("/sided")) {
                        """{"id":"sided","client_side":"required","server_side":"optional"}"""
                    } else if (path.endsWith("/odd")) {
                        """{"id":"odd","client_side":"surprise","server_side":"unsupported"}"""
                    } else {
                        """{"id":"abc"}"""
                    }
                ).toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        server.start()
    }

    @AfterTest
    fun stopServer() = server.stop(0)

    private fun client() = Modrinth(URI("http://127.0.0.1:${server.address.port}/"))

    /** A search asks only for mods of the server's loader and Minecraft version. */
    @Test fun `search filters by project type loader and version`() {
        assertTrue(client().search("my mod", "1.21.1", "neoforge", 5).isEmpty())
        val query = java.net.URLDecoder.decode(queries.single(), Charsets.UTF_8)
        assertEquals("""query=my mod&limit=5&facets=[["project_type:mod"],["categories:neoforge"],["versions:1.21.1"]]""", query)
    }

    /** Every API call identifies this component and version, for GETs and POSTs alike. */
    @Test fun `requests carry the component user agent`() {
        val modrinth = client()
        assertEquals("abc", modrinth.version("abc")["id"]?.jsonPrimitive?.content)
        assertTrue(modrinth.identify(listOf("a".repeat(128))).isEmpty())
        assertEquals(listOf("GET /version/abc", "POST /version_files"), requests.map { it.first })
        assertTrue(requests.all { it.second == "Minecraft-ModSync/0.22.6 (self-hosted mod inventory)" })
        assertTrue(requests.last().third.contains("sha512"))
    }

    /** A forced check asks Modrinth again although the answer is cached. */
    @Test fun `fresh bypasses the cache for compatible versions`() {
        val modrinth = client()
        modrinth.compatibleVersions("abc", "1.21.1", "neoforge")
        modrinth.compatibleVersions("abc", "1.21.1", "neoforge")
        assertEquals(1, requests.size)

        modrinth.compatibleVersions("abc", "1.21.1", "neoforge", fresh = true)

        assertEquals(2, requests.size)
    }

    /** A repeated call is answered from the cache without another request. */
    @Test fun `identical calls are cached`() {
        val modrinth = client()
        modrinth.project("abc")
        modrinth.project("abc")
        assertEquals(1, requests.size)
    }

    /** A project's declared sides are read, a wording this code does not know is unknown, and a project declaring none gives null. */
    @Test fun `a project environment is read from its declared sides`() {
        val modrinth = client()
        assertEquals(ProviderEnvironment(SideSupport.REQUIRED, SideSupport.OPTIONAL), modrinth.environment("sided"))
        assertEquals(ProviderEnvironment(SideSupport.UNKNOWN, SideSupport.UNSUPPORTED), modrinth.environment("odd"))
        assertNull(modrinth.environment("abc"))
    }

    /** Hashes are cached one by one, so another selection of known and unknown ones asks nothing again. */
    @Test fun `identification is cached per hash including unknown ones`() {
        val modrinth = client()
        assertTrue(modrinth.identify(listOf("a".repeat(128), "b".repeat(128))).isEmpty())
        assertTrue(modrinth.identify(listOf("b".repeat(128))).isEmpty())
        assertEquals(1, requests.size)
    }

    /** Requests, failed attempts and identification cache use are counted. */
    @Test fun `requests and cache use are counted`() {
        val modrinth = client()
        modrinth.identify(listOf("a".repeat(128)))
        modrinth.identify(listOf("a".repeat(128), "b".repeat(128)))
        assertEquals(ModrinthStats(requests = 2, failures = 0, cacheHits = 1, cacheMisses = 2), modrinth.stats())

        val unreachable = Modrinth(URI("http://127.0.0.1:1/"))
        assertFailsWith<ModrinthUnavailable> { unreachable.identify(listOf("a".repeat(128))) }
        assertEquals(ModrinthStats(requests = 4, failures = 4, cacheHits = 0, cacheMisses = 1), unreachable.stats())
    }

    @Test fun `many hashes are sent in batches of one hundred`() {
        client().identify((0 until 150).map { it.toString(16).padStart(128, '0') })
        assertEquals(2, requests.size)
    }

    /** An outage is its own failure, never an empty answer. */
    @Test fun `server errors and rate limits are reported as unavailable`() {
        listOf(503, 429).forEach { status ->
            val failing = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            failing.createContext("/") { exchange ->
                exchange.responseHeaders.add("Retry-After", "1")
                exchange.sendResponseHeaders(status, -1)
                exchange.close()
            }
            failing.start()
            try {
                assertFailsWith<ModrinthUnavailable> { Modrinth(URI("http://127.0.0.1:${failing.address.port}/")).identify(listOf("a".repeat(128))) }
            } finally {
                failing.stop(0)
            }
        }
    }

    @Test fun `an unreachable server is reported as unavailable`() {
        assertFailsWith<ModrinthUnavailable> { Modrinth(URI("http://127.0.0.1:1/")).identify(listOf("a".repeat(128))) }
    }

    /** Interruption means no answer was obtained; the flag is kept so the owner can still stop. */
    @Test fun `an interrupted call is reported as unavailable and keeps the interrupt`() {
        val modrinth = client()
        Thread.currentThread().interrupt()
        try {
            assertFailsWith<ModrinthUnavailable> { modrinth.identify(listOf("a".repeat(128))) }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    /** Once a dependency lookup meets an outage, files that would need another request fail without asking. */
    @Test fun `a dependency outage stops further lookups but keeps files that need none`() {
        val (down, other, cached, plain) = listOf("a", "b", "c", "d").map { it.repeat(128) }

        fun entry(hash: String, dependency: String?) =
            """"$hash":{"id":"v","project_id":"p","game_versions":[],"loaders":[],"dependencies":[""" +
                (dependency?.let { """{"version_id":"$it","dependency_type":"required"}""" } ?: "") +
                """],"files":[{"filename":"f.jar","size":1,"url":"https://cdn.modrinth.com/f.jar","hashes":{"sha512":"$hash"}}]}"""
        val identified = "{" + listOf(entry(down, "down"), entry(other, "other"), entry(cached, "known"), entry(plain, null)).joinToString(",") + "}"
        val asked = CopyOnWriteArrayList<String>()
        val partial = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        partial.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            asked += path
            val (status, text) =
                when {
                    path.endsWith("version_files") -> 200 to identified
                    path.endsWith("known") -> 200 to validVersion("known", "library", cached)
                    else -> 503 to "{}"
                }
            val bytes = text.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        partial.start()
        try {
            val modrinth = Modrinth(URI("http://127.0.0.1:${partial.address.port}/"))
            modrinth.version("known")
            val results = modrinth.artifactResults(listOf(down, other, cached, plain))
            assertIs<ModrinthUnavailable>(results.getValue(down).exceptionOrNull())
            assertIs<ModrinthUnavailable>(results.getValue(other).exceptionOrNull())
            assertEquals(
                "library",
                results
                    .getValue(cached)
                    .getOrThrow()
                    .dependencies
                    .single()
                    .projectId
            )
            assertTrue(results.getValue(plain).isSuccess)
            assertEquals(0, asked.count { it.endsWith("other") })
        } finally {
            partial.stop(0)
        }
    }

    @Test fun `invalid hashes are rejected before any request`() {
        assertFailsWith<IllegalArgumentException> { Modrinth().identify(listOf("ABC")) }
    }

    @Test fun `identifiers cannot alter the request path`() {
        val client = Modrinth()
        listOf("../admin", "a/b", "", "a b").forEach {
            assertFailsWith<IllegalArgumentException> { client.version(it) }
            assertFailsWith<IllegalArgumentException> { client.project(it) }
            assertFailsWith<IllegalArgumentException> { client.compatibleVersions(it, "1.21.1", "neoforge") }
        }
    }

    /** A lost required edge must not survive restoration of the same version. */
    @Test fun missingRequiredTargetDoesNotPoisonIdentification() {
        val api = client()
        val hash = "a".repeat(128)

        fun response(target: String) = """{"$hash":${validVersion("v", "p", hash, """{"dependency_type":"required","project_id":$target}""")}}"""
        overrideBody = response("null")
        assertFailsWith<ModrinthUnavailable> { api.artifacts(listOf(hash)) }
        overrideBody = response(""""lib"""")
        val artifact = api.artifacts(listOf(hash)).getValue(hash)
        assertEquals("lib", artifact.dependencies.single().projectId)
        assertEquals(2, requests.size)
    }

    /** A bad entry invalidates the batch, including apparent omissions. */
    @Test fun malformedIdentificationsAreNotCached() {
        val hashes = listOf("a".repeat(128), "b".repeat(128))
        for (body in listOf("""{"error":"unavailable"}""", """{"${hashes.last()}":{}}""", "not-json")) {
            val api = client()
            overrideBody = body
            assertFailsWith<ModrinthUnavailable> { api.identify(hashes) }
            overrideBody = null
            assertTrue(api.identify(hashes).isEmpty())
            assertEquals(requests[requests.lastIndex - 1].third, requests.last().third)
            assertEquals(2, api.stats().requests)
        }
    }

    /** Decoding errors belong to the upstream, unlike invalid path components. */
    @Test fun malformedFieldsDoNotPoisonGetCache() {
        val api = client()

        fun recover(body: String, restored: String? = null, read: () -> Unit) {
            overrideBody = body
            val error = assertFailsWith<ModrinthUnavailable> { read() }
            assertIs<de.alexandermora.modsync.protocol.ProviderDecodingError>(error.cause)
            overrideBody = restored
            read()
        }
        recover("[{}]") { api.compatibleVersions("a", "m", "l") }
        recover("""[{"game_versions":[{}],"loaders":[]}]""") { api.compatibleVersions("b", "m", "l") }
        recover("""{"id":"sided","client_side":[]}""") { api.environment("sided") }
        recover("""{"id":"other","slug":"wrong"}""", """{"id":"p","slug":"abc"}""") { api.environment("abc") }
        recover("""{"hits":[{"slug":{}}]}""", """{"hits":[{"slug":"abc","title":"A"}]}""") { api.search("x", "m", "l", 1) }
        recover("""{"project_id":false}""") { api.version("abc") }
        assertFailsWith<IllegalArgumentException> { api.project("../bad") }
        assertEquals(12, requests.size)
    }
}
