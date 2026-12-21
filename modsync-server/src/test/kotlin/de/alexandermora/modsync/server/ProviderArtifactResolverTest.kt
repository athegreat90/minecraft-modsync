package de.alexandermora.modsync.server

import de.alexandermora.modsync.curseforge.CurseForge
import de.alexandermora.modsync.curseforge.CurseForgeUnavailable
import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.modrinth.ModrinthUnavailable
import de.alexandermora.modsync.server.config.ApplicationConfiguration
import de.alexandermora.modsync.server.config.CurseForgeProvider
import de.alexandermora.modsync.server.publication.ProviderArtifactResolver
import de.alexandermora.modsync.server.publication.Resolution
import org.mockito.Mockito
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Verifies the order in which providers are asked and what each answer means. */
class ProviderArtifactResolverTest {
    private val file = ModEntry("a.jar", "a".repeat(128), 1, sha1 = "b".repeat(40), curseForgeFingerprint = 42)
    private val modrinth = Mockito.mock(Modrinth::class.java)
    private val curseForge = Mockito.mock(CurseForge::class.java)
    private val resolver = ProviderArtifactResolver(modrinth, CurseForgeProvider(curseForge))

    private fun artifact(project: String) = Artifact(project, "v1", "a.jar", file.sha512, 1, null, setOf("1.21.1"), setOf("neoforge"), Classification.UNKNOWN)

    private fun resolve(entry: ModEntry = file) = resolver.resolve(listOf(entry)).getValue(entry.sha512)

    /** A file Modrinth knows is never sent to CurseForge. */
    @Test
    fun modrinthAnswersFirst() {
        Mockito.`when`(modrinth.artifactResults(listOf(file.sha512))).thenReturn(mapOf(file.sha512 to Result.success(artifact("p"))))

        assertEquals(Resolution.Identified(artifact("p")), resolve())
        Mockito.verifyNoInteractions(curseForge)
    }

    /** While Modrinth cannot answer, CurseForge is not used as a substitute. */
    @Test
    fun aModrinthOutageIsRetried() {
        Mockito.`when`(modrinth.artifactResults(listOf(file.sha512))).thenThrow(ModrinthUnavailable("down"))

        assertEquals(Resolution.TemporarilyUnavailable, resolve())
        Mockito.verifyNoInteractions(curseForge)
    }

    /** Failed details are not permission to send a fingerprint elsewhere. */
    @Test
    fun failedDetailsBlockFallback() {
        val error =
            de.alexandermora.modsync.protocol
                .ProviderHttpError(404, "refused")
        Mockito.`when`(modrinth.artifactResults(listOf(file.sha512))).thenReturn(mapOf(file.sha512 to Result.failure(error)))
        assertEquals(Resolution.TemporarilyUnavailable, resolve())
        Mockito.verifyNoInteractions(curseForge)
    }

    /** A file only CurseForge knows is identified when exactly one project publishes it. */
    @Test
    fun curseForgeIdentifiesWhatModrinthDoesNotKnow() {
        Mockito
            .`when`(curseForge.identify(listOf(file)))
            .thenReturn(mapOf(file.sha512 to listOf(artifact("curseforge:1"))))
            .thenReturn(mapOf(file.sha512 to listOf(artifact("curseforge:1"), artifact("curseforge:2"))))
            .thenReturn(emptyMap())

        assertEquals(Resolution.Identified(artifact("curseforge:1")), resolve())
        assertIs<Resolution.Unverified>(resolve())
        assertEquals(Resolution.NotFound, resolve())
    }

    /** A CurseForge outage concludes nothing. */
    @Test
    fun aCurseForgeOutageIsRetried() {
        Mockito.`when`(curseForge.identify(listOf(file))).thenThrow(CurseForgeUnavailable("down"))

        assertEquals(Resolution.TemporarilyUnavailable, resolve())
    }

    /** An agent too old to send a fingerprint is told apart from an unknown file. */
    @Test
    fun anOldAgentIsAskedToUpgrade() {
        assertIs<Resolution.Unverified>(resolve(file.copy(curseForgeFingerprint = null)))
        Mockito.verifyNoInteractions(curseForge)
    }

    /** With CurseForge off the answer is Modrinth's alone. */
    @Test
    fun disabledCurseForgeChangesNothing() {
        val alone = ProviderArtifactResolver(modrinth, CurseForgeProvider(null))

        assertEquals(mapOf(file.sha512 to Resolution.NotFound), alone.resolve(listOf(file)))
    }

    /** CurseForge needs both the switch and a usable key; a mistake never stops the server. */
    @Test
    fun curseForgeNeedsTheSwitchAndAKey() {
        val configuration = ApplicationConfiguration()

        assertNull(configuration.curseForge(false, "key").client)
        assertNull(configuration.curseForge(true, " ").client)
        assertNull(configuration.curseForge(true, "two words").client)
        assertNotNull(configuration.curseForge(true, "key\n").client)
    }
}
