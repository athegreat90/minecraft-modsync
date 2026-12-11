package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.UpdateStatus
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.inventory.MinecraftServer
import de.alexandermora.modsync.server.modupdate.ModUpdateCheck
import de.alexandermora.modsync.server.modupdate.ModUpdateCheckRepository
import de.alexandermora.modsync.server.modupdate.ModUpdateDiscovery
import de.alexandermora.modsync.server.modupdate.ModUpdateEntry
import de.alexandermora.modsync.server.modupdate.ModUpdateService
import de.alexandermora.modsync.server.modupdate.UpdateTarget
import kotlinx.serialization.encodeToString
import org.mockito.Mockito
import java.time.Instant
import java.util.Optional
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Verifies that checks are stored, merged and reported as stale when the inventory moved on. */
class ModUpdateServiceTest {
    private val inventory = Mockito.mock(InventoryService::class.java)
    private val discovery = Mockito.mock(ModUpdateDiscovery::class.java)
    private val checks = Mockito.mock(ModUpdateCheckRepository::class.java)
    private val service = ModUpdateService(inventory, discovery, checks)
    private val server = MinecraftServer(id = "srv", name = "s", minecraftVersion = "1.21.1", loader = "neoforge", snapshotId = "scan-2")
    private val entries = listOf(ModEntry("a.jar", "a".repeat(128), 1))
    private val results = listOf(ModUpdateEntry("a.jar", "a".repeat(128), "a", UpdateStatus.UP_TO_DATE))
    private val target = UpdateTarget("1.21.1", "neoforge")

    init {
        Mockito.`when`(inventory.server("srv")).thenReturn(server)
        Mockito.`when`(inventory.acceptedSnapshot("srv")).thenReturn("scan-2")
        Mockito.`when`(inventory.entries("scan-2")).thenReturn(entries)
        Mockito.`when`(checks.findById("srv")).thenReturn(Optional.empty())
    }

    @AfterTest
    fun stop() = service.shutdown()

    private fun saved(): ModUpdateCheck =
        Mockito
            .mockingDetails(checks)
            .invocations
            .single { it.method.name == "save" }
            .getArgument(0)

    @Test
    fun `a check stores the results of the accepted snapshot`() {
        Mockito.`when`(discovery.discover("srv", target, entries, true)).thenReturn(results)

        service.check("srv", true)

        assertEquals("scan-2", saved().scanId)
        assertEquals(wire.encodeToString(results), saved().payload)
    }

    @Test
    fun `nothing is reported before the first check`() {
        val view = service.view("srv")

        assertNull(view.checkedAt)
        assertFalse(view.stale)
        assertEquals(emptyList(), view.entries)
    }

    @Test
    fun `results of an older snapshot are stale`() {
        val old = ModUpdateCheck("srv", "scan-1", Instant.parse("2026-01-01T00:00:00Z"), wire.encodeToString(results))
        Mockito.`when`(checks.findById("srv")).thenReturn(Optional.of(old))

        val view = service.view("srv")

        assertTrue(view.stale)
        assertEquals(results, view.entries)
        assertEquals("2026-01-01T00:00:00Z", view.checkedAt)
    }

    @Test
    fun `a second request joins the running check and a failure is visible`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        Mockito.`when`(discovery.discover("srv", target, entries, false)).thenAnswer {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            error("provider code broke")
        }

        assertTrue(service.requestCheck("srv", false))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        assertFalse(service.requestCheck("srv", false))
        assertTrue(service.view("srv").checking)

        release.countDown()
        val finished = CountDownLatch(1)
        Thread {
            while (service.view("srv").checking) Thread.onSpinWait()
            finished.countDown()
        }.start()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertTrue(service.view("srv").failed)
    }
}
