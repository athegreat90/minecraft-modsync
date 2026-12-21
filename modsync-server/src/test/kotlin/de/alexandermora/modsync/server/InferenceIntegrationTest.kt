package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.ProviderEnvironment
import de.alexandermora.modsync.domain.PublicationPolicy
import de.alexandermora.modsync.domain.SideSupport
import de.alexandermora.modsync.server.knowledge.ProjectOrigin
import de.alexandermora.modsync.server.knowledge.RememberedProject
import de.alexandermora.modsync.server.publication.AutoPublicationService
import de.alexandermora.modsync.server.publication.EnvironmentResolution
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Verifies what classifies a file nobody decided about: the provider's declaration and what clients installed. */
class InferenceIntegrationTest : PublicationFixture() {
    private fun origin(server: String) = db.queryForObject("SELECT origin FROM project_classification WHERE server_id = ? AND project_id = 'p'", String::class.java, server)

    private fun declare(client: SideSupport, server: SideSupport) {
        declared["p"] = EnvironmentResolution.Declared(ProviderEnvironment(client, server))
    }

    /** A project nobody decided is classified from what Modrinth declares, recorded as such, and published without a person. */
    @Test fun providerDeclarationClassifiesANewProjectAndIsRemembered() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashB, 1))
        artifact("p", hashB)
        declare(SideSupport.REQUIRED, SideSupport.OPTIONAL)
        val manifests = FakeManifests()

        assertEquals("PUBLISHED", evaluate(service(manifests), scan))

        assertEquals(
            Classification.CLIENT_REQUIRED,
            manifests.published
                .single()
                .artifacts
                .single()
                .classification
        )
        assertEquals(listOf("p"), environmentsAsked)
        assertEquals("PROVIDER", origin(server))
        val approval = inventory.overridesFor(server).getValue(hashB)
        assertEquals("AUTO", approval.source)
        assertTrue(approval.reason.contains("client_side=required, server_side=optional"), approval.reason)
    }

    /** What the server remembers about a project is not asked of the provider again, so an outage cannot undo it. */
    @Test fun aRememberedProjectIsNotAskedOfTheProviderAgain() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashB, 1))
        artifact("p", hashB)
        tx.execute { projects.remember(server, listOf(RememberedProject("p", Classification.CLIENT_OPTIONAL, ProjectOrigin.PROVIDER, "earlier"))) }
        declared["p"] = EnvironmentResolution.Unavailable
        val manifests = FakeManifests()

        assertEquals("PUBLISHED", evaluate(service(manifests), scan))

        assertTrue(environmentsAsked.isEmpty())
        assertEquals(
            Classification.CLIENT_OPTIONAL,
            manifests.published
                .single()
                .artifacts
                .single()
                .classification
        )
    }

    /** An administrator's approval of the exact file is never second-guessed by the provider. */
    @Test fun anApprovedFileIsNotAskedOfTheProvider() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashB, 1))
        artifact("p", hashB)
        db.update("INSERT INTO classification_overrides (server_id, sha512, classification, reason) VALUES (?,?,?,?)", server, hashB, "SERVER_ONLY", "mine")
        declare(SideSupport.REQUIRED, SideSupport.REQUIRED)
        val manifests = FakeManifests()

        assertEquals("PUBLISHED", evaluate(service(manifests), scan))

        assertTrue(environmentsAsked.isEmpty())
        assertEquals(
            Classification.SERVER_ONLY,
            manifests.published
                .single()
                .artifacts
                .single()
                .classification
        )
        assertEquals(
            Classification.SERVER_ONLY,
            inventory
                .overridesFor(server)
                .getValue(hashB)
                .classification
                .let(Classification::valueOf)
        )
    }

    /** A project that declares nothing usable, and that no client installed, still needs a person. */
    @Test fun anUndeclaredProjectStillNeedsReview() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashB, 1))
        artifact("p", hashB)

        assertEquals("REVIEW_REQUIRED", evaluate(service(FakeManifests()), scan))

        assertTrue(inventory.overridesFor(server).isEmpty())
        assertTrue(projects.forServer(server).isEmpty())
    }

    /** A provider that cannot answer keeps the file waiting; a client observation must not stand in for it. */
    @Test fun aProviderOutageIsRetriedEvenWhenClientsInstalledTheFile() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashB, 1))
        artifact("p", hashB)
        declared["p"] = EnvironmentResolution.Unavailable
        observedByClients += hashB

        assertEquals(AutoPublicationService.TEMPORARILY_UNAVAILABLE, evaluate(service(FakeManifests()), scan))

        assertTrue(inventory.overridesFor(server).isEmpty())
    }

    /** Even sufficient observations cannot authorize publication during a failed project lookup. */
    @Test fun failedProjectLookupBlocksInferenceUntilRecovery() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashB, 1))
        artifact("p", hashB)
        observedByClients += hashB
        val manifests = FakeManifests()
        val replies =
            java.util.concurrent.ConcurrentLinkedQueue(
                listOf(404 to "{}", 404 to "x".repeat(8 * 1024 * 1024 + 1), 200 to """{"error":"bad"}""", 200 to """{"id":"q","slug":"other"}""", 200 to """{"id":"p"}""")
            )
        val stub =
            com.sun.net.httpserver.HttpServer
                .create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        stub.createContext("/project/p") { exchange ->
            val (status, body) = replies.remove()
            exchange.sendResponseHeaders(status, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        stub.start()
        try {
            val api =
                de.alexandermora.modsync.modrinth
                    .Modrinth(java.net.URI("http://127.0.0.1:${stub.address.port}/"))
            upstream =
                de.alexandermora.modsync.server.publication
                    .ModrinthEnvironmentLookup(api)
            val publisher = service(manifests)
            repeat(4) {
                assertEquals(AutoPublicationService.TEMPORARILY_UNAVAILABLE, evaluate(publisher, scan))
                assertTrue(manifests.published.isEmpty())
                assertTrue(inventory.overridesFor(server).isEmpty())
                assertTrue(projects.forServer(server).isEmpty())
            }
            assertEquals("PUBLISHED", evaluate(publisher, scan))
            assertTrue(replies.isEmpty())
        } finally {
            stub.stop(0)
        }
    }

    /** With no declaration, a file enough clients installed on their own is required, by the weakest origin. */
    @Test fun clientObservationClassifiesWhenTheProviderDeclaresNothing() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.TRUSTED_AUTO, ModEntry("p.jar", hashB, 1))
        artifact("p", hashB)
        observedByClients += hashB
        val manifests = FakeManifests()

        assertEquals("PUBLISHED", evaluate(service(manifests), scan))

        assertEquals(
            Classification.BOTH_REQUIRED,
            manifests.published
                .single()
                .artifacts
                .single()
                .classification
        )
        assertEquals("OBSERVED", origin(server))
    }

    /** Only TRUSTED_AUTO infers; REVIEW_UNKNOWN stays strict and asks the provider nothing. */
    @Test fun reviewUnknownIgnoresInference() {
        val (server, scan) = serverWithSnapshot(PublicationPolicy.REVIEW_UNKNOWN, ModEntry("p.jar", hashB, 1))
        artifact("p", hashB)
        declare(SideSupport.REQUIRED, SideSupport.REQUIRED)
        observedByClients += hashB

        assertEquals("REVIEW_REQUIRED", evaluate(service(FakeManifests()), scan))

        assertTrue(environmentsAsked.isEmpty())
        assertTrue(inventory.overridesFor(server).isEmpty())
    }
}
