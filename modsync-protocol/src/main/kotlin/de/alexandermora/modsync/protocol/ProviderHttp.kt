package de.alexandermora.modsync.protocol

import kotlinx.serialization.json.JsonElement
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder
import kotlin.random.Random

/** User agent ModSync identifies itself with to mod providers. */
const val PROVIDER_USER_AGENT = "Minecraft-ModSync/0.22.7 (self-hosted mod inventory)"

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

/** Leaves five seconds of the 45-second foreground limit for non-provider work. */
const val FOREGROUND_BUDGET_MILLIS = 40_000L

/** Opt-in monotonic deadline shared by synchronous provider calls on this thread. */
object ProviderBudget {
    private val deadline = ThreadLocal<Long?>()

    /**
     * Runs [block] under the earlier of the enclosing deadline and [millis] from now.
     * This bounds provider waits, not arbitrary work in the block.
     */
    fun <T> within(
        millis: Long = FOREGROUND_BUDGET_MILLIS,
        block: () -> T
    ): T {
        require(millis in 0..Long.MAX_VALUE / 1_000_000)
        val outer = deadline.get()
        val own = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        deadline.set(if (outer != null && outer - own < 0) outer else own)
        try {
            return block()
        } finally {
            if (outer == null) deadline.remove() else deadline.set(outer)
        }
    }

    /** Milliseconds left for provider work, or null outside a budget. */
    fun remainingMillis(): Long? = remainingNanos()?.let { TimeUnit.NANOSECONDS.toMillis(it) }

    internal fun remainingNanos(): Long? = deadline.get()?.let { (it - System.nanoTime()).coerceAtLeast(0) }
}

/** A provider returned unreadable JSON or unusable metadata. Never carry untrusted parser diagnostics. */
class ProviderDecodingError : RuntimeException("Invalid provider response")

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
 * reported as unavailable. Each exchange, including the body, has at most 30 seconds. [ProviderBudget] can bound
 * all attempts and queue waits together. When the provider reports no remaining requests, later calls wait for the announced reset.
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
    ): JsonElement = checked(path, fresh) {}

    /** Validate the provider's [path] response with [validate] before storing it, bypassing reads when [fresh]. */
    fun checked(
        path: String,
        fresh: Boolean = false,
        validate: (JsonElement) -> Unit
    ): JsonElement =
        cached(path).takeUnless { fresh } ?: send(path).also {
            decode { validate(it) }
            responses.put(path, it)
        }

    /** Map malformed upstream fields in [read] to a sanitized outage. Validate caller arguments separately. */
    fun <T> decode(read: () -> T): T =
        try {
            read()
        } catch (_: IllegalArgumentException) {
            invalidResponse()
        } catch (_: NoSuchElementException) {
            invalidResponse()
        } catch (error: IllegalStateException) {
            if (error is ProviderHttpError) throw error
            invalidResponse()
        }

    private fun invalidResponse(): Nothing = throw unavailable("$provider invalid response", ProviderDecodingError())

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
                val reply = exchange(path, body, failure)
                if (reply.status !in SUCCESS) failures.increment()
                if (reply.status != TOO_MANY_REQUESTS && reply.status < SERVER_ERROR) {
                    if (reply.status !in SUCCESS) throw ProviderHttpError(reply.status, "$provider HTTP ${reply.status}")
                    if (reply.body == null) {
                        failures.increment()
                        throw unavailable("$provider response too large", null)
                    }
                    return decode { wire.parseToJsonElement(reply.body) }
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
                failure = error
            }
            if (attempt < ATTEMPTS - 1) {
                val pause = delay + Random.nextLong(JITTER_MILLIS)
                cooldownNanos(failure)
                if (pause >= (ProviderBudget.remainingMillis() ?: Long.MAX_VALUE)) {
                    throw unavailable("$provider temporarily unavailable", failure)
                }
                Thread.sleep(pause)
            }
        }
        throw unavailable("$provider temporarily unavailable", failure)
    }

    /** One HTTP answer: status, body and the bounded `Retry-After` seconds, if any. */
    private class Reply(
        val status: Int,
        val body: String?,
        val retryAfterSeconds: Long?
    )

    /** Nanoseconds since this client was created; monotonic. */
    private fun elapsed() = System.nanoTime() - origin

    /** A reset beyond the workflow deadline cannot be waited out, even when the local retry delay fits. */
    private fun cooldownNanos(previous: Throwable?): Long {
        val wait = resumeAt.get() - elapsed()
        val remaining = ProviderBudget.remainingNanos() ?: return wait
        if (wait <= 0 || wait < remaining) return wait
        val seconds = TimeUnit.NANOSECONDS.toSeconds(wait - 1) + 1
        val cause =
            when {
                previous is ProviderServerError -> previous
                previous is ProviderRateLimited && (previous.retryAfterSeconds ?: 0) >= seconds -> previous
                else -> ProviderRateLimited("$provider is rate limited", seconds)
            }
        throw unavailable("$provider temporarily unavailable", cause)
    }

    private fun expired() = unavailable("$provider temporarily unavailable", HttpTimeoutException("Provider deadline expired"))

    /** Takes a slot once the shared cooldown is over; the slot is not held while waiting, and nothing leaks on interrupt. */
    private fun admit(previous: Throwable?) {
        while (true) {
            val wait = cooldownNanos(previous)
            if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait)
            val remaining = ProviderBudget.remainingNanos()
            if (remaining == null) {
                slots.acquire()
            } else if (remaining == 0L || !slots.tryAcquire(remaining, TimeUnit.NANOSECONDS)) {
                throw expired()
            }
            if (resumeAt.get() <= elapsed()) return
            slots.release()
        }
    }

    /** Collects a body of at most [MAX_RESPONSE_BYTES]; any more cancels the transfer and completes with null. */
    private class BoundedBody(
        private val ignore: Boolean
    ) : HttpResponse.BodySubscriber<ByteArray?> {
        private val collected = ByteArrayOutputStream()
        private val body = CompletableFuture<ByteArray?>()
        private var subscription: Flow.Subscription? = null

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            if (ignore) {
                body.complete(ByteArray(0))
                subscription.cancel()
            } else {
                subscription.request(Long.MAX_VALUE)
            }
        }

        override fun onNext(item: List<ByteBuffer>) {
            for (buffer in item) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - collected.size()) {
                    body.complete(null)
                    subscription?.cancel()
                    return
                }
                collected.write(ByteArray(buffer.remaining()).also(buffer::get))
            }
        }

        override fun onError(throwable: Throwable) {
            body.completeExceptionally(throwable)
        }

        override fun onComplete() {
            body.complete(collected.toByteArray())
        }

        override fun getBody(): CompletionStage<ByteArray?> = body
    }

    /** Apply reset headers immediately. Retryable errors need no body at all. */
    private fun response(info: HttpResponse.ResponseInfo): HttpResponse.BodySubscriber<Reply> {
        val answered = info.headers()

        fun seconds(name: String) =
            answered
                .firstValue(name)
                .orElse("")
                .toLongOrNull()
                ?.coerceIn(1, MAX_WAIT_SECONDS)

        val status = info.statusCode()
        if (answered.firstValue("X-Ratelimit-Remaining").orElse("") == "0") {
            seconds("X-Ratelimit-Reset")?.let {
                val until = elapsed() + TimeUnit.SECONDS.toNanos(it)
                resumeAt.updateAndGet { current -> maxOf(current, until) }
            }
        }
        val retryAfter = seconds("Retry-After")
        val body = BoundedBody(status == TOO_MANY_REQUESTS || status >= SERVER_ERROR)
        return HttpResponse.BodySubscribers.mapping(body) { bytes ->
            Reply(status, bytes?.toString(Charsets.UTF_8), retryAfter)
        }
    }

    /** Cancel unfinished transfers on interrupt or timeout, including after the headers arrived. */
    private fun await(
        pending: CompletableFuture<HttpResponse<Reply>>,
        started: Long,
        timeout: Long
    ): Reply =
        try {
            pending.get(timeout - (System.nanoTime() - started), TimeUnit.NANOSECONDS).body()
        } catch (error: TimeoutException) {
            throw HttpTimeoutException("$provider did not answer in time").apply { initCause(error) }
        } catch (error: ExecutionException) {
            throw error.cause?.takeIf { it is IOException || it is RuntimeException } ?: IOException("$provider request failed", error)
        } finally {
            pending.cancel(true)
        }

    private fun exchange(
        path: String,
        body: String?,
        previous: Throwable?
    ): Reply {
        val builder = HttpRequest.newBuilder(endpoint.resolve(path))
        headers.forEach { (name, value) -> builder.header(name, value) }
        if (body != null) builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
        admit(previous)
        try {
            val started = System.nanoTime()
            val timeout = minOf(ProviderBudget.remainingNanos() ?: Long.MAX_VALUE, TimeUnit.SECONDS.toNanos(30))
            if (timeout <= 0) throw expired()
            val request = builder.timeout(Duration.ofNanos(timeout)).build()
            if (System.nanoTime() - started >= timeout) throw expired()
            val pending = http.sendAsync(request, ::response)
            requests.increment()
            return await(pending, started, timeout)
        } catch (error: IOException) {
            failures.increment()
            throw error
        } finally {
            slots.release()
        }
    }
}
