package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.ModInfo
import de.alexandermora.modsync.domain.PublicationPolicy
import de.alexandermora.modsync.server.publication.Approval
import de.alexandermora.modsync.server.publication.PublicationDecision
import de.alexandermora.modsync.server.publication.Resolution
import de.alexandermora.modsync.server.publication.decidePublication
import de.alexandermora.modsync.server.usercreated.declaredModIds
import de.alexandermora.modsync.server.usercreated.identityKey
import de.alexandermora.modsync.server.usercreated.userCreatedMatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Verifies user-created mod identity, compatibility and the publication branch that skips external resolution. */
class UserCreatedDecisionTest {
    private val hash = "a".repeat(128)
    private val noResolver: (String) -> Resolution = { error("a user-created file must never be resolved externally") }

    private fun entry(range: String? = "[1.21.1]") = ModEntry("mine-2.0.jar", hash, 7, listOf("mine"), mods = listOf(ModInfo("mine", "2.0", range)))

    private fun match(classification: Classification?, range: String? = "[1.21.1]") = mapOf(hash to userCreatedMatch(5, classification, entry(range), "1.21.1", "neoforge"))

    private fun decide(policy: PublicationPolicy, classification: Classification?, approved: Map<String, Classification> = emptyMap(), range: String? = "[1.21.1]") =
        decidePublication(policy, listOf(entry(range)), approved, emptyMap(), noResolver, userCreated = match(classification, range))

    @Test fun identityDependsOnlyOnLoaderAndTheModIdSet() {
        assertEquals(identityKey("neoforge", listOf("a", "b")), identityKey("NeoForge", listOf("b", "a", "a")))
        assertNotEquals(identityKey("neoforge", listOf("a")), identityKey("fabric", listOf("a")))
        assertNotEquals(identityKey("neoforge", listOf("a")), identityKey("neoforge", listOf("a", "b")))
        assertEquals(listOf("mine"), declaredModIds(ModEntry("x.jar", hash, 1, mods = listOf(ModInfo("mine")))))
    }

    @Test fun declaredMinecraftRangeMustIncludeTheServerVersion() {
        assertNotNull(match(null, "[1.21,1.22)").getValue(hash).artifact)
        assertNotNull(match(null, null).getValue(hash).artifact)
        assertNull(match(null, "[1.20.1]").getValue(hash).artifact)
        assertNull(match(null, ">=1.21").getValue(hash).artifact)
    }

    @Test fun trustedAutoPublishesWithTheRegistrationClassificationAndRecordsIt() {
        val ready = assertIs<PublicationDecision.Ready>(decide(PublicationPolicy.TRUSTED_AUTO, Classification.BOTH_REQUIRED, mapOf(hash to Classification.SERVER_ONLY)))

        val artifact = ready.artifacts.single()
        assertEquals("user-created:5", artifact.projectId)
        assertEquals("local-${"a".repeat(12)}", artifact.versionId)
        assertNull(artifact.url)
        assertEquals(Classification.BOTH_REQUIRED, artifact.classification)
        assertEquals(listOf(Approval(hash, Classification.BOTH_REQUIRED, "User-created registration #5", replaces = true)), ready.approvals)
    }

    @Test fun anExistingApprovalIsUsedWhenTheRegistrationHasNoClassification() {
        val ready = assertIs<PublicationDecision.Ready>(decide(PublicationPolicy.TRUSTED_AUTO, null, mapOf(hash to Classification.SERVER_ONLY)))

        assertEquals(Classification.SERVER_ONLY, ready.artifacts.single().classification)
        assertEquals(emptyList(), ready.approvals)
    }

    @Test fun reviewUnknownStillNeedsAnApprovalOfTheExactHash() {
        assertIs<PublicationDecision.ReviewRequired>(decide(PublicationPolicy.REVIEW_UNKNOWN, Classification.BOTH_REQUIRED))
        val ready = assertIs<PublicationDecision.Ready>(decide(PublicationPolicy.REVIEW_UNKNOWN, Classification.BOTH_REQUIRED, mapOf(hash to Classification.SERVER_ONLY)))
        assertEquals(Classification.SERVER_ONLY, ready.artifacts.single().classification)
    }

    @Test fun reviewReasonsNameTheUserCreatedProblem() {
        val unclassified = assertIs<PublicationDecision.ReviewRequired>(decide(PublicationPolicy.TRUSTED_AUTO, null))
        assertEquals("User-created: classification required", unclassified.reasons["mine-2.0.jar"])
        val incompatible = assertIs<PublicationDecision.ReviewRequired>(decide(PublicationPolicy.TRUSTED_AUTO, Classification.BOTH_REQUIRED, range = "[1.20.1]"))
        assertEquals("User-created: the declared Minecraft range does not include this server's version", incompatible.reasons["mine-2.0.jar"])
    }

    @Test fun manualPolicyStaysManual() {
        assertIs<PublicationDecision.ReviewRequired>(decide(PublicationPolicy.MANUAL, Classification.BOTH_REQUIRED))
    }
}
