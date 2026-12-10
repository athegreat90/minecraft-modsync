package de.alexandermora.modsync.server.publication

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Evidence
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.PublicationPolicy
import de.alexandermora.modsync.server.knowledge.ProjectOrigin
import de.alexandermora.modsync.server.knowledge.RememberedProject
import de.alexandermora.modsync.server.usercreated.UserCreatedMatch

/**
 * Approval the automatic publisher records for an artifact it classified itself.
 *
 * @property sha512 Exact artifact hash.
 * @property classification Inherited classification.
 * @property reason Human-readable provenance stored with the approval.
 * @property replaces True when the approval deliberately replaces an existing approval of the same hash (a user-created
 *   registration); otherwise an approval someone else recorded meanwhile is kept.
 */
data class Approval(val sha512: String, val classification: Classification, val reason: String, val replaces: Boolean = false)

/** Outcome of evaluating a committed snapshot against a publication policy. */
sealed interface PublicationDecision {
    /**
     * Every scanned artifact is classified and identified; a manifest may be previewed.
     *
     * @property artifacts Publish-request artifacts in scan order.
     * @property approvals New approvals to record before previewing.
     * @property projects Project classifications this evaluation inferred from the provider or from clients.
     */
    data class Ready(val artifacts: List<Artifact>, val approvals: List<Approval>, val projects: List<RememberedProject> = emptyList()) : PublicationDecision

    /**
     * Some artifacts cannot be classified trustworthily; an administrator must review them.
     *
     * @property files File names needing review.
     * @property reasons Why each file needs review, keyed by file name; empty when the policy is MANUAL.
     * @property temporary True when at least one file could not be judged because the external lookup did not answer,
     *   so the evaluation is retried even though other files also need review.
     * @property approvals Approvals for the files that were classified; they are recorded although others need review.
     * @property projects Project classifications this evaluation inferred from the provider or from clients.
     */
    data class ReviewRequired(
        val files: List<String>,
        val reasons: Map<String, String> = emptyMap(),
        val temporary: Boolean = false,
        val approvals: List<Approval> = emptyList(),
        val projects: List<RememberedProject> = emptyList()
    ) : PublicationDecision
}

private const val USER_CREATED_UNCLASSIFIED = "User-created: classification required"
private const val USER_CREATED_INCOMPATIBLE = "User-created: the declared Minecraft range does not include this server's version"
internal const val UNAVAILABLE = "A mod provider is temporarily unavailable; nothing was concluded about this file"
private const val NOT_IDENTIFIED = "No mod provider can identify this file and the latest manifest does not list its exact hash"

/** Starts the reason of every approval automatic publication records from earlier evidence. */
internal const val AUTO_RESOLVED = "Automatically "

internal const val NO_CLASSIFICATION = "No approved classification, and no trusted project to inherit one from"

private val CLIENT_RELEVANT = setOf(Classification.CLIENT_REQUIRED, Classification.BOTH_REQUIRED, Classification.CLIENT_OPTIONAL)

/** What one scanned file contributes: an artifact with an optional approval to record, or why it needs review. */
private data class Verdict(val artifact: Artifact? = null, val approval: Approval? = null, val problem: String? = null, val project: RememberedProject? = null)

/** Judges a file matching a user-created registration; it is never identified externally. */
private fun userCreatedVerdict(policy: PublicationPolicy, sha512: String, own: UserCreatedMatch, approved: Classification?): Verdict {
    val approval = approved?.takeIf { it != Classification.UNKNOWN }
    val chosen = if (policy == PublicationPolicy.TRUSTED_AUTO) own.classification ?: approval else approval
    return when {
        own.artifact == null -> {
            Verdict(problem = USER_CREATED_INCOMPATIBLE)
        }

        chosen == null -> {
            Verdict(problem = USER_CREATED_UNCLASSIFIED)
        }

        else -> {
            Verdict(
                own.artifact.copy(classification = chosen, evidence = listOf(Evidence("user-created", "Registration #${own.registrationId}"))),
                Approval(sha512, chosen, "User-created registration #${own.registrationId}", replaces = true).takeIf { chosen != approval }
            )
        }
    }
}

/**
 * What can classify a file nobody decided about.
 *
 * @property environments What the provider declares per project; only projects that were asked for are present.
 * @property observed Hashes installed, unmanaged, by enough compatible clients to count as required.
 */
data class InferenceInputs(val environments: Map<String, EnvironmentResolution> = emptyMap(), val observed: Set<String> = emptySet())

/**
 * Classifies an identified file nobody decided about, from the provider's declaration first and only then from what
 * clients installed. A provider that cannot be asked keeps the file waiting, because a weaker guess must not stand
 * in for an answer that is only late.
 */
private fun inferredVerdict(identified: Artifact, inference: InferenceInputs): Verdict {
    val declared = inference.environments[identified.projectId]
    if (declared == EnvironmentResolution.Unavailable) return Verdict(problem = UNAVAILABLE)
    val environment = (declared as? EnvironmentResolution.Declared)?.environment
    val inferred =
        environment?.classification()?.let {
            Triple(it, ProjectOrigin.PROVIDER, "Modrinth declares client_side=${environment.client.name.lowercase()}, server_side=${environment.server.name.lowercase()}")
        } ?: Triple(Classification.BOTH_REQUIRED, ProjectOrigin.OBSERVED, "installed on the server and on enough clients").takeIf { identified.sha512 in inference.observed }
    val (classification, origin, why) = inferred ?: return Verdict(problem = NO_CLASSIFICATION)
    val kind = if (origin == ProjectOrigin.PROVIDER) "provider-environment" else "client-observation"
    return Verdict(
        identified.copy(classification = classification, evidence = listOf(Evidence(kind, why))),
        Approval(identified.sha512, classification, "${AUTO_RESOLVED}from $why"),
        project = RememberedProject(identified.projectId, classification, origin, why)
    )
}

/** Judges every other file: identified by hash, or carried over from the latest published manifest. */
private fun publicVerdict(
    policy: PublicationPolicy,
    sha512: String,
    approved: Classification?,
    trustedProjects: Map<String, Classification>,
    resolve: (String) -> Resolution,
    published: Map<String, Artifact>,
    inference: InferenceInputs
): Verdict {
    val resolution = resolve(sha512)
    val identified = (resolution as? Resolution.Identified)?.artifact
    val carried = if (identified == null) published[sha512]?.takeIf { it.classification != Classification.UNKNOWN } else null
    val existing = approved?.takeIf { it != Classification.UNKNOWN }
    val inherited = identified?.let { trustedProjects[it.projectId] }?.takeIf { it != Classification.UNKNOWN && policy == PublicationPolicy.TRUSTED_AUTO }
    val classification = existing ?: inherited ?: carried?.classification?.takeIf { policy == PublicationPolicy.TRUSTED_AUTO }
    val base = identified ?: carried
    if (base == null && resolution == Resolution.TemporarilyUnavailable) return Verdict(problem = UNAVAILABLE)
    if (classification == null && identified != null && policy == PublicationPolicy.TRUSTED_AUTO) return inferredVerdict(identified, inference)
    if (base == null) return Verdict(problem = (resolution as? Resolution.Unverified)?.reason ?: NOT_IDENTIFIED)
    if (classification == null) return Verdict(problem = NO_CLASSIFICATION)
    val reason = AUTO_RESOLVED + if (inherited != null) "inherited from trusted project ${base.projectId}" else "carried over from the latest published manifest"
    return Verdict(
        base.copy(classification = classification, evidence = listOf(Evidence("auto-publish", "Policy $policy"))),
        Approval(sha512, classification, reason).takeIf { existing == null }
    )
}

/**
 * Evaluates a snapshot under an automatic publication policy.
 *
 * - [PublicationPolicy.REVIEW_UNKNOWN]: only artifacts whose exact hash already has an approved
 *   classification are accepted; any other artifact requires review.
 * - [PublicationPolicy.TRUSTED_AUTO]: additionally, a new version of a Modrinth project that an earlier
 *   published manifest already classified inherits that classification, recorded as an approval.
 * - [PublicationPolicy.MANUAL]: never automatic; always requires review.
 *
 * An artifact that Modrinth cannot identify (a private or local build) is accepted only when the latest published
 * manifest already lists that exact hash as a manual artifact (no download URL) with a classification other than
 * UNKNOWN; the same bytes an administrator already approved are carried over unchanged. Under [PublicationPolicy.REVIEW_UNKNOWN]
 * that also requires an approval of the hash. A new unidentifiable file, or one whose classification is UNKNOWN, always requires review.
 *
 * A file matching a user-created registration is never passed to [resolve]. Under [PublicationPolicy.TRUSTED_AUTO] the
 * registration classification applies, else an approval of the hash; [PublicationPolicy.REVIEW_UNKNOWN] still needs the
 * approval of the hash.
 *
 * @param policy Server publication policy.
 * @param entries Scanned artifacts.
 * @param approved Existing approvals by exact hash.
 * @param trustedProjects Classifications remembered per project: what the server decided, else the latest published manifest.
 * @param resolve What the external lookup established about a hash.
 * @param published Manual artifacts (no download URL) of the latest published manifest by exact hash.
 * @param userCreated Files matching a user-created registration, by exact hash.
 * @param inference Provider declarations and client observations. Under [PublicationPolicy.TRUSTED_AUTO] an identified
 *   file nobody decided about is classified from the provider's declaration, else from [InferenceInputs.observed]; the
 *   result is an approval and a remembered project, never stronger than an administrator's decision.
 * Files that can be classified are never held back by files that cannot: [PublicationDecision.ReviewRequired] carries
 * their approvals too. Nothing is published until every file is judged.
 *
 * @return [PublicationDecision.Ready] or [PublicationDecision.ReviewRequired].
 */
fun decidePublication(
    policy: PublicationPolicy,
    entries: List<ModEntry>,
    approved: Map<String, Classification>,
    trustedProjects: Map<String, Classification>,
    resolve: (String) -> Resolution,
    published: Map<String, Artifact> = emptyMap(),
    userCreated: Map<String, UserCreatedMatch> = emptyMap(),
    inference: InferenceInputs = InferenceInputs()
): PublicationDecision {
    if (policy == PublicationPolicy.MANUAL) return PublicationDecision.ReviewRequired(entries.map { it.fileName })
    val artifacts = mutableListOf<Artifact>()
    val approvals = mutableListOf<Approval>()
    val inferred = mutableListOf<RememberedProject>()
    val review = linkedMapOf<String, String>()
    entries.forEach { entry ->
        val own = userCreated[entry.sha512]
        val verdict =
            if (own != null) {
                userCreatedVerdict(policy, entry.sha512, own, approved[entry.sha512])
            } else {
                publicVerdict(policy, entry.sha512, approved[entry.sha512], trustedProjects, resolve, published, inference)
            }
        verdict.artifact?.let(artifacts::add)
        verdict.approval?.let(approvals::add)
        verdict.project?.let(inferred::add)
        verdict.problem?.let { review[entry.fileName] = it }
    }
    if (review.isEmpty()) return PublicationDecision.Ready(artifacts, approvals, inferred)
    return PublicationDecision.ReviewRequired(review.keys.toList(), review, review.values.any { it == UNAVAILABLE }, approvals, inferred)
}

/**
 * Builds the key describing what clients effectively need from a manifest.
 *
 * Server-only artifacts and metadata such as timestamps are excluded, so republishing identical
 * client requirements does not create a new revision.
 *
 * @param manifest Manifest to summarize.
 * @return A deterministic set of requirement descriptors.
 */
fun effectiveClientRequirements(manifest: Manifest): Set<String> =
    manifest.artifacts
        .filter { it.classification in CLIENT_RELEVANT }
        .map { "${it.projectId}:${it.versionId}:${it.sha512}:${it.classification}" }
        .toSet() +
        "platform:${manifest.minecraftVersion}:${manifest.loader}:${manifest.loaderVersion}"
