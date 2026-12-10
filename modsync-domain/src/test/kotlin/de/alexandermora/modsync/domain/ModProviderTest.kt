package de.alexandermora.modsync.domain

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ModProviderTest {
    private fun artifact(
        projectId: String,
        url: String?
    ) = Artifact(projectId, "v", "a.jar", "a".repeat(128), 1, url, setOf("1.21.1"), setOf("neoforge"), Classification.BOTH_REQUIRED)

    @Test
    fun providerComesFromTheIdNamespaceAndTheDownloadUrl() {
        assertEquals(ModProvider.CURSEFORGE, artifact(curseForgeId(238222), null).provider)
        assertEquals(ModProvider.MODRINTH, artifact("u6dRKJwZ", "https://cdn.modrinth.com/data/a.jar").provider)
        assertEquals(ModProvider.UNKNOWN, artifact("238222", null).provider)
        assertEquals(ModProvider.UNKNOWN, artifact("user-created:7", null).provider)
    }

    @Test
    fun recordsWrittenBeforeProvidersStillDecode() {
        val stored =
            """{"projectId":"p","versionId":"v","fileName":"a.jar","sha512":"x","size":1,""" +
                """"minecraftVersions":["1.21.1"],"loaders":["neoforge"],"classification":"BOTH_REQUIRED"}"""
        assertNull(Json.decodeFromString<Artifact>(stored).pageUrl)
        val entry = Json.decodeFromString<ModEntry>("""{"fileName":"a.jar","sha512":"x","size":1}""")
        assertNull(entry.sha1)
        assertNull(entry.curseForgeFingerprint)
    }
}
