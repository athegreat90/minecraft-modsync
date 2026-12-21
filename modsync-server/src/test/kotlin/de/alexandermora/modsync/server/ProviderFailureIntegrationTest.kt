package de.alexandermora.modsync.server

import de.alexandermora.modsync.curseforge.CurseForgeUnavailable
import de.alexandermora.modsync.modrinth.ModrinthUnavailable
import de.alexandermora.modsync.protocol.ProviderBudget
import de.alexandermora.modsync.protocol.ProviderDecodingError
import de.alexandermora.modsync.protocol.ProviderHttpError
import de.alexandermora.modsync.protocol.ProviderRateLimited
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What a client gets over the public REST API when a mod provider fails synchronously: a typed `Failure` body with a
 * stable code, never provider or transport details, within the 45-second end-to-end budget, and no write of any kind.
 * The provider client of the application is the harness's Mockito spy, made to throw the exceptions the real client
 * throws, including causes wrapped by other exceptions.
 */
class ProviderFailureIntegrationTest : ProfileApiHarness() {
    /** One provider failure and the answer it must produce; [error] builds a fresh exception per use. */
    data class Case(
        val label: String,
        val status: Int,
        val code: String,
        val retry: String? = null,
        val error: () -> Throwable
    ) {
        override fun toString() = label
    }

    private fun stubProvider(error: Throwable?) {
        fun failIfRequested() {
            if (error == null) return
            check((ProviderBudget.remainingMillis() ?: 0L) in 1L..40_000L)
            throw error
        }
        Mockito
            .doAnswer { call ->
                failIfRequested()
                call.callRealMethod()
            }.`when`(modrinth)
            .project(anyString())
        Mockito
            .doAnswer {
                failIfRequested()
                emptyList<JsonObject>()
            }.`when`(modrinth)
            .compatibleVersions(anyString(), anyString(), anyString(), anyBoolean())
    }

    /** Every failure the provider client can report, with the answer the API must give. */
    fun faults(): List<Case> {
        val detail = "internal-detail-marker http://127.0.0.1:9/project/x"
        return listOf(
            Case("upstream 404", 502, "PROVIDER_NOT_FOUND") { ProviderHttpError(404, "Modrinth HTTP 404 $detail") },
            Case("refused", 502, "PROVIDER_ERROR") { ProviderHttpError(403, detail) },
            Case("wrapped refusal", 502, "PROVIDER_ERROR") {
                ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, detail, CurseForgeUnavailable(detail, ProviderHttpError(403, detail)))
            },
            Case("malformed", 502, "PROVIDER_ERROR") { ModrinthUnavailable(detail, ProviderDecodingError()) },
            Case("limited", 429, "PROVIDER_RATE_LIMITED", "30") { ModrinthUnavailable(detail, ProviderRateLimited(detail)) },
            Case("retry", 429, "PROVIDER_RATE_LIMITED", "7") { ModrinthUnavailable(detail, ProviderRateLimited(detail, 7)) },
            Case("outage", 503, "PROVIDER_UNAVAILABLE") { ModrinthUnavailable(detail, ConnectException(detail)) },
            Case("timeout", 504, "PROVIDER_TIMEOUT") { ModrinthUnavailable(detail, HttpTimeoutException(detail)) },
            Case("nested", 504, "PROVIDER_TIMEOUT") { ModrinthUnavailable(detail, IOException(detail, SocketTimeoutException(detail))) }
        )
    }

    /** Updates expose only the typed failure and recover without restart. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("faults")
    fun versionLookupsAnswerTheProviderContractAndRecover(case: Case) {
        stubProvider(case.error())

        assertContract(case) { updates() }

        stubProvider(null)
        val recovered = updates()
        assertEquals(200, recovered.status, recovered.body)
        assertEquals("[]", recovered.body)
    }

    /**
     * A refused save writes nothing: the profile stored before keeps its content, a new profile does not appear, no
     * audit event is added, and the same saves succeed once the provider answers again.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("faults")
    fun aSaveRefusedForAProviderFaultWritesNothingAndRecovers(case: Case) {
        stubProvider(null)
        val stored = UUID.randomUUID().toString()
        val created = UUID.randomUUID().toString()
        val original = listOf(artifact("kept"))
        assertEquals(200, put(alice, profile(stored, "first", original)).status)
        stubProvider(case.error())

        assertContract(case) { put(alice, profile(stored, "second", listOf(artifact("kept"), artifact("added")))) }
        assertContract(case) { put(alice, profile(created, "new", listOf(artifact("added")))) }

        assertEquals(1, auditCalls.get(), "a refused save reached its audit event")
        assertNothingCommitted(created)
        assertStored(stored, alice, original, name = "first")

        stubProvider(null)
        val saved = put(alice, profile(created, "new", listOf(artifact("added"))))
        assertEquals(200, saved.status, saved.body)
        assertStored(created, alice, listOf(artifact("added")), name = "new")
        assertEquals(2, savedAudits())
    }

    /** A server without CurseForge answers a CurseForge project locally with 404, whatever Modrinth is doing. */
    @Test
    fun aDisabledCurseForgeStaysALocal404() {
        stubProvider(ModrinthUnavailable("Modrinth is down", null))

        val answer = call("GET", "/api/v1/mods/curseforge:7/updates?minecraft=1.21.1&loader=neoforge", alice.token)

        assertEquals(404, answer.status, answer.body)
        Mockito.verify(modrinth, Mockito.never()).compatibleVersions(anyString(), anyString(), anyString(), anyBoolean())
    }

    private fun updates() = call("GET", "/api/v1/mods/sodium/updates?minecraft=1.21.1&loader=neoforge", alice.token)

    private fun assertContract(case: Case, request: () -> Answer) {
        val started = System.nanoTime()
        val answer = request()
        val took = Duration.ofNanos(System.nanoTime() - started)
        assertEquals(case.status, answer.status, "${case.label}: ${answer.body}")
        assertEquals(case.code, failure(answer).code, "${case.label}: ${answer.body}")
        assertTrue(failure(answer).correlationId.isNotBlank(), "${case.label}: no correlation id")
        assertTrue(took <= Duration.ofSeconds(45), "${case.label} took $took")
        assertEquals(case.retry, answer.retryAfter)
        assertEquals(answer.correlation, failure(answer).correlationId)
        listOf("internal-detail", "127.0.0.1", "http://", "exception", "sql", "jdbc", "connection refused", "read timed out").forEach {
            assertFalse(answer.body.contains(it, ignoreCase = true), "${case.label}: '$it' leaked: ${answer.body}")
        }
    }
}
