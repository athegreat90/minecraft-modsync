package de.alexandermora.modsync.protocol

import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals

/** The update messages between server and agent, and compatibility with agents that predate them. */
class UpdateWireTest {
    private val operation = UpdateOperation("new.jar", "a".repeat(128), 2, "https://cdn.modrinth.com/data/p/new.jar", "p", "v2", "old.jar", "b".repeat(128))
    private val plan = UpdatePlan("plan", "server", "scan", "digest", 3, "1.21.1", "neoforge", listOf(operation), "2026-01-01T00:00:00Z", "2026-01-01T00:30:00Z")

    @Test
    fun `a heartbeat from an older agent carries no capabilities`() {
        assertEquals(emptyMap(), wire.decodeFromString<Heartbeat>("""{"protocol":1,"scans":[]}""").capabilities)
    }

    @Test
    fun `a claimed job and its report survive the wire`() {
        val response = UpdateClaimResponse(UpdateClaim("job", UpdateJobKind.ROLLBACK, UpdateJobState.APPLYING, 2, plan, "source"))
        val report = UpdateReport(2, 3, UpdateJobState.RECONCILING, 1, 1, "new.jar", "done", "scan")
        val heartbeat = Heartbeat(capabilities = mapOf("server" to setOf(AgentCapability.MOD_UPDATE)))

        assertEquals(response, wire.decodeFromString<UpdateClaimResponse>(wire.encodeToString(response)))
        assertEquals(report, wire.decodeFromString<UpdateReport>(wire.encodeToString(report)))
        assertEquals(heartbeat, wire.decodeFromString<Heartbeat>(wire.encodeToString(heartbeat)))
    }
}
