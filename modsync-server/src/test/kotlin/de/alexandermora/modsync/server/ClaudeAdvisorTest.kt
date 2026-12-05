package de.alexandermora.modsync.server

import com.sun.net.httpserver.HttpServer
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.server.suggestion.Advice
import de.alexandermora.modsync.server.suggestion.Candidate
import de.alexandermora.modsync.server.suggestion.ClaudeAdvisor
import de.alexandermora.modsync.server.ui.api.UiProblem
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val ANSWER =
    """{"id":"msg_1","type":"message","role":"assistant","model":"claude-opus-5-5","stop_reason":"end_turn","stop_sequence":null,"content":[{"type":"text","text":"{\"slug\":\"mine\",\"reason\":\"r\"}"}],"usage":{"input_tokens":1,"output_tokens":1}}"""

/** Advisor behaviour against a local stub of the Claude API. */
@ExtendWith(OutputCaptureExtension::class)
class ClaudeAdvisorTest {
    private val entry = ModEntry("mine.jar", "a".repeat(128), 1, listOf("mine"))

    /** Body of the last request the stub received. */
    @Volatile private var request = ""

    private fun candidate(slug: String) = Candidate(slug, slug, "", "https://modrinth.com/mod/$slug", false)

    private fun withClaude(status: Int, body: String, hold: () -> Unit = {}, limit: Int = 5, test: (ClaudeAdvisor, AtomicInteger) -> Unit) {
        val hits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            request = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            hits.incrementAndGet()
            hold()
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            ClaudeAdvisor("fixture-only-key", "claude-opus-5-5", limit, "http://127.0.0.1:${server.address.port}").use { test(it, hits) }
        } finally {
            server.stop(0)
        }
    }

    @Test fun `one answer is remembered per candidate set in any order`() =
        withClaude(200, ANSWER) { advisor, hits ->
            val first = advisor.advise(entry, listOf(candidate("mine"), candidate("other"))) {}
            assertEquals(first, advisor.advise(entry, listOf(candidate("other"), candidate("mine"))) {})
            assertEquals(1, hits.get())
        }

    @Test fun `a model that accepts refusal fallbacks asks for them`() =
        withClaude(200, ANSWER) { advisor, _ ->
            advisor.advise(entry, listOf(candidate("mine"))) {}
            assertTrue("\"fallbacks\"" in request, request)
        }

    @Test fun `a refused key is reported without echoing it`() =
        withClaude(401, """{"type":"error","error":{"type":"authentication_error","message":"fixture-only-key"}}""") { advisor, _ ->
            val problem = assertFailsWith<UiProblem> { advisor.advise(entry, listOf(candidate("mine"))) {} }
            assertEquals("ADVISOR_FAILED", problem.code)
            assertFalse("fixture-only-key" in problem.text)
        }

    @Test fun `one counted request is one request`() =
        withClaude(500, """{"type":"error","error":{"type":"api_error","message":"down"}}""") { advisor, hits ->
            assertFailsWith<UiProblem> { advisor.advise(entry, listOf(candidate("mine"))) {} }
            assertEquals(1, hits.get())
        }

    @Test fun `a reply without the expected fields is a failed request`() =
        withClaude(200, """{"stop_reason":"end_turn"}""") { advisor, _ ->
            assertEquals("ADVISOR_FAILED", assertFailsWith<UiProblem> { advisor.advise(entry, listOf(candidate("mine"))) {} }.code)
        }

    /** Starts a second ask while the first is still waiting for Claude, and returns both outcomes. */
    private fun overlapping(status: Int, body: String, limit: Int = 5, test: (List<Result<Advice>>, Int) -> Unit) {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hold = {
            arrived.countDown()
            release.await(30, TimeUnit.SECONDS)
            Unit
        }
        withClaude(status, body, hold, limit) { advisor, hits ->
            val outcomes = arrayOfNulls<Result<Advice>>(2)

            fun ask(slot: Int) = thread { outcomes[slot] = runCatching { advisor.advise(entry, listOf(candidate("mine"))) {} } }
            val first = ask(0)
            assertTrue(arrived.await(30, TimeUnit.SECONDS))
            val second = ask(1)
            second.join(1000)
            release.countDown()
            first.join(30_000)
            second.join(30_000)
            test(outcomes.map { requireNotNull(it) }, hits.get())
        }
    }

    @Test fun `overlapping asks about one file send one request`() =
        overlapping(200, ANSWER) { outcomes, hits ->
            assertEquals(listOf(Advice("mine", "r"), Advice("mine", "r")), outcomes.map { it.getOrThrow() })
            assertEquals(1, hits)
        }

    @Test fun `a shared ask is charged once`() =
        overlapping(200, ANSWER, limit = 1) { outcomes, hits ->
            assertEquals(listOf("mine", "mine"), outcomes.map { it.getOrThrow().slug })
            assertEquals(1, hits)
        }

    @Test fun `a failed request is not remembered and each retry is counted`() =
        withClaude(500, """{"type":"error","error":{"type":"api_error","message":"down"}}""", limit = 2) { advisor, hits ->
            val codes = List(3) { assertFailsWith<UiProblem> { advisor.advise(entry, listOf(candidate("mine"))) {} }.code }
            assertEquals(listOf("ADVISOR_FAILED", "ADVISOR_FAILED", "ADVISOR_LIMIT"), codes)
            assertEquals(2, hits.get())
        }

    @Test fun `a failed audit sends nothing and does not block the next ask`() =
        withClaude(200, ANSWER) { advisor, hits ->
            assertFailsWith<IllegalStateException> { advisor.advise(entry, listOf(candidate("mine"))) { error("audit down") } }
            assertEquals(0, hits.get())
            assertEquals("mine", advisor.advise(entry, listOf(candidate("mine"))) {}.slug)
            assertEquals(1, hits.get())
        }

    @Test fun `overlapping asks share one failure`() =
        overlapping(500, """{"type":"error","error":{"type":"api_error","message":"down"}}""") { outcomes, hits ->
            assertEquals(listOf("ADVISOR_FAILED", "ADVISOR_FAILED"), outcomes.map { (it.exceptionOrNull() as? UiProblem)?.code })
            assertEquals(1, hits)
        }

    @Test fun `a refused or cut-off reply is logged with its stop reason`(output: CapturedOutput) =
        withClaude(200, ANSWER.replace("end_turn", "refusal")) { advisor, _ ->
            assertEquals(Advice(null, "Claude gave no usable answer"), advisor.advise(entry, listOf(candidate("mine"))) {})
            assertTrue("no usable answer: stop reason refusal" in output.all, output.all)
        }

    @Test fun `an unreadable answer is logged without its text`(output: CapturedOutput) =
        withClaude(200, ANSWER.replace("""{\"slug\":\"mine\",\"reason\":\"r\"}""", "private words")) { advisor, _ ->
            assertEquals(null, advisor.advise(entry, listOf(candidate("mine"))) {}.slug)
            assertTrue("no usable answer: unreadable text" in output.all, output.all)
            assertFalse("private words" in output.all, output.all)
        }
}
