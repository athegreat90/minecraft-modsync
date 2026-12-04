package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.protocol.PublishRequest
import de.alexandermora.modsync.protocol.SyncReport
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.inventory.ClassificationOverride
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.inventory.InventorySnapshot
import de.alexandermora.modsync.server.inventory.MinecraftServer
import de.alexandermora.modsync.server.inventory.MinecraftServerRepository
import de.alexandermora.modsync.server.manifest.ManifestRevisionRepository
import de.alexandermora.modsync.server.manifest.ManifestService
import de.alexandermora.modsync.server.manifest.ServerManifestRepository
import de.alexandermora.modsync.server.manifest.SynchronizationHistoryRepository
import org.mockito.Mockito
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Verifies manifest lookups and client reports without a database. */
class ManifestServiceTest {
    private val serverId = "11111111-1111-1111-1111-111111111111"
    private val inventory = Mockito.mock(InventoryService::class.java)
    private val servers = Mockito.mock(MinecraftServerRepository::class.java)
    private val modrinth = Mockito.mock(Modrinth::class.java)
    private val knowledge = FakeKnowledge()
    private val service =
        ManifestService(
            inventory,
            servers,
            Mockito.mock(ServerManifestRepository::class.java),
            Mockito.mock(ManifestRevisionRepository::class.java),
            Mockito.mock(SynchronizationHistoryRepository::class.java),
            modrinth,
            Mockito.mock(AuditService::class.java),
            knowledge
        )

    /** A verified hash is previewed from the knowledge base, and publishing records the manifest. */
    @Test
    fun verifiedArtifactsNeedNoModrinthAndPublicationsAreRecorded() {
        val hash = "a".repeat(128)
        val scan = "22222222-2222-2222-2222-222222222222"
        val server = MinecraftServer(id = serverId, minecraftVersion = "1.21.1", loader = "neoforge", snapshotId = scan)
        val artifact = Artifact("p", "v1", "p.jar", hash, 1, "https://cdn.modrinth.com/data/p/p.jar", setOf("1.21.1"), setOf("neoforge"), Classification.UNKNOWN)
        knowledge.identities[hash] = artifact
        Mockito.`when`(inventory.server(serverId)).thenReturn(server)
        Mockito.`when`(inventory.committedSnapshot(scan)).thenReturn(InventorySnapshot(id = scan, serverId = serverId, digest = "d".repeat(128)))
        Mockito.`when`(inventory.entries(scan)).thenReturn(listOf(ModEntry("p.jar", hash, 1)))
        Mockito.`when`(inventory.overridesFor(serverId)).thenReturn(mapOf(hash to ClassificationOverride(serverId, hash, "BOTH_REQUIRED", "Checked")))
        Mockito.`when`(servers.lockById(serverId)).thenReturn(server)

        val candidate = service.preview(serverId, PublishRequest(scan, listOf(artifact.copy(classification = Classification.BOTH_REQUIRED))))
        service.publish("admin", candidate, scan)

        Mockito.verifyNoInteractions(modrinth)
        assertEquals(listOf(candidate), knowledge.recorded)
    }

    /** Only known result statuses are accepted. */
    @Test
    fun reportRejectsUnknownStatus() {
        assertFailsWith<IllegalArgumentException> { service.report("device", SyncReport(serverId, 1, "DONE")) }
    }

    /** Reporting against a revision that was never published is a 404. */
    @Test
    fun reportRequiresPublishedRevision() {
        val error = assertFailsWith<ResponseStatusException> { service.report("device", SyncReport(serverId, 1, "SUCCESS")) }
        assertEquals(HttpStatus.NOT_FOUND, error.statusCode)
    }

    /** A server without any published manifest has nothing to load. */
    @Test
    fun missingManifestIsNotFound() {
        val error = assertFailsWith<ResponseStatusException> { service.manifest(serverId, null) }
        assertEquals(HttpStatus.NOT_FOUND, error.statusCode)
    }
}
