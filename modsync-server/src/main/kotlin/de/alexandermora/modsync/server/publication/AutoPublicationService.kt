package de.alexandermora.modsync.server.publication

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.PublicationPolicy
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.modrinth.ModrinthUnavailable
import de.alexandermora.modsync.protocol.OverrideRequest
import de.alexandermora.modsync.protocol.PublishRequest
import de.alexandermora.modsync.server.common.MaintenanceMode
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.knowledge.PublicModKnowledge
import de.alexandermora.modsync.server.manifest.ManifestService
import de.alexandermora.modsync.server.usercreated.UserCreatedLookup
import io.github.oshai.kotlinlogging.KotlinLogging
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import jakarta.annotation.PreDestroy
import org.springframework.http.HttpStatusCode
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private const val SYSTEM_ACTOR = "system:auto-publish"

/** What looking a file up externally established. */
sealed interface Resolution {
    /**
     * The exact bytes are a known public artifact.
     *
     * @property artifact Identified artifact (classification UNKNOWN).
     */
    data class Identified(val artifact: Artifact) : Resolution

    /** The service answered, but does not know these bytes or its answer for them is unusable. */
    data object NotFound : Resolution

    /** The service could not answer; nothing is known about the file. */
    data object TemporarilyUnavailable : Resolution
}

/** Identifies artifacts by hash without trusting file names. */
fun interface ArtifactResolver {
    /**
     * Identifies artifacts in one pass.
     *
     * @param hashes Exact artifact hashes.
     * @return A resolution for every given hash.
     */
    fun resolve(hashes: List<String>): Map<String, Resolution>
}

/**
 * [ArtifactResolver] backed by Modrinth hash identification.
 *
 * @property modrinth Modrinth API client.
 */
@Component
class ModrinthArtifactResolver(private val modrinth: Modrinth) : ArtifactResolver {
    private val logger = KotlinLogging.logger {}

    /**
     * Identifies artifacts through Modrinth.
     *
     * @param hashes Exact artifact hashes.
     * @return A resolution per hash; temporary when Modrinth could not answer.
     */
    override fun resolve(hashes: List<String>): Map<String, Resolution> =
        runCatching {
            val found = modrinth.artifactResults(hashes)
            hashes.associateWith { hash -> found[hash]?.let { resolution(hash, it) } ?: Resolution.NotFound }
        }.getOrElse { error ->
            logger.warn(error) { "Modrinth lookup failed for ${hashes.size} files" }
            when {
                error is ModrinthUnavailable -> hashes.associateWith { Resolution.TemporarilyUnavailable }

                // One unusable answer must not condemn the other files, so each is asked for on its own.
                hashes.size > 1 -> hashes.associateWith { resolve(listOf(it)).getValue(it) }

                else -> hashes.associateWith { Resolution.NotFound }
            }
        }

    /** What one identified file's details established. */
    private fun resolution(
        hash: String,
        result: Result<Artifact>
    ): Resolution =
        result.fold(Resolution::Identified) { error ->
            logger.warn(error) { "Modrinth details failed for $hash" }
            if (error is ModrinthUnavailable) Resolution.TemporarilyUnavailable else Resolution.NotFound
        }
}

/** Manifest operations needed by automatic publication. */
interface ManifestGateway {
    /**
     * Loads the latest published manifest.
     *
     * @param serverId Server UUID.
     * @return The manifest, or null when none was published.
     */
    fun latest(serverId: String): Manifest?

    /**
     * Validates a candidate manifest without storing it.
     *
     * @param serverId Server UUID.
     * @param request Publish request.
     * @return The candidate manifest.
     */
    fun preview(serverId: String, request: PublishRequest): Manifest

    /**
     * Publishes a validated candidate.
     *
     * @param actor Audit actor.
     * @param manifest Candidate from [preview].
     * @param scanId Snapshot the candidate was built from.
     * @return The published manifest.
     */
    fun publish(actor: String, manifest: Manifest, scanId: String): Manifest
}

/**
 * [ManifestGateway] delegating to [ManifestService].
 *
 * @property manifests Manifest service.
 */
@Component
class ManifestServiceGateway(private val manifests: ManifestService) : ManifestGateway {
    /**
     * Loads the latest manifest, mapping "never published" to null.
     *
     * @param serverId Server UUID.
     * @return Latest manifest or null.
     */
    override fun latest(serverId: String): Manifest? =
        try {
            manifests.manifest(serverId, null)
        } catch (e: ResponseStatusException) {
            if (e.statusCode.value() == 404) null else throw e
        }

    /**
     * Previews a candidate manifest.
     *
     * @param serverId Server UUID.
     * @param request Publish request.
     * @return Candidate manifest.
     */
    override fun preview(serverId: String, request: PublishRequest): Manifest = manifests.preview(serverId, request)

    /**
     * Publishes a candidate manifest.
     *
     * @param actor Audit actor.
     * @param manifest Candidate.
     * @param scanId Source snapshot.
     * @return Published manifest.
     */
    override fun publish(actor: String, manifest: Manifest, scanId: String): Manifest = manifests.publish(actor, manifest, scanId)
}

/**
 * Publishes client manifests automatically after a snapshot commit when the server's policy allows it.
 *
 * Publications run on one background thread so that they never block the agent and never race each other.
 * Failures are recorded in the publication history and never propagate to the agent.
 *
 * @property inventory Inventory service providing snapshots and approvals.
 * @property manifests Manifest operations.
 * @property resolver Hash-based artifact identification.
 * @property persistence Publication policy and history storage.
 * @property userCreated Registry of personally developed mods, consulted before any external identification.
 * @property knowledge Files Modrinth already verified.
 * @property maintenance Maintenance switch; nothing is retried while it is on.
 * @property meters Counts outcomes and resolved files, and times identification.
 */
@Service
class AutoPublicationService(
    private val inventory: InventoryService,
    private val manifests: ManifestGateway,
    private val resolver: ArtifactResolver,
    private val persistence: PublicationPersistence,
    private val userCreated: UserCreatedLookup,
    private val knowledge: PublicModKnowledge,
    private val maintenance: MaintenanceMode,
    private val meters: MeterRegistry
) {
    private val logger = KotlinLogging.logger {}
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "auto-publication").apply { isDaemon = true } }

    /**
     * Schedules evaluation of a committed snapshot without blocking the caller.
     *
     * @param scanId Committed snapshot id.
     */
    fun onSnapshotCommitted(scanId: String) {
        executor.execute {
            runCatching { evaluate(scanId) }
                .onFailure { logger.warn(it) { "automatic publication failed unexpectedly" } }
        }
    }

    /** Queues a retry pass once a minute, on the publication thread so that it never races another publication. */
    @Scheduled(fixedDelay = 60000)
    fun scheduleOutageRetry() {
        executor.execute {
            runCatching { retryOutages(Instant.now()) }
                .onFailure { logger.warn(it) { "retrying unavailable publications failed" } }
        }
    }

    /**
     * Evaluates again every server whose newest attempt hit an outage and has waited long enough. The delay starts at
     * five minutes, doubles with each further outage and stops growing at an hour; the history keeps it across restarts.
     * A server with a manifest published since the failure is left alone: a timer must not replace what someone published.
     *
     * @param now Time the delays are measured against.
     */
    fun retryOutages(now: Instant) {
        if (maintenance.active) return
        persistence.serversWithNewest(TEMPORARILY_UNAVAILABLE).forEach { serverId ->
            val attempts = persistence.history(serverId, ATTEMPTS_TO_LONGEST_RETRY).takeWhile { it.outcome == TEMPORARILY_UNAVAILABLE }
            val newest = attempts.firstOrNull() ?: return@forEach
            val delay = minOf(FIRST_RETRY.multipliedBy(1L shl (attempts.size - 1)), LONGEST_RETRY)
            val failedAt = Instant.parse(newest.createdAt)
            if (now.isBefore(failedAt.plus(delay))) return@forEach
            runCatching {
                // Publishing by hand writes no history row, so the manifest itself has to be asked.
                if (manifests.latest(serverId)?.let { Instant.parse(it.createdAt).isAfter(failedAt) } == true) return@forEach
                logger.info { "Retrying automatic publication of server $serverId after ${attempts.size} unavailable attempts" }
                evaluate(inventory.acceptedSnapshot(serverId))
            }.onFailure { logger.warn(it) { "retry of server $serverId failed" } }
        }
    }

    /**
     * Stops the background worker on shutdown; queued evaluations that have not started are still run to completion.
     */
    @PreDestroy fun shutdown() {
        executor.shutdown()
    }

    /**
     * Evaluates a committed snapshot synchronously and records the result.
     *
     * Order: policy gate, classification decision, approval recording, preview with full dependency and
     * compatibility validation, no-change check against the latest manifest, publication.
     *
     * @param scanId Committed snapshot id.
     * @return The recorded outcome name, or null when the policy is MANUAL and nothing was recorded.
     */
    fun evaluate(scanId: String): String? {
        val serverId = inventory.committedSnapshot(scanId).serverId
        val policy = persistence.policy(serverId) ?: return null
        if (policy == PublicationPolicy.MANUAL) return null

        /**
         * Records a publication outcome in the history.
         *
         * @param name Outcome name.
         * @param detail Explanation stored with the record.
         * @param revision Published or unchanged revision, if any.
         * @return [name], so callers can return it directly.
         */
        fun outcome(name: String, detail: String, revision: Long? = null, shadow: String? = null): String {
            persistence.record(serverId, scanId, policy, name, revision, detail, SYSTEM_ACTOR, shadow)
            meters.counter("modsync.publication.outcomes", "outcome", name).increment()
            logger.info { "Automatic publication of server $serverId (snapshot $scanId, policy $policy): $name${revision?.let { " r$it" }.orEmpty()} - $detail" }
            return name
        }
        val latest = manifests.latest(serverId)
        val entries = inventory.entries(scanId)
        logger.info { "Evaluating snapshot $scanId of server $serverId under $policy: ${entries.size} scanned artifacts, latest manifest ${latest?.let { "r${it.revision}" } ?: "none"}" }
        val approved = inventory.overridesFor(serverId).mapValues { Classification.valueOf(it.value.classification) }
        val trusted =
            latest
                ?.artifacts
                .orEmpty()
                .filter { it.classification != Classification.UNKNOWN }
                .associate { it.projectId to it.classification }
        val published =
            latest
                ?.artifacts
                .orEmpty()
                .filter { it.url == null }
                .associateBy { it.sha512 }
        val own = userCreated.match(serverId, entries)
        if (own.isNotEmpty()) logger.info { "${own.size} scanned artifacts are user-created and skip external identification" }
        val external = entries.map { it.sha512 }.filterNot { it in own }
        countFiles("user_created", own.size)
        val found = identify(external)
        val decision = decidePublication(policy, entries, approved, trusted, { found[it] ?: Resolution.NotFound }, published, own)
        if (decision is PublicationDecision.ReviewRequired) {
            decision.reasons.forEach { (file, reason) -> logger.warn { "Needs review: $file - $reason" } }
            return if (decision.temporary) {
                outcome(TEMPORARILY_UNAVAILABLE, "Modrinth was unavailable for: " + decision.files.joinToString(", ") + ". It is retried automatically.")
            } else {
                val shadow = shadowNotes(policy, entries, found, decision)
                outcome(REVIEW_REQUIRED, "Needs review: " + decision.files.joinToString(", "), shadow = shadow)
            }
        }
        decision as PublicationDecision.Ready
        val carried = decision.approvals.count { it.reason.contains("carried over") }
        logger.info { "Decision ready: ${decision.artifacts.size} artifacts, ${decision.approvals.size} new approvals ($carried carried over from the latest manifest)" }
        return try {
            decision.approvals.forEach { inventory.classify(SYSTEM_ACTOR, serverId, OverrideRequest(it.sha512, it.classification, it.reason)) }
            val candidate = manifests.preview(serverId, PublishRequest(scanId, decision.artifacts))
            if (latest != null && effectiveClientRequirements(candidate) == effectiveClientRequirements(latest)) {
                outcome(SKIPPED_NO_CHANGE, "Effective client requirements unchanged at revision ${latest.revision}", latest.revision)
            } else {
                val published = manifests.publish(SYSTEM_ACTOR, candidate, scanId)
                outcome(PUBLISHED, "Published automatically", published.revision)
            }
        } catch (error: ResponseStatusException) {
            outcome(if (error.statusCode.is4xxClientError) REVIEW_REQUIRED else FAILED, reasonOf(error.statusCode, error.reason))
        } catch (error: IllegalArgumentException) {
            outcome(REVIEW_REQUIRED, "Invalid manifest candidate: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    /**
     * Shadow mode: what the knowledge base would inherit for identified files that lack a classification, or null when
     * there is nothing to say. It is only reported; no decision, approval or manifest depends on it.
     */
    private fun shadowNotes(
        policy: PublicationPolicy,
        entries: List<ModEntry>,
        found: Map<String, Resolution>,
        decision: PublicationDecision.ReviewRequired
    ): String? {
        if (policy != PublicationPolicy.TRUSTED_AUTO) return null
        val unclassified =
            entries
                .filter { decision.reasons[it.fileName] == NO_CLASSIFICATION }
                .mapNotNull { entry -> (found[entry.sha512] as? Resolution.Identified)?.let { entry.fileName to it.artifact.projectId } }
        val recorded =
            runCatching { knowledge.classifications(unclassified.map { it.second }.toSet()) }
                .onFailure { logger.warn(it) { "Shadow lookup failed; the review is recorded without notes" } }
                .getOrDefault(emptyMap())
        return unclassified
            .mapNotNull { (file, project) ->
                recorded[project]?.let { seen ->
                    val verdict = if (seen.size == 1) "would inherit" else "conflicting"
                    "$file $verdict ${seen.map { it.name }.sorted().joinToString(", ")}"
                }
            }.takeIf { it.isNotEmpty() }
            ?.joinToString("; ")
    }

    /** Answers verified hashes from the knowledge base and asks the resolver only for the others. */
    private fun identify(hashes: List<String>): Map<String, Resolution> {
        val sample = Timer.start(meters)
        val verified: Map<String, Resolution> = knowledge.verified(hashes).mapValues { Resolution.Identified(it.value) }
        val unknown = hashes.filterNot { it in verified }
        val resolved = if (unknown.isEmpty()) emptyMap() else resolver.resolve(unknown)
        sample.stop(meters.timer("modsync.publication.resolution"))
        countFiles("verified", verified.size)
        resolved.values.forEach {
            val result =
                when (it) {
                    is Resolution.Identified -> "identified"
                    Resolution.NotFound -> "not_found"
                    Resolution.TemporarilyUnavailable -> "unavailable"
                }
            countFiles(result, 1)
        }
        return verified + resolved
    }

    /** Counts scanned files by how they were resolved. */
    private fun countFiles(result: String, files: Int) = meters.counter("modsync.publication.files", "result", result).increment(files.toDouble())

    /**
     * Formats an HTTP-status failure for the history.
     *
     * @param status Response status.
     * @param reason Failure reason, if any.
     * @return Short description.
     */
    private fun reasonOf(status: HttpStatusCode, reason: String?) = "HTTP ${status.value()}: ${reason ?: "no detail"}"

    /** Outcome names recorded in the publication history. */
    companion object {
        const val PUBLISHED = "PUBLISHED"
        const val SKIPPED_NO_CHANGE = "SKIPPED_NO_CHANGE"
        const val REVIEW_REQUIRED = "REVIEW_REQUIRED"
        const val TEMPORARILY_UNAVAILABLE = "TEMPORARILY_UNAVAILABLE"
        const val FAILED = "FAILED"

        private val FIRST_RETRY = Duration.ofMinutes(5)
        private val LONGEST_RETRY = Duration.ofHours(1)

        /** Attempts after which the doubled delay has reached [LONGEST_RETRY]; older ones change nothing. */
        private const val ATTEMPTS_TO_LONGEST_RETRY = 5
    }
}
