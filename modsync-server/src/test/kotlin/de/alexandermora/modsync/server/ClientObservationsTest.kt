package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.ClientActivity
import de.alexandermora.modsync.protocol.ClientModEntry
import de.alexandermora.modsync.server.clientinventory.StoredInstance
import de.alexandermora.modsync.server.clientinventory.observedOnClients
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

/** Verifies which files count as installed by enough clients. */
class ClientObservationsTest {
    private val now = Instant.parse("2026-12-06T12:00:00Z")
    private val shared = "a".repeat(128)
    private val other = "b".repeat(128)

    private fun instance(id: String, age: Duration = Duration.ofMinutes(5), version: String = "1.21.1", loader: String = "neoforge") =
        StoredInstance(id, id, version, loader, ClientActivity.IDLE, null, now.minus(age))

    private fun mod(hash: String, managed: Boolean = false) = ClientModEntry(hash, "$hash.jar", managed = managed)

    private fun observed(instances: List<StoredInstance>, mods: Map<String, List<ClientModEntry>>) =
        observedOnClients(setOf(shared, other), "1.21.1", "NeoForge", instances, mods, now)

    /** One client's own taste proves nothing, however many compatible clients exist. */
    @Test fun oneClientIsNotEnough() {
        assertEquals(emptySet(), observed(listOf(instance("i1")), mapOf("i1" to listOf(mod(shared)))))
    }

    /** Two clients out of two, and two out of three, are enough; two out of five are not. */
    @Test fun theShareOfCompatibleClientsDecides() {
        val have = listOf(mod(shared))
        val three = listOf(instance("i1"), instance("i2"), instance("i3"))
        assertEquals(setOf(shared), observed(three.take(2), mapOf("i1" to have, "i2" to have)))
        assertEquals(setOf(shared), observed(three, mapOf("i1" to have, "i2" to have, "i3" to emptyList())))
        val five = three + listOf(instance("i4"), instance("i5"))
        assertEquals(emptySet(), observed(five, mapOf("i1" to have, "i2" to have)))
        assertEquals(setOf(shared), observed(five, mapOf("i1" to have, "i2" to have, "i3" to have)))
    }

    /** A stale inventory, another Minecraft version or another loader leaves the count, and so do ModSync's own installs. */
    @Test fun onlyFreshCompatibleUnmanagedInstallsCount() {
        val instances = listOf(instance("i1"), instance("stale", Duration.ofHours(25)), instance("old", version = "1.20.1"), instance("fabric", loader = "fabric"), instance("i2"))
        val have = listOf(mod(shared))
        val mods = mapOf("i1" to have, "stale" to have, "old" to have, "fabric" to have, "i2" to have)
        assertEquals(setOf(shared), observed(instances, mods))
        assertEquals(emptySet(), observed(listOf(instance("i1"), instance("i2")), mapOf("i1" to listOf(mod(shared, managed = true)), "i2" to listOf(mod(shared, managed = true)))))
    }

    /** Only the files asked about are reported, and a client listing a hash twice counts once. */
    @Test fun onlyAskedFilesAreReportedOncePerClient() {
        val instances = listOf(instance("i1"), instance("i2"))
        assertEquals(emptySet(), observedOnClients(setOf(other), "1.21.1", "neoforge", instances, mapOf("i1" to listOf(mod(shared)), "i2" to listOf(mod(shared))), now))
        assertEquals(emptySet(), observed(listOf(instance("i1"), instance("i2")), mapOf("i1" to listOf(mod(shared), mod(shared)))))
    }
}
