package de.alexandermora.modsync.protocol

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Timeout(30)
class ProviderHttpTest {
    /** Replies to hand out in order; the last one repeats. */
    private class Scripted(
        val status: Int,
        val body: String = """{"ok":true}""",
        val headers: Map<String, String> = emptyMap()
    )

    private val replies = ArrayDeque<Scripted>()
    private val seen = CopyOnWriteArrayList<Pair<String, String?>>()
    private val arrivals = ConcurrentLinkedQueue<Pair<String, Long>>()

    /** Runs the server's handlers, so a stalled one blocks nothing else, and the client calls of a test. */
    private val pool: ExecutorService = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private lateinit var server: HttpServer
    private lateinit var http: ProviderHttp

    @BeforeEach
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = pool
        serve("/", ::scripted)
        server.start()
        http = ProviderHttp("Test", URI("http://127.0.0.1:${server.address.port}/"), mapOf("x-api-key" to "secret-key"), ::ProviderUnavailable)
    }

    private fun scripted(exchange: HttpExchange) {
        seen += "${exchange.requestMethod} ${exchange.requestURI.path}" to exchange.requestHeaders.getFirst("x-api-key")
        val reply = synchronized(replies) { if (replies.size > 1) replies.removeFirst() else replies.first() }
        exchange.reply(reply.status, reply.headers, reply.body)
    }

    @AfterEach
    fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }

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

    @Test
    fun theRateLimitedConstructorKeepsItsStringSignature() {
        val error = ProviderRateLimited::class.java.getConstructor(String::class.java).newInstance("limited")
        assertEquals("limited", error.message)
        assertNull(error.retryAfterSeconds)
        assertTrue(IOException::class.java.isInstance(error))
    }

    /** The delay of a retryable status is taken from its headers, even while its body never arrives. */
    @ParameterizedTest
    @ValueSource(ints = [429, 503])
    fun aRetryDelayIsKeptWhileTheErrorBodyStalls(status: Int) {
        val stall = CountDownLatch(1)
        val sentAt = AtomicLong()
        val first = AtomicBoolean(true)
        serve("/thing") { exchange ->
            if (first.getAndSet(false)) {
                exchange.responseHeaders.add("Retry-After", "1")
                sentAt.set(System.nanoTime())
                exchange.sendResponseHeaders(status, 0)
                exchange.responseBody.flush()
                stall.await(STALL_SECONDS, TimeUnit.SECONDS)
            } else {
                exchange.reply(200)
            }
        }
        try {
            // The call must recover while the first body is still stalled.
            assertEquals(wire.parseToJsonElement(OK_BODY), pool.submit<JsonElement> { http.send("thing") }.await())
            val times = arrivalsOf("/thing")
            assertEquals(2, times.size)
            assertTrue(times[1] >= sentAt.get() + ms(1000))
            assertEquals(ProviderHttpStats(2, 1), http.stats())
        } finally {
            stall.countDown()
        }
    }

    /** The first two cases are a plain longest reset and a shorter `Retry-After`; the last has the longest `Retry-After`. */
    @ParameterizedTest
    @CsvSource("3, 1, 0", "3, 1, 2", "2, 1, 3")
    fun theLongestCooldownWins(
        longest: Long,
        shorter: Long,
        retryAfter: Long
    ) {
        replies += Scripted(200)
        val a = Held("a", 200, exhausted(longest))
        val b =
            if (retryAfter == 0L) {
                Held("b", 200, exhausted(shorter))
            } else {
                Held("b", 429, exhausted(shorter) + ("Retry-After" to "$retryAfter"))
            }
        a.release()
        a.future.await()
        b.release()
        b.future.await()
        if (retryAfter == 0L) http.send("c")
        val times = arrivalsOf(if (retryAfter == 0L) "/c" else "/b")
        assertEquals(if (retryAfter == 0L) 1 else 2, times.size)
        assertTrue(times.last() >= a.sentAt + TimeUnit.SECONDS.toNanos(longest))
        assertTrue(times.last() >= b.sentAt + TimeUnit.SECONDS.toNanos(retryAfter))
    }

    @Test
    fun aQueuedRequestRechecksTheCooldownAnnouncedMeanwhile() {
        replies += Scripted(200)
        val slots = fillSlots(exhausted(2))
        val (_, outcome) = queuedCall()
        slots.first().release()
        assertNull(outcome.await().first)
        slots.forEach { it.future.await() }
        assertTrue(arrivalsOf("/fifth").single() >= slots.minOf { it.sentAt } + ms(2000))
    }

    @Test
    fun anInterruptedQueuedRequestIsNotCounted() {
        val slots = fillSlots(emptyMap())
        val (thread, outcome) = queuedCall()
        thread.interrupt()
        val (error, interrupted) = outcome.await()
        assertIs<ProviderUnavailable>(error)
        assertTrue(interrupted)
        slots.first().release()
        slots.forEach { it.future.await() }
        assertEquals(ProviderHttpStats(4, 0), http.stats())
        assertTrue(arrivalsOf("/fifth").isEmpty())
    }

    private fun exhausted(reset: Long) = mapOf("X-Ratelimit-Remaining" to "0", "X-Ratelimit-Reset" to "$reset")

    /** Server-side arrival times of [path] in nanoseconds, oldest first. */
    private fun arrivalsOf(path: String) = arrivals.filter { it.first == path }.map { it.second }

    /** Serves [path] and the longer paths below it with [handler]; a longer registered path wins over the root. */
    private fun serve(
        path: String,
        handler: (HttpExchange) -> Unit
    ) {
        server.createContext(path) { exchange ->
            arrivals += exchange.requestURI.path to System.nanoTime()
            try {
                handler(exchange)
            } catch (_: IOException) {
                // The client may hang up on purpose, for example after an oversized body.
            } finally {
                exchange.close()
            }
        }
    }

    /**
     * A call to [path] whose first request is held at the server until [gate] opens, then answered with [status] and
     * [headers]. A later request to the path is answered at once with 200. Returns once the request is held.
     */
    private inner class Held(
        path: String,
        status: Int,
        headers: Map<String, String>,
        val gate: CountDownLatch = CountDownLatch(1)
    ) {
        /** When the held answer was sent. */
        @Volatile
        var sentAt = 0L
        val future: Future<JsonElement>

        init {
            val first = AtomicBoolean(true)
            val arrived = CountDownLatch(1)
            serve("/$path") { exchange ->
                if (first.getAndSet(false)) {
                    arrived.countDown()
                    gate.await(STALL_SECONDS, TimeUnit.SECONDS)
                    sentAt = System.nanoTime()
                    exchange.reply(status, headers)
                } else {
                    exchange.reply(200)
                }
            }
            future = pool.submit<JsonElement> { http.send(path) }
            assertTrue(arrived.await(AWAIT_SECONDS, TimeUnit.SECONDS), "The request never arrived")
        }

        fun release() = gate.countDown()
    }

    /** Holds one request per slot at the server behind one shared gate. */
    private fun fillSlots(headers: Map<String, String>): List<Held> {
        val gate = CountDownLatch(1)
        return List(SLOTS) { Held("slot$it", 200, headers, gate) }
    }

    /** Starts a call that has to queue for a slot, and returns once it is parked there. */
    private fun queuedCall(): Pair<Thread, FutureTask<Pair<Throwable?, Boolean>>> {
        val outcome =
            FutureTask(Callable { runCatching { http.send("fifth") }.exceptionOrNull() to Thread.currentThread().isInterrupted })
        val thread = thread(isDaemon = true) { outcome.run() }
        while (thread.state != Thread.State.WAITING) Thread.sleep(POLL_MILLIS)
        return thread to outcome
    }

    /** Malformed metadata must neither leak parser details nor populate the GET cache. */
    @Test
    fun decodingFailuresAreSanitized() {
        for (error in listOf(IllegalArgumentException("private"), NoSuchElementException("private"), IllegalStateException("private"))) {
            replies += Scripted(200)
            assertIs<ProviderDecodingError>(assertFailsWith<ProviderUnavailable> { http.checked("data") { throw error } }.cause)
            assertNull(http.cached("data"))
        }
    }

    /** A refused request stays refused even when the error body exceeds the byte limit. */
    @Test
    fun oversizedRefusalRetainsStatus() {
        replies += Scripted(404, "x".repeat(OVERSIZED_BYTES))
        assertEquals(404, assertFailsWith<ProviderHttpError> { http.get("missing") }.status)
        assertNull(http.cached("missing"))
        assertEquals(ProviderHttpStats(1, 1), http.stats())
    }

    /** Fails 4 times with an 8 MiB+ body, checks status, delays and cache, then recovers. */
    @ParameterizedTest
    @CsvSource("429, 1", "429,", "503, 1", "503,")
    fun anOversizedErrorKeepsItsStatusAndDelay(
        status: Int,
        retryAfter: String?
    ) {
        val headers = retryAfter?.let { mapOf("Retry-After" to it) }.orEmpty()
        repeat(4) { replies += Scripted(status, "x".repeat(OVERSIZED_BYTES), headers) }
        replies += Scripted(200)
        val error = assertFailsWith<ProviderUnavailable> { http.get("thing") }
        val cause = assertNotNull(error.cause)
        assertEquals("Test HTTP $status", cause.message)
        if (status == 429) {
            assertEquals(retryAfter?.toLong(), assertIs<ProviderRateLimited>(cause).retryAfterSeconds)
        } else {
            assertFalse(cause is ProviderRateLimited)
            val serverError = assertIs<ProviderServerError>(cause)
            assertEquals(status, serverError.status)
            assertEquals(retryAfter?.toLong(), serverError.retryAfterSeconds)
        }
        val times = arrivalsOf("/thing")
        assertEquals(4, times.size)
        val minimums = if (retryAfter == null) listOf(500L, 1000L, 2000L) else listOf(1000L, 1000L, 1000L)
        times.zipWithNext { earlier, later -> later - earlier }.forEachIndexed { index, gap ->
            assertTrue(gap >= ms(minimums[index]), "Gap $index was only ${TimeUnit.NANOSECONDS.toMillis(gap)} ms")
        }
        assertNull(http.cached("thing"))
        assertEquals(ProviderHttpStats(4, 4), http.stats())
        assertEquals(wire.parseToJsonElement(OK_BODY), http.get("thing"))
        assertNotNull(http.cached("thing"))
    }

    @Test
    fun aSuccessfulResponseAtTheCapIsAccepted() {
        replies += Scripted(200, "\"" + "x".repeat(8 * 1024 * 1024 - 2) + "\"")
        assertNotNull(http.get("thing"))
        assertEquals(ProviderHttpStats(1, 0), http.stats())
    }

    @Test
    fun anOversizedSuccessIsAnUncachedOutageAndTheSameLookupRecovers() {
        replies += Scripted(200, "x".repeat(OVERSIZED_BYTES))
        replies += Scripted(200)
        assertFailsWith<ProviderUnavailable> { http.get("thing") }
        assertEquals(ProviderHttpStats(1, 1), http.stats())
        assertNull(http.cached("thing"))
        assertEquals(wire.parseToJsonElement(OK_BODY), http.get("thing"))
    }

    @Test
    fun nestedBudgetsShareTimeAndUnwindAfterFailure() {
        assertNull(ProviderBudget.remainingMillis())
        ProviderBudget.within(5_000) {
            ProviderBudget.within(60_000) { assertTrue(ProviderBudget.remainingMillis()!! <= 5_000) }
            assertFailsWith<IllegalStateException> {
                ProviderBudget.within(100) {
                    assertTrue(ProviderBudget.remainingMillis()!! <= 100)
                    error("stop")
                }
            }
            assertTrue(ProviderBudget.remainingMillis()!! > 100)
        }
        assertNull(ProviderBudget.remainingMillis())
    }

    private fun outage(millis: Long) =
        assertFailsWith<ProviderUnavailable> { ProviderBudget.within(millis) { http.get("busy") } }

    @ParameterizedTest
    @CsvSource("429,", "503,", "429, 10", "503, 10", "503, 60")
    fun aLongRetryDelayEndsTheWorkflowWithoutAnotherSend(
        status: Int,
        reset: Long?
    ) {
        val headers = reset?.let { exhausted(it) }.orEmpty() + ("Retry-After" to "60")
        replies += Scripted(status, headers = headers)
        val cause = outage(5_000).cause
        if (status == 429) {
            assertEquals(60L, assertIs<ProviderRateLimited>(cause).retryAfterSeconds)
        } else {
            assertEquals(status, assertIs<ProviderServerError>(cause).status)
            assertEquals(60L, cause.retryAfterSeconds)
        }
        assertEquals(ProviderHttpStats(1, 1), http.stats())
        assertNull(http.cached("busy"))
        assertEquals(1, seen.size)
    }

    @Test
    fun aLongResetRejectsEvenAFittingRetryAndSubsequentCallsWithoutSending() {
        replies += Scripted(429, headers = mapOf("Retry-After" to "2", "X-Ratelimit-Remaining" to "0", "X-Ratelimit-Reset" to "60"))
        val start = System.nanoTime()
        repeat(2) { assertTrue(assertIs<ProviderRateLimited>(outage(5_000).cause).retryAfterSeconds!! in 59L..60L) }
        assertTrue(System.nanoTime() - start < ms(1_500))
        assertEquals(ProviderHttpStats(1, 1), http.stats())
        assertEquals(1, seen.size)
    }

    @Test
    fun queuedExpiryAndAnAlreadySpentBudgetDoNotCountAsRequests() {
        assertIs<HttpTimeoutException>(outage(0).cause)
        val busy = fillSlots(emptyMap())
        assertIs<HttpTimeoutException>(outage(250).cause)
        assertEquals(ProviderHttpStats(4, 0), http.stats())
        assertTrue(arrivalsOf("/busy").isEmpty())
        busy.first().release()
        busy.forEach { it.future.await() }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun theDeadlineCoversHeadersAndBodyAndTheNextLookupRecovers(headersSent: Boolean) {
        val first = AtomicBoolean(true)
        val release = CountDownLatch(1)
        serve("/busy") { exchange ->
            if (first.getAndSet(false)) {
                if (headersSent) {
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.flush()
                }
                release.await(STALL_SECONDS, TimeUnit.SECONDS)
            } else {
                exchange.reply(200)
            }
        }
        val start = System.nanoTime()
        assertIs<HttpTimeoutException>(outage(1_000).cause)
        assertTrue(System.nanoTime() - start in ms(750)..ms(5_000))
        assertNull(http.cached("busy"))
        assertEquals(ProviderHttpStats(1, 1), http.stats())
        release.countDown()
        assertEquals(wire.parseToJsonElement(OK_BODY), http.get("busy"))
        assertEquals(2, arrivalsOf("/busy").size)
    }

    @Test
    fun interruptCancelsAnActiveBodyAndFreesItsSlot() {
        val held = List(SLOTS - 1) { Held("held$it", 200, emptyMap()) }
        val started = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        serve("/busy") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.flush()
            started.countDown()
            try {
                while (!Thread.currentThread().isInterrupted) {
                    exchange.responseBody.write(1)
                    exchange.responseBody.flush()
                    Thread.sleep(POLL_MILLIS)
                }
            } catch (_: IOException) {
                disconnected.countDown()
            }
        }
        val task = FutureTask(Callable { runCatching { http.send("busy") }.exceptionOrNull() to Thread.currentThread().isInterrupted })
        val caller = thread(isDaemon = true) { task.run() }
        assertTrue(started.await(AWAIT_SECONDS, TimeUnit.SECONDS))
        caller.interrupt()
        val (error, interrupted) = task.await()
        assertIs<InterruptedException>(assertIs<ProviderUnavailable>(error).cause)
        assertTrue(interrupted)
        assertTrue(disconnected.await(AWAIT_SECONDS, TimeUnit.SECONDS))
        replies += Scripted(200)
        ProviderBudget.within(2_000) { http.send("recovered") }
        held.forEach { it.release() }
        held.forEach { it.future.await() }
    }

    private fun HttpExchange.reply(
        status: Int,
        headers: Map<String, String> = emptyMap(),
        body: String = OK_BODY
    ) {
        headers.forEach { (name, value) -> responseHeaders.add(name, value) }
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    /** Gives up well before a held handler does, so a hang fails here and not in the class timeout. */
    private fun <T> Future<T>.await(): T = get(AWAIT_SECONDS, TimeUnit.SECONDS)

    private fun ms(millis: Long) = TimeUnit.MILLISECONDS.toNanos(millis)

    private companion object {
        const val OK_BODY = """{"ok":true}"""
        const val AWAIT_SECONDS = 10L
        const val STALL_SECONDS = 20L
        const val POLL_MILLIS = 5L
        const val SLOTS = 4
        const val OVERSIZED_BYTES = 9 * 1024 * 1024
    }
}
