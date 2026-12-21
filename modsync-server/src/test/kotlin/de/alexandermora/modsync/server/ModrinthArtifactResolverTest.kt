package de.alexandermora.modsync.server

import com.sun.net.httpserver.HttpServer
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.server.publication.ModrinthArtifactResolver
import de.alexandermora.modsync.server.publication.Resolution
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Verifies the Modrinth-backed artifact resolver degrades safely when Modrinth cannot be used. */
class ModrinthArtifactResolverTest {
    private val good = "a".repeat(128)
    private val broken = "b".repeat(128)

    /** An unreachable Modrinth is a temporary failure, never an exception, "unknown" or a guess. */
    @Test
    fun unreachableModrinthIsTemporary() {
        val resolver = ModrinthArtifactResolver(Modrinth(URI("http://127.0.0.1:1/")))
        assertEquals(mapOf(good to Resolution.TemporarilyUnavailable), resolver.resolve(listOf(good)))
    }

    /** One file whose dependency cannot be read must not stop the other files of the same pass. */
    @Test
    fun anUnusableAnswerOnlyAffectsItsOwnFile() {
        val versions = """{"$good":${version("one", good, "")},"$broken":${version("two", broken, """{"version_id":"gone","dependency_type":"required"}""")}}"""
        val dependency = java.util.concurrent.ConcurrentLinkedQueue(listOf(404 to "{}", 200 to "{}", 200 to version("ok", good, "").replace("vok", "gone")))
        withModrinth({ path -> if (path.endsWith("version_files")) 200 to versions else dependency.remove() }) { resolver ->
            val answer = resolver.resolve(listOf(good, broken))
            assertIs<Resolution.Identified>(answer[good])
            assertEquals(Resolution.TemporarilyUnavailable, answer[broken])
            assertEquals(Resolution.TemporarilyUnavailable, resolver.resolve(listOf(broken))[broken])
            assertIs<Resolution.Identified>(resolver.resolve(listOf(broken))[broken])
        }
    }

    /** An outage while reading one file's dependency leaves the files already identified alone. */
    @Test
    fun aDependencyOutageOnlyAffectsItsOwnFile() {
        val versions = """{"$good":${version("one", good, "")},"$broken":${version("two", broken, """{"version_id":"gone","dependency_type":"required"}""")}}"""
        withModrinth({ path -> if (path.endsWith("version_files")) 200 to versions else 503 to "{}" }) { resolver ->
            val answer = resolver.resolve(listOf(good, broken))
            assertIs<Resolution.Identified>(answer[good])
            assertEquals(Resolution.TemporarilyUnavailable, answer[broken])
        }
    }

    /** An interrupted lookup learned nothing, and the thread stays interrupted for its owner. */
    @Test
    fun anInterruptedLookupIsTemporaryAndStaysInterrupted() {
        withModrinth({ 200 to "{}" }) { resolver ->
            Thread.currentThread().interrupt()
            val answer = resolver.resolve(listOf(good, broken))
            assertTrue(Thread.interrupted())
            assertEquals(mapOf(good to Resolution.TemporarilyUnavailable, broken to Resolution.TemporarilyUnavailable), answer)
        }
    }

    /** A refused or unreadable identification proves no omission. */
    @Test
    fun aRefusedIdentificationIsTemporary() {
        listOf(403 to "{}", 200 to "<html></html>").forEach { reply ->
            withModrinth({ reply }) { resolver ->
                assertEquals(mapOf(good to Resolution.TemporarilyUnavailable, broken to Resolution.TemporarilyUnavailable), resolver.resolve(listOf(good, broken)))
            }
        }
    }

    private fun version(
        project: String,
        hash: String,
        dependency: String
    ) = """{"id":"v$project","project_id":"$project","game_versions":["1.21.1"],"loaders":["neoforge"],"dependencies":[$dependency],""" +
        """"files":[{"filename":"$project.jar","size":1,"url":"https://cdn.modrinth.com/$project.jar","hashes":{"sha512":"$hash"}}]}"""

    private fun withModrinth(
        reply: (String) -> Pair<Int, String>,
        check: (ModrinthArtifactResolver) -> Unit
    ) {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            val (status, text) = reply(exchange.requestURI.path)
            val bytes = text.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            check(ModrinthArtifactResolver(Modrinth(URI("http://127.0.0.1:${server.address.port}/"))))
        } finally {
            server.stop(0)
        }
    }
}
