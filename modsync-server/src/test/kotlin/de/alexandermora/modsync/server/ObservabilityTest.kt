package de.alexandermora.modsync.server

import de.alexandermora.modsync.curseforge.CurseForge
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.server.config.CurseForgeProvider
import de.alexandermora.modsync.server.observability.Observability
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.jdbc.core.JdbcTemplate
import kotlin.test.assertEquals

/** Verifies the meters published from the database and the provider clients. */
class ObservabilityTest {
    /** The user-created gauge follows the database, and the client counters carry no identifiers. */
    @Test fun registeredModsAndModrinthCountersArePublished() {
        val db = Mockito.mock(JdbcTemplate::class.java) { call -> if ("user_created_mods" in call.arguments.firstOrNull().toString()) 3L else 0L }
        val meters = SimpleMeterRegistry()

        Observability(db, meters, Modrinth(), CurseForgeProvider(CurseForge("fixture-only-key"))).refresh()

        assertEquals(3.0, meters.get("modsync.usercreated.registered").gauge().value())
        listOf("modsync.modrinth.requests", "modsync.modrinth.failures", "modsync.curseforge.requests", "modsync.curseforge.failures")
            .forEach { assertEquals(0.0, meters.get(it).functionCounter().count()) }
        listOf("modsync.modrinth.cache", "modsync.curseforge.cache").forEach { name ->
            listOf("hit", "miss").forEach {
                assertEquals(
                    0.0,
                    meters
                        .get(name)
                        .tag("result", it)
                        .functionCounter()
                        .count()
                )
            }
        }
    }
}
