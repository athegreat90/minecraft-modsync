package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Dependency
import de.alexandermora.modsync.domain.DependencyKind
import de.alexandermora.modsync.domain.ModRelease
import de.alexandermora.modsync.domain.ReleaseType
import de.alexandermora.modsync.domain.UpdateStatus
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.inventory.InventorySnapshot
import de.alexandermora.modsync.server.inventory.MinecraftServer
import de.alexandermora.modsync.server.modupdate.ModUpdateDiscovery
import de.alexandermora.modsync.server.modupdate.ModUpdateEntry
import de.alexandermora.modsync.server.modupdate.ModUpdatePlanRequest
import de.alexandermora.modsync.server.modupdate.ModUpdatePlans
import de.alexandermora.modsync.server.modupdate.ModUpdateService
import de.alexandermora.modsync.server.modupdate.ModUpdateStore
import de.alexandermora.modsync.server.modupdate.ModUpdateView
import de.alexandermora.modsync.server.modupdate.UpdateChoice
import de.alexandermora.modsync.server.modupdate.UpdateTarget
import org.mockito.Mockito
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Verifies that a dry run only yields a plan when the resulting mod set is consistent. */
class ModUpdatePlansTest {
    private val updates = Mockito.mock(ModUpdateService::class.java)
    private val inventory = Mockito.mock(InventoryService::class.java)
    private val discovery = Mockito.mock(ModUpdateDiscovery::class.java)
    private val knowledge = FakeKnowledge()
    private val plans = ModUpdatePlans(updates, inventory, discovery, knowledge, Mockito.mock(ModUpdateStore::class.java))
    private val id = "00000000-0000-0000-0000-000000000001"
    private val scan = "00000000-0000-0000-0000-000000000002"
    private val target = UpdateTarget("1.21.1", "neoforge")

    private fun hash(letter: Char) = letter.toString().repeat(128)

    private fun release(
        file: String,
        type: ReleaseType = ReleaseType.RELEASE,
        vararg dependencies: Dependency
    ) = ModRelease("$file-id", "2", type, "2026-01-02T00:00:00Z", file, 20, hash('c'), "https://cdn.modrinth.com/data/p/$file", dependencies = dependencies.toList())

    private fun installed(
        letter: Char,
        update: ModRelease? = null
    ) = ModUpdateEntry(
        "$letter.jar",
        hash(letter),
        "$letter",
        if (update == null) UpdateStatus.UP_TO_DATE else UpdateStatus.UPDATE_AVAILABLE,
        "MODRINTH",
        "project-$letter",
        "1",
        "version-$letter",
        update
    )

    private fun preview(
        vararg entries: ModUpdateEntry,
        stale: Boolean = false
    ) = run {
        Mockito.`when`(updates.view(id)).thenReturn(ModUpdateView(id, "1.21.1", "neoforge", null, false, "2026-01-01T00:00:00Z", stale, false, entries.toList()))
        Mockito.`when`(inventory.server(id)).thenReturn(MinecraftServer(id = id, name = "s", minecraftVersion = "1.21.1", loader = "neoforge", snapshotId = scan))
        Mockito.`when`(inventory.acceptedSnapshot(id)).thenReturn(scan)
        Mockito.`when`(inventory.committedSnapshot(scan)).thenReturn(InventorySnapshot(id = scan, digest = hash('d')))
        val choices = entries.mapNotNull { entry -> entry.stable?.let { UpdateChoice(entry.sha512, it.versionId) } }
        plans.preview("admin", id, ModUpdatePlanRequest(choices))
    }

    @Test
    fun `a missing required dependency is added to the plan`() {
        val library = release("library.jar")
        Mockito.`when`(discovery.newestStable("library", target)).thenReturn(library)

        val plan = assertNotNull(preview(installed('a', release("a-2.jar", dependencies = arrayOf(Dependency("library", null, DependencyKind.REQUIRED))))).plan)

        assertEquals(listOf("a-2.jar" to "a.jar", "library.jar" to null), plan.operations.map { it.fileName to it.replaces })
    }

    @Test
    fun `a dependency that cannot be added blocks the plan`() {
        val result = preview(installed('a', release("a-2.jar", dependencies = arrayOf(Dependency("library", null, DependencyKind.REQUIRED)))))

        assertNull(result.plan)
        assertEquals(listOf("Required project library could not be added automatically. It may have no stable Modrinth release, or Modrinth did not answer; try again later"), result.problems)
    }

    @Test
    fun `incompatibilities and pinned versions are checked in both directions`() {
        knowledge.identities[hash('b')] =
            Artifact(
                "project-b",
                "version-b",
                "b.jar",
                hash('b'),
                1,
                null,
                setOf("1.21.1"),
                setOf("neoforge"),
                Classification.UNKNOWN,
                dependencies = listOf(Dependency("project-a", "version-a", DependencyKind.REQUIRED))
            )
        val update = release("a-2.jar", dependencies = arrayOf(Dependency("project-b", null, DependencyKind.INCOMPATIBLE)))

        val result = preview(installed('a', update), installed('b'))

        assertEquals(
            listOf("a-2.jar is incompatible with project project-b", "b.jar needs version version-a of project project-a"),
            result.problems
        )
    }

    @Test
    fun `file name collisions and unverifiable downloads are refused`() {
        val collision = preview(installed('a', release("B.jar")), installed('b'))
        assertEquals(listOf("B.jar would overwrite a file that is not being updated"), collision.problems)

        val twice = preview(installed('a', release("same.jar")), installed('b', release("same.jar")))
        assertEquals(listOf("Several selected mods use the file name same.jar"), twice.problems)

        val elsewhere = preview(installed('a', release("a-2.jar").copy(url = "https://example.com/a.jar")))
        assertEquals(listOf("a-2.jar cannot be downloaded and verified automatically"), elsewhere.problems)
    }

    @Test
    fun `a beta needs the channel that allows it and a stale check needs a new one`() {
        val beta = preview(installed('a', release("a-2.jar", ReleaseType.BETA)))
        assertEquals(listOf("a: beta releases need explicit approval"), beta.problems)

        val stale = preview(installed('a', release("a-2.jar")), stale = true)
        assertEquals(listOf("The inventory changed; check for updates again"), stale.problems)
    }
}
