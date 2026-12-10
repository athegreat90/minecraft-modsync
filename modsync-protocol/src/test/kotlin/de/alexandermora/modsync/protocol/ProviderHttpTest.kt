package de.alexandermora.modsync.protocol

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProviderHttpTest {
    /** Replies to hand out in order; the last one repeats. */
    private class Scripted(
        val status: Int,
        val body: String = """{"ok":true}""",
        val headers: Map<String, String> = emptyMap()
    )

    private val replies = ArrayDeque<Scripted>()
    private val seen = mutableListOf<Pair<String, String?>>()
    private lateinit var server: HttpServer
    private lateinit var http: ProviderHttp

    @BeforeEach
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            seen += "${exchange.requestMethod} ${exchange.requestURI.path}" to exchange.requestHeaders.getFirst("x-api-key")
            val reply = if (replies.size > 1) replies.removeFirst() else replies.first()
            reply.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            val bytes = reply.body.toByteArray()
            exchange.sendResponseHeaders(reply.status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        http = ProviderHttp("Test", URI("http://127.0.0.1:${server.address.port}/"), mapOf("x-api-key" to "secret-key"), ::ProviderUnavailable)
    }

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    fun successfulGetsAreCachedAndSendTheHeaders() {
        replies += Scripted(200)
        assertNull(http.cached("thing"))
        assertEquals(http.get("thing"), http.get("thing"))
        assertNotNull(http.cached("thing"))
        assertEquals(listOf<Pair<String, String?>>("GET /thing" to "secret-key"), seen)
        assertEquals(ProviderHttpStats(1, 0), http.stats())
    }

    @Test
    fun retriesRateLimitsAndServerErrors() {
        replies += Scripted(429, headers = mapOf("Retry-After" to "1"))
        replies += Scripted(503, headers = mapOf("Retry-After" to "1"))
        replies += Scripted(200)
        http.send("thing", "{}")
        assertEquals(List(3) { "POST /thing" }, seen.map { it.first })
        assertEquals(ProviderHttpStats(3, 2), http.stats())
    }

    @Test
    fun anOutageIsReportedAndNeverCached() {
        replies += Scripted(503, headers = mapOf("Retry-After" to "1"))
        assertFailsWith<ProviderUnavailable> { http.get("thing") }
        assertEquals(4, seen.size)
        assertNull(http.cached("thing"))
    }

    @Test
    fun otherErrorStatusesFailAtOnceWithoutLeakingHeaders() {
        replies += Scripted(401)
        val error = assertFailsWith<ProviderHttpError> { http.get("thing") }
        assertEquals(401, error.status)
        assertEquals("Test HTTP 401", error.message)
        assertEquals(1, seen.size)
    }

    @Test
    fun redirectsAreNotFollowed() {
        replies += Scripted(302, headers = mapOf("Location" to "/elsewhere"))
        assertEquals(302, assertFailsWith<ProviderHttpError> { http.get("thing") }.status)
        assertEquals(1, seen.size)
    }

    @Test
    fun anExhaustedRateLimitDelaysTheNextRequest() {
        replies += Scripted(200, headers = mapOf("X-Ratelimit-Remaining" to "0", "X-Ratelimit-Reset" to "1"))
        http.send("first")
        val started = System.currentTimeMillis()
        http.send("second")
        assertTrue(System.currentTimeMillis() - started >= 800)
    }

    @Test
    fun anInterruptIsAnOutageAndKeepsTheFlag() {
        replies += Scripted(200)
        Thread.currentThread().interrupt()
        try {
            assertFailsWith<ProviderUnavailable> { http.send("thing") }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun missingAnswersCanExpireSoonerAndAFullCacheIsEmptied() {
        val cache = TtlCache<String>(foundMillis = 60_000, missingMillis = 0, limit = 2)
        cache.put("a", "1")
        cache.put("b", null)
        assertEquals("1", cache["a"]?.value)
        assertNull(cache["b"])
        cache.put("c", "3")
        assertNull(cache["a"])
        assertEquals("3", cache["c"]?.value)
    }
}
