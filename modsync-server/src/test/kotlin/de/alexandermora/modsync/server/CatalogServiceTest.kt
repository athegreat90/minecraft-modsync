package de.alexandermora.modsync.server

import de.alexandermora.modsync.curseforge.CurseForge
import de.alexandermora.modsync.curseforge.CurseForgeUnavailable
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.protocol.ProviderBudget
import de.alexandermora.modsync.server.catalog.CatalogService
import de.alexandermora.modsync.server.config.CurseForgeProvider
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.usercreated.UserCreatedMatch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.mockito.Mockito
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Verifies the catalog asks the right provider with the right inputs. */
class CatalogServiceTest {
    private val modrinth = Mockito.mock(Modrinth::class.java)
    private val inventory = Mockito.mock(InventoryService::class.java)
    private val own = mutableMapOf<String, UserCreatedMatch>()
    private val curseForge = Mockito.mock(CurseForge::class.java)
    private val service = CatalogService(modrinth, inventory, { _, _ -> own }, CurseForgeProvider(curseForge))

    /** Compatible versions are looked up for exactly the requested project, version and loader. */
    @Test
    fun compatibleVersionsDelegates() {
        val expected = listOf(JsonObject(emptyMap()))
        Mockito.`when`(modrinth.compatibleVersions("sodium", "1.21", "fabric")).thenReturn(expected)
        assertEquals(expected, service.compatibleVersions("sodium", "1.21", "fabric"))
    }

    /** Identification covers the hashes of the accepted snapshot only. */
    @Test
    fun identifiedUsesAcceptedSnapshotHashes() {
        Mockito.`when`(inventory.acceptedSnapshot("srv")).thenReturn("scan")
        Mockito.`when`(inventory.entries("scan")).thenReturn(listOf(ModEntry("a.jar", "a".repeat(128), 1)))
        val expected = mapOf("a".repeat(128) to JsonObject(emptyMap()))
        Mockito.`when`(modrinth.identify(listOf("a".repeat(128)))).thenAnswer {
            check((ProviderBudget.remainingMillis() ?: 0) in 1L..40_000L)
            expected
        }
        assertEquals(expected, service.identified("srv"))
    }

    /** The administrator's own files are never sent to Modrinth. */
    @Test
    fun identifiedLeavesUserCreatedFilesOut() {
        val mine = "b".repeat(128)
        Mockito.`when`(inventory.acceptedSnapshot("srv")).thenReturn("scan")
        Mockito.`when`(inventory.entries("scan")).thenReturn(listOf(ModEntry("a.jar", "a".repeat(128), 1), ModEntry("mine.jar", mine, 1)))
        own[mine] = UserCreatedMatch(1, null, null)

        service.identified("srv")

        Mockito.verify(modrinth).identify(listOf("a".repeat(128)))
    }

    /** A CurseForge project is answered by CurseForge, with the changelog of its newest file. */
    @Test
    fun curseForgeProjectsAreAnsweredByCurseForge() {
        val older = JsonObject(mapOf("id" to JsonPrimitive(1)))
        val newest = JsonObject(mapOf("id" to JsonPrimitive(2)))
        var remaining = 0L
        Mockito.`when`(curseForge.compatibleFiles(7, "1.21.1", "neoforge")).thenAnswer {
            remaining = checkNotNull(ProviderBudget.remainingMillis())
            listOf(older, newest)
        }
        Mockito.`when`(curseForge.changelog(7, 2)).thenAnswer {
            check(checkNotNull(ProviderBudget.remainingMillis()) <= remaining)
            "<p>Fixed</p>"
        }

        val files = service.compatibleVersions("curseforge:7", "1.21.1", "neoforge")

        assertEquals(listOf(older, JsonObject(newest + ("changelog" to JsonPrimitive("<p>Fixed</p>")))), files)
        Mockito.verifyNoInteractions(modrinth)
    }

    /** An outage is a 503, and a server without CurseForge does not know the project. */
    @Test
    fun curseForgeFailuresAreToldApart() {
        Mockito.`when`(curseForge.compatibleFiles(7, "1.21.1", "neoforge")).thenThrow(CurseForgeUnavailable("down"))

        val outage = assertFailsWith<ResponseStatusException> { service.compatibleVersions("curseforge:7", "1.21.1", "neoforge") }
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, outage.statusCode)

        val without = CatalogService(modrinth, inventory, { _, _ -> own }, CurseForgeProvider(null))
        val disabled = assertFailsWith<ResponseStatusException> { without.compatibleVersions("curseforge:7", "1.21.1", "neoforge") }
        assertEquals(HttpStatus.NOT_FOUND, disabled.statusCode)
        assertFailsWith<IllegalArgumentException> { service.compatibleVersions("curseforge:../x", "1.21.1", "neoforge") }
    }
}
