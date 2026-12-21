package de.alexandermora.modsync.server.publication

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.ModProvider
import de.alexandermora.modsync.domain.ProviderEnvironment
import de.alexandermora.modsync.domain.PublicationPolicy
import de.alexandermora.modsync.domain.provider
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.modrinth.ModrinthUnavailable
import de.alexandermora.modsync.protocol.OverrideRequest
import de.alexandermora.modsync.protocol.ProviderBudget
import de.alexandermora.modsync.protocol.ProviderHttpError
import de.alexandermora.modsync.protocol.ProviderUnavailable
import de.alexandermora.modsync.protocol.PublishRequest
import de.alexandermora.modsync.server.common.MaintenanceMode
import de.alexandermora.modsync.server.inventory.ClassificationOverride
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.inventory.MinecraftServer
import de.alexandermora.modsync.server.knowledge.ProjectClassifications
import de.alexandermora.modsync.server.knowledge.ProjectOrigin
import de.alexandermora.modsync.server.knowledge.PublicModKnowledge
import de.alexandermora.modsync.server.knowledge.RememberedProject
import de.alexandermora.modsync.server.manifest.ManifestService
import de.alexandermora.modsync.server.usercreated.UserCreatedLookup
import de.alexandermora.modsync.server.usercreated.UserCreatedMatch
import io.github.oshai.kotlinlogging.KotlinLogging
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import jakarta.annotation.PreDestroy
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.http.HttpStatusCode
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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

    /**
     * The file could not be identified for a reason an administrator can act on.
     *
     * @property reason Shown in the review.
     */
    data class Unverified(val reason: String) : Resolution
}

/** What asking the provider where a project runs established. */
sealed interface EnvironmentResolution {
    /**
     * The provider declares where the project runs.
     *
     * @property environment The declaration.
     */
    data class Declared(val environment: ProviderEnvironment) : EnvironmentResolution

    /** The provider answered but declares nothing usable. */
    data object Undeclared : EnvironmentResolution

    /** The provider could not answer now; the evaluation is retried. */
    data object Unavailable : EnvironmentResolution
}

/** Asks the provider where projects run. */
fun interface EnvironmentLookup {
    /**
     * Asks for several projects.
     *
     * @param projectIds Provider project ids.
     * @return A resolution for every given project.
     */
    fun lookup(projectIds: Collection<String>): Map<String, EnvironmentResolution>
}

/**
 * [EnvironmentLookup] backed by Modrinth project data, which its client caches for an hour.
 *
 * @property modrinth Modrinth API client.
 */
@Component
class ModrinthEnvironmentLookup(private val modrinth: Modrinth) : EnvironmentLookup {
    private val logger = KotlinLogging.logger {}

    /**
     * Asks Modrinth project by project; once it cannot answer, the remaining projects are not asked and wait for the retry.
     *
     * @param projectIds Provider project ids.
     * @return A resolution per project.
     */
    override fun lookup(projectIds: Collection<String>): Map<String, EnvironmentResolution> {
        var outage = false
        return projectIds.associateWith { id ->
            if (outage) return@associateWith EnvironmentResolution.Unavailable
            try {
                modrinth.environment(id)?.let(EnvironmentResolution::Declared) ?: EnvironmentResolution.Undeclared
            } catch (error: ModrinthUnavailable) {
                logger.warn(error) { "Modrinth could not say where project $id runs" }
                outage = true
                EnvironmentResolution.Unavailable
            } catch (_: de.alexandermora.modsync.protocol.ProviderHttpError) {
                EnvironmentResolution.Unavailable
            } catch (error: IllegalStateException) {
                logger.warn(error) { "Modrinth gave no usable declaration for project $id" }
                EnvironmentResolution.Undeclared
            }
        }
    }
}

/** What the clients of a server installed. */
fun interface InstallationObservations {
    /**
     * Finds the files that enough compatible clients installed on their own.
     *
     * @param serverId Server UUID.
     * @param hashes Exact hashes of files the server has and nobody classified.
     * @return The subset of [hashes] observed on enough clients.
     */
    fun observed(serverId: String, hashes: Set<String>): Set<String>
}

/** Told when what clients installed changed in a way that may settle a file nobody classified. */
fun interface ClientEvidenceListener {
    /**
     * Reacts to a change of the files clients installed on their own.
     *
     * @param serverId Server UUID the clients selected.
     */
    fun onClientEvidenceChanged(serverId: String)
}

/** Identifies artifacts by hash without trusting file names. */
fun interface ArtifactResolver {
    /**
     * Identifies artifacts in one pass.
     *
     * @param files Scanned files.
     * @return A resolution for every given file, keyed by its exact hash.
     */
    fun resolve(files: List<ModEntry>): Map<String, Resolution>
}

/**
 * Modrinth hash identification, the first step of [ProviderArtifactResolver].
 *
 * @property modrinth Modrinth API client.
 */
class ModrinthArtifactResolver(private val modrinth: Modrinth) {
    private val logger = KotlinLogging.logger {}

    /**
     * Identifies artifacts through Modrinth.
     *
     * @param hashes Exact artifact hashes.
     * @return A resolution per hash; temporary when Modrinth could not answer.
     */
    fun resolve(hashes: List<String>): Map<String, Resolution> =
        runCatching {
            val found = modrinth.artifactResults(hashes)
            hashes.associateWith { hash -> found[hash]?.let { resolution(hash, it) } ?: Resolution.NotFound }
        }.getOrElse { error ->
            logger.warn(error) { "Modrinth lookup failed for ${hashes.size} files" }
            hashes.associateWith { Resolution.TemporarilyUnavailable }
        }

    /** What one identified file's details established. */
    private fun resolution(
        hash: String,
        result: Result<Artifact>
    ): Resolution =
        result.fold(Resolution::Identified) { error ->
            logger.warn(error) { "Modrinth details failed for $hash" }
            Resolution.TemporarilyUnavailable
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
     * @param pending Approvals automatic publication will store once the preview succeeded, by exact hash; counted for this preview only.
     * @return The candidate manifest.
     */
    fun preview(serverId: String, request: PublishRequest, pending: Map<String, ClassificationOverride> = emptyMap()): Manifest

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
     * Previews a candidate manifest, counting [pending] approvals that are not stored yet.
     *
     * @param serverId Server UUID.
     * @param request Publish request.
     * @param pending Approvals to count for this preview only.
     * @return Candidate manifest.
     */
    override fun preview(serverId: String, request: PublishRequest, pending: Map<String, ClassificationOverride>): Manifest = manifests.preview(serverId, request, pending)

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
 * @property projects What the server decided per project; new versions of a decided project inherit it.
 * @property environments What the provider declares about where projects run.
 * @property observations What the server's clients installed.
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
    private val projects: ProjectClassifications,
    private val environments: EnvironmentLookup,
    private val observations: InstallationObservations,
    private val maintenance: MaintenanceMode,
    private val meters: MeterRegistry
) : ClientEvidenceListener {
    private val logger = KotlinLogging.logger {}
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "auto-publication").apply { isDaemon = true } }
    private val retryQueued = AtomicBoolean()

    /** Servers with a re-evaluation waiting on the publication thread. */
    private val requested = ConcurrentHashMap.newKeySet<String>()

    /** Retries that left no history row, by server; forgetting them on restart only means trying again sooner. */
    private val quietRetries = ConcurrentHashMap<String, QuietRetry>()

    /** How often and when a server was last retried without a new history row after [record]. */
    private data class QuietRetry(val record: Long, val count: Int, val at: Instant)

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

    /**
     * Evaluates the accepted snapshot of a server again in the background, for example after an administrator classified
     * a file whose project other files share. Requests for a server that is already waiting are merged into one, so a
     * burst of approvals costs one evaluation; nothing runs during maintenance or for a server without an accepted inventory.
     *
     * @param serverId Server UUID.
     */
    fun requestReevaluation(serverId: String) {
        if (!requested.add(serverId)) return
        executor.execute {
            requested.remove(serverId)
            runCatching {
                if (!maintenance.active) inventory.server(serverId).snapshotId?.let(::evaluate)
            }.onFailure { logger.warn(it) { "re-evaluation of server $serverId failed unexpectedly" } }
        }
    }

    /**
     * Re-evaluates a server that is waiting for review under TRUSTED_AUTO once clients installed something different,
     * because that may be the evidence the files were missing. Publishing a manifest only changes what clients have
     * managed, which does not count, so the evaluation cannot trigger itself.
     *
     * @param serverId Server UUID.
     */
    override fun onClientEvidenceChanged(serverId: String) {
        if (persistence.policy(serverId) == PublicationPolicy.TRUSTED_AUTO && persistence.newestOutcome(serverId) == REVIEW_REQUIRED) requestReevaluation(serverId)
    }

    /**
     * Evaluates again, once the application is up, every server whose newest attempt ended waiting for review, so reviews
     * that evidence gathered since (or code improved since) can settle do not wait for the next snapshot.
     */
    @EventListener(ApplicationReadyEvent::class)
    fun reconcileAtStartup() {
        if (maintenance.active) return
        persistence.serversWithNewest(REVIEW_REQUIRED).forEach(::requestReevaluation)
    }

    /**
     * Queues a retry pass once a minute, on the publication thread so that it never races another publication. A pass
     * that is still waiting or running is not queued twice, so a hanging Modrinth cannot pile passes up.
     *
     * @return True when a pass was queued.
     */
    @Scheduled(fixedDelay = 60000)
    fun scheduleOutageRetry(): Boolean {
        if (!retryQueued.compareAndSet(false, true)) return false
        executor.execute {
            runCatching { retryOutages(Instant.now()) }
                .onFailure { logger.warn(it) { "retrying unavailable publications failed" } }
            retryQueued.set(false)
        }
        return true
    }

    /**
     * Evaluates again the servers whose newest attempt hit an outage and has waited long enough. The delay starts at
     * five minutes, doubles with each further attempt and stops growing at an hour; the history keeps it across restarts.
     * The pass ends at the first server that is still unavailable. A server with a manifest published since the failed
     * attempt began is left alone: a timer must not replace what someone published.
     *
     * @param now Time the delays are measured against.
     */
    fun retryOutages(now: Instant) {
        if (maintenance.active) return
        for (serverId in persistence.serversWithNewest(TEMPORARILY_UNAVAILABLE)) {
            val outcome =
                runCatching { retryIfDue(serverId, now) }
                    .onFailure { logger.warn(it) { "retry of server $serverId failed" } }
                    .getOrNull()
            if (outcome == TEMPORARILY_UNAVAILABLE) break
        }
    }

    /** Retries one server when its delay has passed and nothing was published since; the outcome, or null without one. */
    private fun retryIfDue(serverId: String, now: Instant): String? {
        val attempts = persistence.history(serverId, ATTEMPTS_TO_LONGEST_RETRY).takeWhile { it.outcome == TEMPORARILY_UNAVAILABLE }
        val newest = attempts.firstOrNull() ?: return null
        val quiet = quietRetries[serverId]?.takeIf { it.record == newest.id }
        val tried = attempts.size + (quiet?.count ?: 0)
        val delay = minOf(FIRST_RETRY.multipliedBy(1L shl minOf(tried, ATTEMPTS_TO_LONGEST_RETRY) - 1), LONGEST_RETRY)
        val last = quiet?.at ?: Instant.parse(newest.createdAt)
        // An outage row carries the revision that was in place when the attempt began; publishing by hand writes no row.
        val onTopOf = newest.revision ?: 0
        val due = !now.isBefore(last.plus(delay)) && persistence.policy(serverId) != PublicationPolicy.MANUAL
        if (!due || (manifests.latest(serverId)?.revision ?: 0) != onTopOf) return null
        logger.info { "Retrying automatic publication of server $serverId after $tried unavailable attempts" }
        val result = runCatching { evaluate(inventory.acceptedSnapshot(serverId), onTopOf) }
        if (persistence.history(serverId, 1).first().id == newest.id) quietRetries[serverId] = QuietRetry(newest.id, (quiet?.count ?: 0) + 1, now)
        return result.getOrThrow()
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
     * @return The recorded outcome name, or null when nothing was recorded: the policy is MANUAL, or the server changed
     *   while the evaluation waited for a provider and its results were dropped.
     */
    fun evaluate(scanId: String): String? = evaluate(scanId, null)

    /**
     * [evaluate]; a retry passes the revision it may publish on top of, and gives up once someone else published.
     * Resolution, environment lookup, fallback and preview share one [ProviderBudget], not one per step.
     */
    private fun evaluate(scanId: String, retryOnTopOf: Long?): String? = ProviderBudget.within { evaluateWithinBudget(scanId, retryOnTopOf) }

    /** The body of [evaluate], run under its provider budget. */
    private fun evaluateWithinBudget(scanId: String, retryOnTopOf: Long?): String? {
        val serverId = inventory.committedSnapshot(scanId).serverId
        // Read before the policy: a change in between then fails the check below instead of slipping through it.
        val (policyRevision, revision) = inventory.server(serverId).let { it.policyRevision to it.revision }
        val policy = persistence.policy(serverId) ?: return null
        if (policy == PublicationPolicy.MANUAL) return null
        val latest = manifests.latest(serverId)
        if (retryOnTopOf != null && (latest?.revision ?: 0) != retryOnTopOf) return null
        val entries = inventory.entries(scanId)
        logger.info { "Evaluating snapshot $scanId of server $serverId under $policy: ${entries.size} scanned artifacts, latest manifest ${latest?.let { "r${it.revision}" } ?: "none"}" }
        val overrides = inventory.overridesFor(serverId)
        val approved = overrides.mapValues { Classification.valueOf(it.value.classification) }
        val fromManifest =
            latest
                ?.artifacts
                .orEmpty()
                .filter { it.classification != Classification.UNKNOWN }
                .associate { it.projectId to it.classification }
        val decided = projects.forServer(serverId)
        val published =
            latest
                ?.artifacts
                .orEmpty()
                .filter { it.url == null }
                .associateBy { it.sha512 }
        val own = userCreated.match(serverId, entries)
        if (own.isNotEmpty()) logger.info { "${own.size} scanned artifacts are user-created and skip external identification" }
        val external = entries.filterNot { it.sha512 in own }
        countFiles("user_created", own.size)
        val found = identify(external)
        // What the server decided outlives the manifests: it wins over the latest manifest and survives a new file version.
        // An administrator's approval of a file in this snapshot decides its project at once, for the other files of it too.
        val trusted = fromManifest + decided + administratorDecisions(entries, found, overrides)
        val inference = inferenceFor(serverId, policy, entries, approved, trusted, found, own)
        // A manual file carries over only while its lookup answered: an unavailable provider decides nothing, removal included.
        val carryable = published.filterKeys { found[it] != Resolution.TemporarilyUnavailable }
        val decision = decidePublication(policy, entries, approved, trusted, { found[it] ?: Resolution.NotFound }, carryable, own, inference)
        // What a provider failure leaves undecided is remembered and approved only once the evaluation settles for good.
        val waiting = entries.filter { it.sha512 !in approved }.associate { it.fileName to ReviewState.PENDING_PROVIDER }
        // A manual switch bumps no revision, so the policy itself is compared as well.
        val unchanged = { server: MinecraftServer -> server.snapshotId == scanId && server.policyRevision == policyRevision && server.revision == revision && persistence.policy(serverId) == policy }
        val attempt = Attempt(serverId, scanId, policy, unchanged, waiting) { remember(serverId, entries, found, overrides, fromManifest, decided, decision.inferred()) }
        return when (decision) {
            is PublicationDecision.ReviewRequired -> recordReview(attempt, entries, found, decision, latest)
            is PublicationDecision.Ready -> publishReady(attempt, decision, latest, retryOnTopOf)
        }
    }

    /**
     * Gathers what can classify the identified files nobody decided about: the provider's declaration of their project and,
     * for the files that leaves open, what clients installed. Nothing is asked unless the policy is TRUSTED_AUTO and a file
     * is open, so a server whose files are all decided costs no extra request.
     */
    private fun inferenceFor(
        serverId: String,
        policy: PublicationPolicy,
        entries: List<ModEntry>,
        approved: Map<String, Classification>,
        trusted: Map<String, Classification>,
        found: Map<String, Resolution>,
        own: Map<String, UserCreatedMatch>
    ): InferenceInputs {
        if (policy != PublicationPolicy.TRUSTED_AUTO) return InferenceInputs()
        val open =
            entries
                .filter { it.sha512 !in own && approved[it.sha512]?.takeIf { c -> c != Classification.UNKNOWN } == null }
                .mapNotNull { (found[it.sha512] as? Resolution.Identified)?.artifact }
                .filter { trusted[it.projectId]?.takeIf { c -> c != Classification.UNKNOWN } == null }
        if (open.isEmpty()) return InferenceInputs()
        // CurseForge declares nothing about where a mod runs, and its ids mean nothing to Modrinth.
        val declared = environments.lookup(open.filter { it.provider != ModProvider.CURSEFORGE }.map { it.projectId }.toSet())
        val undecided = open.filter { (declared[it.projectId] as? EnvironmentResolution.Declared)?.environment?.classification() == null }.map { it.sha512 }.toSet()
        val observed =
            if (undecided.isEmpty()) {
                emptySet()
            } else {
                runCatching { observations.observed(serverId, undecided) }
                    .onFailure { logger.warn(it) { "Could not read what clients of server $serverId installed" } }
                    .getOrDefault(emptySet())
            }
        return InferenceInputs(declared, observed)
    }

    /** The classification each project got from an administrator's approval of one of its files in this snapshot. */
    private fun administratorDecisions(
        entries: List<ModEntry>,
        found: Map<String, Resolution>,
        overrides: Map<String, ClassificationOverride>
    ): Map<String, Classification> =
        entries
            .mapNotNull { entry ->
                val project = (found[entry.sha512] as? Resolution.Identified)?.artifact?.projectId ?: return@mapNotNull null
                overrides[entry.sha512]
                    ?.takeIf { it.source == ClassificationOverride.SOURCE_ADMIN && it.classification != Classification.UNKNOWN.name }
                    ?.let { project to Classification.valueOf(it.classification) }
            }.toMap()

    /** The project classifications a decision inferred. */
    private fun PublicationDecision.inferred(): List<RememberedProject> =
        when (this) {
            is PublicationDecision.Ready -> projects
            is PublicationDecision.ReviewRequired -> projects
        }

    /** Records why a snapshot was not published; an outage keeps the revision in place so that a retry can tell. */
    private fun recordReview(
        attempt: Attempt,
        entries: List<ModEntry>,
        found: Map<String, Resolution>,
        decision: PublicationDecision.ReviewRequired,
        latest: Manifest?
    ): String? {
        decision.reasons.forEach { (file, reason) -> logger.warn { "Needs review: $file - $reason" } }
        val files = decision.files.joinToString(", ")
        val open = decision.reasons.mapValues { if (it.value == UNAVAILABLE) ReviewState.PENDING_PROVIDER else ReviewState.NEEDS_REVIEW }
        // A provider that could not answer decides nothing yet: no approval and no project is stored until the retry settles it.
        if (decision.temporary) {
            // A file that cannot be judged only for now keeps the retry going, whatever else still needs review.
            val unavailable = decision.reasons.filterValues { it == UNAVAILABLE }.keys
            val others = decision.files.filterNot { it in unavailable }
            val review = if (others.isEmpty()) "" else " Needs review: ${others.joinToString(", ")}"
            val detail = "A mod provider was unavailable for: ${unavailable.joinToString(", ")}. It is retried automatically.$review"
            return record(attempt, TEMPORARILY_UNAVAILABLE, detail, latest?.revision, unresolved = open)
        }
        // Only read, so it is gathered before the lock is taken.
        val shadow = shadowNotes(attempt.policy, entries, found, decision)
        return settled(attempt, decision.approvals, "partial") { _, recorded ->
            if (recorded > 0) logger.info { "Recorded $recorded approvals although ${decision.files.size} files could not be judged" }
            record(attempt, REVIEW_REQUIRED, "Needs review: $files", shadow = shadow, unresolved = open)
        }
    }

    /**
     * Previews with the new approvals pending, then stores them, and publishes; null when a retry finds that someone else
     * published meanwhile, or the server changed during the preview. A provider failure while previewing leaves nothing
     * stored and is retried; a conflict keeps the approvals, as a review of the files does. Storing them is atomic, see [settled].
     */
    private fun publishReady(
        attempt: Attempt,
        decision: PublicationDecision.Ready,
        latest: Manifest?,
        retryOnTopOf: Long?
    ): String? {
        val carried = decision.approvals.count { it.reason.contains("carried over") }
        logger.info { "Decision ready: ${decision.artifacts.size} artifacts, ${decision.approvals.size} new approvals ($carried carried over from the latest manifest)" }
        val previewed =
            try {
                manifests.preview(attempt.serverId, PublishRequest(attempt.scanId, decision.artifacts), pending(attempt, decision.approvals))
            } catch (error: ResponseStatusException) {
                if (error.causedByProvider()) return recordOutage(attempt, latest)
                val outcome = if (error.statusCode.is4xxClientError) REVIEW_REQUIRED else FAILED
                return settled(attempt, decision.approvals, "ready") { _, _ -> record(attempt, outcome, reasonOf(error.statusCode, error.reason)) }
            } catch (error: IllegalArgumentException) {
                return settled(attempt, decision.approvals, "ready") { _, _ -> record(attempt, REVIEW_REQUIRED, "Invalid manifest candidate: ${error.message ?: error.javaClass.simpleName}") }
            } catch (error: ProviderUnavailable) {
                logger.warn(error) { "A mod provider was unavailable while the manifest of server ${attempt.serverId} was validated" }
                return recordOutage(attempt, latest)
            } catch (error: ProviderHttpError) {
                logger.warn(error) { "A mod provider refused a request while the manifest of server ${attempt.serverId} was validated" }
                return recordOutage(attempt, latest)
            }
        // Publishing is refused if the revision moves after the preview; this covers the lookups before it.
        if (retryOnTopOf != null && previewed.revision != retryOnTopOf + 1) return null
        return settled(attempt, decision.approvals, "ready") { server, _ ->
            // The approvals just stored moved the policy revision the preview could only anticipate.
            val candidate = previewed.copy(policyRevision = server.policyRevision)
            // The preview validated these files: remember them even when no new manifest is needed (a server-only update).
            knowledge.recordVerified(attempt.serverId, decision.artifacts)
            if (latest != null && effectiveClientRequirements(candidate) == effectiveClientRequirements(latest)) {
                record(attempt, SKIPPED_NO_CHANGE, "Effective client requirements unchanged at revision ${latest.revision}", latest.revision)
            } else {
                val published = manifests.publish(SYSTEM_ACTOR, candidate, attempt.scanId)
                record(attempt, PUBLISHED, "Published automatically", published.revision)
            }
        }
    }

    /**
     * Settles an evaluation once all provider work is done: the approvals, [Attempt.remember] and [writes] (given the locked
     * server and the approvals stored; returns the outcome) share one transaction, so a failure leaves none of them. Returns
     * null and writes nothing when the server changed since the evaluation began, so a stale result never wins.
     */
    private fun settled(attempt: Attempt, approvals: List<Approval>, path: String, writes: (MinecraftServer, Int) -> String): String? {
        val outcome =
            inventory.withLockedServer(attempt.serverId, attempt.unchanged) { server ->
                attempt.remember()
                writes(server, recordApprovals(attempt, approvals, path))
            }
        if (outcome == null) logger.info { "Server ${attempt.serverId} changed while snapshot ${attempt.scanId} was evaluated; nothing was settled" }
        return outcome
    }

    /** Whether a provider failed somewhere behind this failure, as opposed to a conflict or a semantic miss of our own. */
    private fun Throwable.causedByProvider(): Boolean = generateSequence(this) { it.cause }.take(MAX_CAUSES).any { it is ProviderUnavailable || it is ProviderHttpError }

    /** Records that a provider failed after the files were judged. Nothing was decided; the same snapshot is retried on top of the revision in place. */
    private fun recordOutage(attempt: Attempt, latest: Manifest?): String =
        record(
            attempt,
            TEMPORARILY_UNAVAILABLE,
            "A mod provider was temporarily unavailable while the manifest was validated. It is retried automatically.",
            latest?.revision,
            unresolved = attempt.waiting
        )

    /** The approvals as the preview should count them before they are stored. */
    private fun pending(attempt: Attempt, approvals: List<Approval>): Map<String, ClassificationOverride> =
        approvals.associate { approval ->
            approval.sha512 to
                ClassificationOverride(attempt.serverId, approval.sha512, approval.classification.name, approval.reason).also {
                    it.source = if (approval.replaces) ClassificationOverride.SOURCE_USER_CREATED else ClassificationOverride.SOURCE_AUTO
                }
        }

    /** Records the approvals of one evaluation; user-created ones replace an earlier approval, the others never do. */
    private fun recordApprovals(
        attempt: Attempt,
        approvals: List<Approval>,
        path: String
    ): Int =
        approvals.groupBy { it.replaces }.entries.sumOf { (replaces, group) ->
            val source = if (replaces) ClassificationOverride.SOURCE_USER_CREATED else ClassificationOverride.SOURCE_AUTO
            val written = inventory.approveAutomatically(SYSTEM_ACTOR, attempt.serverId, attempt.scanId, group.map { OverrideRequest(it.sha512, it.classification, it.reason) }, source, replaces)
            meters.counter("modsync.publication.approvals", "path", path).increment(written.toDouble())
            written
        }

    /**
     * Remembers per project what this evaluation confirmed: an administrator's approval of a file decides its whole
     * project, and a project known only from the latest manifest is kept once that manifest is replaced. It runs inside
     * the settling transaction, so a failure to remember rolls the whole settlement back.
     */
    private fun remember(
        serverId: String,
        entries: List<ModEntry>,
        found: Map<String, Resolution>,
        overrides: Map<String, ClassificationOverride>,
        fromManifest: Map<String, Classification>,
        decided: Map<String, Classification>,
        inferred: List<RememberedProject>
    ) {
        val wanted =
            entries.mapNotNull { entry ->
                val project = (found[entry.sha512] as? Resolution.Identified)?.artifact?.projectId ?: return@mapNotNull null
                val approval = overrides[entry.sha512]?.takeIf { it.source == ClassificationOverride.SOURCE_ADMIN && it.classification != Classification.UNKNOWN.name }
                val inherited = fromManifest[project]?.takeIf { project !in decided }
                when {
                    approval != null -> RememberedProject(project, Classification.valueOf(approval.classification), ProjectOrigin.ADMIN, "Approved by an administrator for ${entry.fileName}")
                    inherited != null -> RememberedProject(project, inherited, ProjectOrigin.MANIFEST, "Inherited from the latest published manifest")
                    else -> null
                }
            }
        projects.remember(serverId, wanted + inferred)
    }

    /** The server and snapshot one evaluation works on; [unchanged] guards, and [remember] runs inside, [settled]; [waiting] files stay pending after a provider failure. */
    private data class Attempt(
        val serverId: String,
        val scanId: String,
        val policy: PublicationPolicy,
        val unchanged: (MinecraftServer) -> Boolean,
        val waiting: Map<String, String> = emptyMap(),
        val remember: () -> Unit = {}
    )

    /**
     * Records a publication outcome in the history.
     *
     * @param attempt Evaluation the outcome belongs to.
     * @param name Outcome name.
     * @param detail Explanation stored with the record.
     * @param revision Published, unchanged or still current revision, if any.
     * @param shadow Shadow mode notes, if any.
     * @return [name], so callers can return it directly.
     */
    private fun record(
        attempt: Attempt,
        name: String,
        detail: String,
        revision: Long? = null,
        shadow: String? = null,
        unresolved: Map<String, String> = emptyMap()
    ): String {
        persistence.record(attempt.serverId, attempt.scanId, attempt.policy, name, revision, detail, SYSTEM_ACTOR, shadow, unresolved)
        meters.counter("modsync.publication.outcomes", "outcome", name).increment()
        logger.info { "Automatic publication of server ${attempt.serverId} (snapshot ${attempt.scanId}, policy ${attempt.policy}): $name${revision?.let { " r$it" }.orEmpty()} - $detail" }
        return name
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
    private fun identify(files: List<ModEntry>): Map<String, Resolution> {
        val sample = Timer.start(meters)
        val verified: Map<String, Resolution> = knowledge.verified(files.map { it.sha512 }).mapValues { Resolution.Identified(it.value) }
        val unknown = files.filterNot { it.sha512 in verified }
        val resolved = if (unknown.isEmpty()) emptyMap() else resolver.resolve(unknown)
        sample.stop(meters.timer("modsync.publication.resolution"))
        countFiles("verified", verified.size)
        resolved.values.forEach {
            val result =
                when (it) {
                    is Resolution.Identified -> "identified"
                    Resolution.NotFound, is Resolution.Unverified -> "not_found"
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

        /** Causes followed when looking for a provider failure. */
        private const val MAX_CAUSES = 8
    }
}
