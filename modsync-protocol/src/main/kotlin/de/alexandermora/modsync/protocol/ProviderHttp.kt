package de.alexandermora.modsync.protocol

import kotlinx.serialization.json.JsonElement
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder
import kotlin.random.Random

/** User agent ModSync identifies itself with to mod providers. */
const val PROVIDER_USER_AGENT = "Minecraft-ModSync/0.22.4 (self-hosted mod inventory)"

/** How long a provider answer is reused. */
const val PROVIDER_CACHE_MILLIS = 3_600_000L

private const val ATTEMPTS = 4
private const val FIRST_DELAY_MILLIS = 500L
private const val JITTER_MILLIS = 250L
private const val MILLIS_PER_SECOND = 1000L
private const val MAX_WAIT_SECONDS = 60L
private const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
private const val MAX_CONCURRENT_REQUESTS = 4
private const val CACHE_LIMIT = 4096
private const val TOO_MANY_REQUESTS = 429
private const val SERVER_ERROR = 500
private val SUCCESS = 200..299

/**
 * A provider could not answer: rate limit, server error, network failure or timeout after retries, or an interrupt.
 * Nothing is known, so it must never be treated as "the file does not exist".
 *
 * @param message What happened.
 * @param cause Underlying failure, if any.
 */
open class ProviderUnavailable(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/**
 * Cause of a [ProviderUnavailable] when the provider was still rate limiting at the last attempt.
 *
 * @param message What happened.
 * @property retryAfterSeconds The provider's `Retry-After` in whole seconds, bounded to 1..60, or null when it sent none.
 */
class ProviderRateLimited
    @JvmOverloads
    constructor(
        message: String,
        val retryAfterSeconds: Long? = null
    ) : IOException(message)

/**
 * Cause of a [ProviderUnavailable] when the provider's last attempt ended in a retryable server error.
 *
 * @param message What happened.
 * @property status HTTP status code of the last attempt.
 * @property retryAfterSeconds The provider's `Retry-After` in whole seconds, bounded to 1..60, or null when it sent none.
 */
class ProviderServerError(
    message: String,
    val status: Int,
    val retryAfterSeconds: Long? = null
) : IOException(message)

/**
 * A provider answered with an error status that retrying cannot fix.
 *
 * @property status HTTP status code.
 * @param message Description without request details.
 */
class ProviderHttpError(
    val status: Int,
    message: String
) : IllegalStateException(message)

/**
 * What a [ProviderHttp] has done since it was created.
 *
 * @property requests HTTP attempts, retries included.
 * @property failures Attempts that met an error status or an I/O failure.
 */
data class ProviderHttpStats(
    val requests: Long,
    val failures: Long
)

/**
 * Bounded in-memory cache in which "not known" (null) can expire sooner than a found value. It is emptied when full.
 *
 * @property foundMillis Lifetime of a value.
 * @property missingMillis Lifetime of a null.
 * @property limit Most entries held.
 */
class TtlCache<V : Any>(
    private val foundMillis: Long = PROVIDER_CACHE_MILLIS,
    private val missingMillis: Long = foundMillis,
    private val limit: Int = CACHE_LIMIT
) {
    /**
     * A cache entry that is still fresh.
     *
     * @property value The cached value; null means the provider did not know the key.
     */
    class Hit<V>(
        val value: V?
    )

    private val entries = ConcurrentHashMap<String, Pair<Long, V?>>()

    /**
     * Looks a key up.
     *
     * @param key Cache key.
     * @return The fresh entry, or null when the key must be asked for again.
     */
    operator fun get(key: String): Hit<V>? {
        val (storedAt, value) = entries[key] ?: return null
        val lifetime = if (value == null) missingMillis else foundMillis
        return if (System.currentTimeMillis() - storedAt < lifetime) Hit(value) else null
    }

    /**
     * Remembers an answer.
     *
     * @param key Cache key.
     * @param value The answer; null when the provider does not know the key.
     */
    fun put(
        key: String,
        value: V?
    ) {
        if (entries.size >= limit) entries.clear()
        entries[key] = System.currentTimeMillis() to value
    }
}

/**
 * Bounded JSON client shared by the mod provider integrations.
 *
 * Redirects are never followed, so no header is forwarded elsewhere, and responses are capped at 8 MiB. At most four
 * requests run at once; 429, 5xx and I/O failures are retried with jittered backoff, honouring `Retry-After`, and then
 * reported as unavailable. When the provider reports no remaining requests, later calls wait for the announced reset.
 *
 * @property provider Provider name used in error messages.
 * @property endpoint Base URI, ending in a slash.
 * @property headers Headers sent with every request; they never appear in errors.
 * @property unavailable Builds the provider's own [ProviderUnavailable].
 */
class ProviderHttp(
    private val provider: String,
    private val endpoint: URI,
    private val headers: Map<String, String>,
    private val unavailable: (String, Throwable?) -> ProviderUnavailable
) {
    private val requests = LongAdder()
    private val failures = LongAdder()

    /** HTTP client without redirect following. */
    private val http =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    /** Parsed GET responses keyed by path. */
    private val responses = TtlCache<JsonElement>()

    /** Limits requests in flight. */
    private val slots = Semaphore(MAX_CONCURRENT_REQUESTS)

    private val origin = System.nanoTime()

    /** No request is sent before this [elapsed] time; it only ever grows. */
    private val resumeAt = AtomicLong()

    /** Counts since this client was created, for monitoring. */
    fun stats() = ProviderHttpStats(requests.sum(), failures.sum())

    /**
     * The cached response of a GET.
     *
     * @param path Path relative to the endpoint.
     * @return The response, or null when it is not cached.
     */
    fun cached(path: String): JsonElement? = responses[path]?.value

    /**
     * A GET answered from the cache for one hour. Failures are never cached.
     *
     * @param path Path relative to the endpoint.
     * @param fresh Ask the provider even when the response is cached, and cache the new answer.
     * @return The parsed response.
     */
    fun get(
        path: String,
        fresh: Boolean = false
    ): JsonElement = cached(path).takeUnless { fresh } ?: send(path).also { responses.put(path, it) }

    /**
     * Sends one request, retrying what may pass.
     *
     * @param path Path relative to the endpoint.
     * @param body JSON body for a POST, or null for a GET.
     * @return The parsed JSON response.
     * @throws ProviderUnavailable when every attempt met a rate limit, server error or I/O failure, or the thread was
     * interrupted; the interrupt flag is kept.
     * @throws ProviderHttpError for any other error status.
     */
    fun send(
        path: String,
        body: String? = null
    ): JsonElement =
        try {
            retrying(path, body)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw unavailable("Interrupted while asking $provider", error)
        }

    /** The attempts behind [send]. */
    private fun retrying(
        path: String,
        body: String?
    ): JsonElement {
        var failure: Throwable? = null
        repeat(ATTEMPTS) { attempt ->
            var delay = FIRST_DELAY_MILLIS shl attempt
            try {
                val reply = exchange(path, body)
                if (reply.status !in SUCCESS) failures.increment()
                if (reply.status != TOO_MANY_REQUESTS && reply.status < SERVER_ERROR) {
                    if (reply.status !in SUCCESS) throw ProviderHttpError(reply.status, "$provider HTTP ${reply.status}")
                    return wire.parseToJsonElement(reply.body)
                }
                reply.retryAfterSeconds?.let { delay = it * MILLIS_PER_SECOND }
                val reason = "$provider HTTP ${reply.status}"
                failure =
                    if (reply.status == TOO_MANY_REQUESTS) {
                        ProviderRateLimited(reason, reply.retryAfterSeconds)
                    } else {
                        ProviderServerError(reason, reply.status, reply.retryAfterSeconds)
                    }
            } catch (error: IOException) {
                failures.increment()
                failure = error
            }
            if (attempt < ATTEMPTS - 1) Thread.sleep(delay + Random.nextLong(JITTER_MILLIS))
        }
        throw unavailable("$provider temporarily unavailable", failure)
    }

    /** One HTTP answer: status, body and the bounded `Retry-After` seconds, if any. */
    private class Reply(
        val status: Int,
        val body: String,
        val retryAfterSeconds: Long?
    )

    /** Nanoseconds since this client was created; monotonic. */
    private fun elapsed() = System.nanoTime() - origin

    /** Takes a slot once the shared cooldown is over; the slot is not held while waiting, and nothing leaks on interrupt. */
    private fun admit() {
        while (true) {
            val wait = resumeAt.get() - elapsed()
            if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait)
            slots.acquire()
            if (resumeAt.get() <= elapsed()) return
            slots.release()
        }
    }

    /**
     * One HTTP exchange. Status and rate-limit headers count on arrival; the body of a retryable error is never read,
     * so a slow, failing or oversized one cannot replace them.
     */
    private fun exchange(
        path: String,
        body: String?
    ): Reply {
        val builder = HttpRequest.newBuilder(endpoint.resolve(path)).timeout(Duration.ofSeconds(30))
        headers.forEach { (name, value) -> builder.header(name, value) }
        if (body != null) builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
        admit()
        try {
            requests.increment()
            val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
            val answered = response.headers()

            fun seconds(name: String) =
                answered
                    .firstValue(name)
                    .orElse("")
                    .toLongOrNull()
                    ?.coerceIn(1, MAX_WAIT_SECONDS)

            val status = response.statusCode()
            if (answered.firstValue("X-Ratelimit-Remaining").orElse("") == "0") {
                seconds("X-Ratelimit-Reset")?.let {
                    val until = elapsed() + TimeUnit.SECONDS.toNanos(it)
                    resumeAt.updateAndGet { current -> maxOf(current, until) }
                }
            }
            val retryAfter = seconds("Retry-After")
            if (status == TOO_MANY_REQUESTS || status >= SERVER_ERROR) {
                try {
                    response.body().close()
                } catch (_: IOException) {
                    // Only status and headers matter here.
                }
                return Reply(status, "", retryAfter)
            }
            val bytes = response.body().use { it.readNBytes(MAX_RESPONSE_BYTES + 1) }
            require(bytes.size <= MAX_RESPONSE_BYTES)
            return Reply(status, bytes.toString(Charsets.UTF_8), retryAfter)
        } finally {
            slots.release()
        }
    }
}
