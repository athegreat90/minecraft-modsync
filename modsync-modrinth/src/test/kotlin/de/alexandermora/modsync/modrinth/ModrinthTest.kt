package de.alexandermora.modsync.modrinth

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

class ModrinthTest {
    private lateinit var server: HttpServer
    private val requests = CopyOnWriteArrayList<Triple<String, String?, String>>()

    @BeforeTest
    fun startServer() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            requests += Triple(exchange.requestMethod + " " + exchange.requestURI.path, exchange.requestHeaders.getFirst("User-Agent"), body)
            val answer = (if (exchange.requestURI.path.endsWith("version_files")) "{}" else """{"id":"abc"}""").toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        server.start()
    }

    @AfterTest
    fun stopServer() = server.stop(0)

    private fun client() = Modrinth(URI("http://127.0.0.1:${server.address.port}/"))

    /** Every API call identifies this component and version, for GETs and POSTs alike. */
    @Test fun `requests carry the component user agent`() {
        val modrinth = client()
        assertEquals("abc", modrinth.version("abc")["id"]?.jsonPrimitive?.content)
        assertTrue(modrinth.identify(listOf("a".repeat(128))).isEmpty())
        assertEquals(listOf("GET /version/abc", "POST /version_files"), requests.map { it.first })
        assertTrue(requests.all { it.second == "Minecraft-ModSync/0.8.0 (self-hosted mod inventory)" })
        assertTrue(requests.last().third.contains("sha512"))
    }

    /** A repeated call is answered from the cache without another request. */
    @Test fun `identical calls are cached`() {
        val modrinth = client()
        modrinth.project("abc")
        modrinth.project("abc")
        assertEquals(1, requests.size)
    }

    /** Hashes are cached one by one, so another selection of known and unknown ones asks nothing again. */
    @Test fun `identification is cached per hash including unknown ones`() {
        val modrinth = client()
        assertTrue(modrinth.identify(listOf("a".repeat(128), "b".repeat(128))).isEmpty())
        assertTrue(modrinth.identify(listOf("b".repeat(128))).isEmpty())
        assertEquals(1, requests.size)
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
}
