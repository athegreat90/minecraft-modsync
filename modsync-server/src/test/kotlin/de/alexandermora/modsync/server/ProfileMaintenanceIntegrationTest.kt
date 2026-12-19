package de.alexandermora.modsync.server

import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Maintenance mode keeps its existing answer to a profile save: a plain 503 from the request filter, before any
 * authentication, without the `Failure` body or `Retry-After` header the profile save's own 503 answers carry.
 */
class ProfileMaintenanceIntegrationTest : ProfileApiHarness() {
    override val maintenance = true

    @Test
    fun maintenanceAnswersAPlain503() {
        val id = UUID.randomUUID().toString()
        val body = """{"id":"$id","name":"p","artifacts":[]}"""

        listOf(null, "not-a-token").forEach { token ->
            val answer = call("PUT", "/api/v1/personal/$id", token, body)

            assertEquals(503, answer.status, answer.body)
            assertNull(answer.retryAfter)
            assertFalse(answer.body.contains("PROFILE_SAVE_BUSY") || answer.body.contains("PROVIDER_UNAVAILABLE"), answer.body)
            assertFalse(answer.body.contains("\"code\""), "maintenance answered a Failure body: ${answer.body}")
        }
        assertEquals(0, count("SELECT COUNT(*) FROM personal_profiles"))
    }
}
