package de.alexandermora.modsync.server

import de.alexandermora.modsync.curseforge.CurseForge
import de.alexandermora.modsync.curseforge.CurseForgeUnavailable
import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Dependency
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.modrinth.ModrinthUnavailable
import de.alexandermora.modsync.protocol.PublishRequest
import de.alexandermora.modsync.protocol.SyncReport
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.config.CurseForgeProvider
import de.alexandermora.modsync.server.inventory.ClassificationOverride
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.inventory.InventorySnapshot
import de.alexandermora.modsync.server.inventory.MinecraftServer
import de.alexandermora.modsync.server.inventory.MinecraftServerRepository
import de.alexandermora.modsync.server.manifest.ManifestRevisionRepository
import de.alexandermora.modsync.server.manifest.ManifestService
import de.alexandermora.modsync.server.manifest.ServerManifestRepository
import de.alexandermora.modsync.server.manifest.SynchronizationHistoryRepository
import de.alexandermora.modsync.server.usercreated.UserCreatedMatch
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
    private val curseForge = Mockito.mock(CurseForge::class.java)
    private val own = mutableMapOf<String, UserCreatedMatch>()
    private val service =
        ManifestService(
            inventory,
            servers,
            Mockito.mock(ServerManifestRepository::class.java),
            Mockito.mock(ManifestRevisionRepository::class.java),
            Mockito.mock(SynchronizationHistoryRepository::class.java),
            modrinth,
            Mockito.mock(AuditService::class.java),
            knowledge,
            CurseForgeProvider(curseForge),
            { _, _ -> own }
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

    /** A preview mixing verified and new hashes asks Modrinth only for the new one. */
    @Test
    fun previewAsksOnlyForUnverifiedHashes() {
        val old = "a".repeat(128)
        val new = "b".repeat(128)
        val scan = "22222222-2222-2222-2222-222222222222"

        fun artifact(
            project: String,
            hash: String
        ) = Artifact(project, "v1", "$project.jar", hash, 1, "https://cdn.modrinth.com/data/$project/x.jar", setOf("1.21.1"), setOf("neoforge"), Classification.UNKNOWN)
        knowledge.identities[old] = artifact("p", old)
        Mockito.`when`(modrinth.artifacts(listOf(new))).thenReturn(mapOf(new to artifact("q", new)))
        Mockito.`when`(inventory.server(serverId)).thenReturn(MinecraftServer(id = serverId, minecraftVersion = "1.21.1", loader = "neoforge", snapshotId = scan))
        Mockito.`when`(inventory.committedSnapshot(scan)).thenReturn(InventorySnapshot(id = scan, serverId = serverId, digest = "d".repeat(128)))
        Mockito.`when`(inventory.entries(scan)).thenReturn(listOf(ModEntry("p.jar", old, 1), ModEntry("q.jar", new, 1)))
        Mockito.`when`(inventory.overridesFor(serverId)).thenReturn(listOf(old, new).associateWith { ClassificationOverride(serverId, it, "BOTH_REQUIRED", "Checked") })

        val candidate = service.preview(serverId, PublishRequest(scan, listOf(artifact("p", old), artifact("q", new)).map { it.copy(classification = Classification.BOTH_REQUIRED) }))

        assertEquals(listOf("p", "q"), candidate.artifacts.map { it.projectId })
        Mockito.verify(modrinth).artifacts(listOf(new))
    }

    /** A preview that cannot ask Modrinth is a temporary failure; one Modrinth does not know is refused. */
    @Test
    fun previewTellsAnOutageFromAnUnknownFile() {
        val hash = "a".repeat(128)
        val request = previewable(hash)
        Mockito.`when`(modrinth.artifacts(listOf(hash))).thenThrow(ModrinthUnavailable("down")).thenReturn(emptyMap())

        val outage = assertFailsWith<ResponseStatusException> { service.preview(serverId, request) }
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, outage.statusCode)
        val unknown = assertFailsWith<ResponseStatusException> { service.preview(serverId, request) }
        assertEquals(HttpStatus.CONFLICT, unknown.statusCode)
    }

    /** A registration or approval made after the preview refuses the publication. */
    @Test
    fun publicationAfterAPolicyChangeIsRefused() {
        val hash = "a".repeat(128)
        val request = previewable(hash)
        knowledge.identities[hash] = request.artifacts.single()
        val server = inventory.server(serverId)
        Mockito.`when`(servers.lockById(serverId)).thenReturn(server)
        val candidate = service.preview(serverId, request)
        server.policyRevision += 1

        val refused = assertFailsWith<ResponseStatusException> { service.publish("admin", candidate, request.scanId) }

        assertEquals(HttpStatus.CONFLICT, refused.statusCode)
        assertEquals("Classification policy changed; preview again", refused.reason)
        assertEquals(emptyList(), knowledge.recorded)
        server.policyRevision -= 1
        service.publish("admin", candidate, request.scanId)
        assertEquals(listOf(candidate), knowledge.recorded)
    }

    /** Pending approvals complete a preview only for the caller that passes them, and never replace a stored approval. */
    @Test
    fun pendingApprovalsAreTransientAndDoNotReplaceStoredOnes() {
        val hash = "a".repeat(128)
        val request = previewable(hash)
        knowledge.identities[hash] = request.artifacts.single()
        val pending = mapOf(hash to ClassificationOverride(serverId, hash, "SERVER_ONLY", "Automatically"))
        Mockito.`when`(inventory.overridesFor(serverId)).thenReturn(emptyMap())

        fun classification() =
            service
                .preview(serverId, request, pending)
                .artifacts
                .single()
                .classification

        assertFailsWith<ResponseStatusException> { service.preview(serverId, request) }
        assertEquals(Classification.SERVER_ONLY, classification())
        Mockito.`when`(inventory.overridesFor(serverId)).thenReturn(mapOf(hash to ClassificationOverride(serverId, hash, "BOTH_REQUIRED", "Checked")))
        assertEquals(Classification.BOTH_REQUIRED, classification())
    }

    /** Prepares a server with one scanned, approved, downloadable file and returns the request that previews it. */
    private fun previewable(hash: String): PublishRequest {
        val scan = "22222222-2222-2222-2222-222222222222"
        val artifact = Artifact("p", "v1", "p.jar", hash, 1, "https://cdn.modrinth.com/data/p/p.jar", setOf("1.21.1"), setOf("neoforge"), Classification.BOTH_REQUIRED)
        Mockito.`when`(inventory.server(serverId)).thenReturn(MinecraftServer(id = serverId, minecraftVersion = "1.21.1", loader = "neoforge", snapshotId = scan))
        Mockito.`when`(inventory.committedSnapshot(scan)).thenReturn(InventorySnapshot(id = scan, serverId = serverId, digest = "d".repeat(128)))
        Mockito.`when`(inventory.entries(scan)).thenReturn(listOf(ModEntry("p.jar", hash, 1)))
        Mockito.`when`(inventory.overridesFor(serverId)).thenReturn(mapOf(hash to ClassificationOverride(serverId, hash, "BOTH_REQUIRED", "Checked")))
        return PublishRequest(scan, listOf(artifact))
    }

    /** What the request claims about a CurseForge file is replaced by what CurseForge confirms. */
    @Test
    fun curseForgeArtifactsAreRebuiltFromCurseForge() {
        val file = ModEntry("c.jar", "a".repeat(128), 1)
        val request = scanned(file to curseForgeArtifact(7, file).copy(pageUrl = "https://evil.example/", fileName = "claimed.jar"))
        Mockito.`when`(curseForge.identify(listOf(file))).thenReturn(mapOf(file.sha512 to listOf(curseForgeArtifact(7, file))))

        val published = service.preview(serverId, request).artifacts.single()

        assertEquals("https://www.curseforge.com/minecraft/mc-mods/c7/files/1", published.pageUrl)
        assertEquals("c.jar", published.fileName)
        assertEquals(Classification.BOTH_REQUIRED, published.classification)
    }

    /** A CurseForge file already verified needs no further request. */
    @Test
    fun storedCurseForgeIdentitiesNeedNoRequest() {
        val file = ModEntry("c.jar", "a".repeat(128), 1)
        knowledge.identities[file.sha512] = curseForgeArtifact(7, file)

        service.preview(serverId, scanned(file to curseForgeArtifact(7, file)))

        Mockito.verifyNoInteractions(curseForge)
    }

    /** An outage is temporary; a project CurseForge does not confirm for the file is refused. */
    @Test
    fun previewRefusesWhatCurseForgeDoesNotConfirm() {
        val file = ModEntry("c.jar", "a".repeat(128), 1)
        val request = scanned(file to curseForgeArtifact(7, file))
        Mockito
            .`when`(curseForge.identify(listOf(file)))
            .thenThrow(CurseForgeUnavailable("down"))
            .thenReturn(mapOf(file.sha512 to listOf(curseForgeArtifact(8, file))))

        val outage = assertFailsWith<ResponseStatusException> { service.preview(serverId, request) }
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, outage.statusCode)
        val other = assertFailsWith<ResponseStatusException> { service.preview(serverId, request) }
        assertEquals(HttpStatus.CONFLICT, other.statusCode)
    }

    /** A user-created file cannot be published as a provider's file, and nobody is asked about it. */
    @Test
    fun userCreatedFilesAreNeverVerifiedExternally() {
        val hash = "a".repeat(128)
        val request = previewable(hash)
        own[hash] = UserCreatedMatch(1, null, null)

        val refused = assertFailsWith<ResponseStatusException> { service.preview(serverId, request) }

        assertEquals("A user-created file can only be published as a manual artifact", refused.reason)
        Mockito.verifyNoInteractions(modrinth, curseForge)
    }

    /** A link on a manual artifact was never verified, so it is not published. */
    @Test
    fun manualArtifactsCarryNoLink() {
        val file = ModEntry("m.jar", "a".repeat(128), 1)
        val manual = downloadable("m", file).copy(url = null, pageUrl = "https://evil.example/")

        assertEquals(
            null,
            service
                .preview(serverId, scanned(file to manual))
                .artifacts
                .single()
                .pageUrl
        )
    }

    /** A CurseForge dependency is satisfied by a Modrinth file that is verifiably the same project's file. */
    @Test
    fun curseForgeDependenciesAcceptTheSameFileFromModrinth() {
        val mod = ModEntry("c.jar", "a".repeat(128), 1)
        val library = ModEntry("lib.jar", "b".repeat(128), 1)
        val dependent = curseForgeArtifact(7, mod).copy(dependencies = listOf(Dependency("curseforge:9")))
        knowledge.identities[mod.sha512] = dependent
        knowledge.identities[library.sha512] = downloadable("lib", library)
        Mockito.`when`(curseForge.identify(listOf(library))).thenReturn(mapOf(library.sha512 to listOf(curseForgeArtifact(9, library))))

        val candidate = service.preview(serverId, scanned(mod to dependent, library to downloadable("lib", library)))

        assertEquals(
            listOf("lib"),
            candidate.artifacts
                .first()
                .dependencies
                .map { it.projectId }
        )
    }

    /** A downloadable Modrinth artifact for a scanned file. */
    private fun downloadable(
        project: String,
        file: ModEntry
    ) = Artifact(project, "v1", file.fileName, file.sha512, file.size, "https://cdn.modrinth.com/data/$project/x.jar", setOf("1.21.1"), setOf("neoforge"), Classification.BOTH_REQUIRED)

    /** A CurseForge artifact for a scanned file. */
    private fun curseForgeArtifact(
        id: Int,
        file: ModEntry
    ) = downloadable("curseforge:$id", file).copy(url = null, pageUrl = "https://www.curseforge.com/minecraft/mc-mods/c$id/files/1")

    /** Prepares a server with the scanned and approved files and returns the request that previews their artifacts. */
    private fun scanned(vararg files: Pair<ModEntry, Artifact>): PublishRequest {
        val scan = "22222222-2222-2222-2222-222222222222"
        Mockito.`when`(inventory.server(serverId)).thenReturn(MinecraftServer(id = serverId, minecraftVersion = "1.21.1", loader = "neoforge", snapshotId = scan))
        Mockito.`when`(inventory.committedSnapshot(scan)).thenReturn(InventorySnapshot(id = scan, serverId = serverId, digest = "d".repeat(128)))
        Mockito.`when`(inventory.entries(scan)).thenReturn(files.map { it.first })
        Mockito.`when`(inventory.overridesFor(serverId)).thenReturn(files.associate { it.first.sha512 to ClassificationOverride(serverId, it.first.sha512, "BOTH_REQUIRED", "Checked") })
        return PublishRequest(scan, files.map { it.second })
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
