package de.alexandermora.modsync.server

import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.server.publication.ModrinthArtifactResolver
import de.alexandermora.modsync.server.publication.Resolution
import kotlin.test.Test
import kotlin.test.assertEquals

/** Verifies the Modrinth-backed artifact resolver degrades safely when Modrinth cannot be reached. */
class ModrinthArtifactResolverTest {
    /** An unreachable Modrinth is a temporary failure, never an exception, "unknown" or a guess. */
    @Test
    fun unreachableModrinthIsTemporary() {
        val resolver = ModrinthArtifactResolver(Modrinth(java.net.URI("http://127.0.0.1:1/")))
        val hash = "a".repeat(128)
        assertEquals(mapOf(hash to Resolution.TemporarilyUnavailable), resolver.resolve(listOf(hash)))
    }
}
