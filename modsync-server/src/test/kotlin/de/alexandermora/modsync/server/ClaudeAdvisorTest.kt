package de.alexandermora.modsync.server

import com.sun.net.httpserver.HttpServer
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.server.suggestion.Candidate
import de.alexandermora.modsync.server.suggestion.ClaudeAdvisor
import de.alexandermora.modsync.server.ui.api.UiProblem
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

private const val ANSWER =
    """{"id":"msg_1","type":"message","role":"assistant","model":"claude-opus-5-5","stop_reason":"end_turn","stop_sequence":null,"content":[{"type":"text","text":"{\"slug\":\"mine\",\"reason\":\"r\"}"}],"usage":{"input_tokens":1,"output_tokens":1}}"""

/** Advisor behaviour against a local stub of the Claude API. */
class ClaudeAdvisorTest {
    private val entry = ModEntry("mine.jar", "a".repeat(128), 1, listOf("mine"))

    private fun candidate(slug: String) = Candidate(slug, slug, "", "https://modrinth.com/mod/$slug", false)

    private fun withClaude(status: Int, body: String, test: (ClaudeAdvisor, AtomicInteger) -> Unit) {
        val hits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readAllBytes()
            hits.incrementAndGet()
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            ClaudeAdvisor("fixture-only-key", "claude-opus-5-5", 5, "http://127.0.0.1:${server.address.port}").use { test(it, hits) }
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
}
