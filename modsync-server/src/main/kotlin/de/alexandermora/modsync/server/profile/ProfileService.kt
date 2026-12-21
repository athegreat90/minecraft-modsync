package de.alexandermora.modsync.server.profile

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.CURSEFORGE_ID_PREFIX
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Evidence
import de.alexandermora.modsync.domain.PersonalProfile
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.modrinth.ModrinthUnavailable
import de.alexandermora.modsync.protocol.ProviderBudget
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.common.Conflict
import de.alexandermora.modsync.server.common.ServiceUnavailable
import de.alexandermora.modsync.server.common.reject
import de.alexandermora.modsync.server.common.requireState
import de.alexandermora.modsync.server.usercreated.UserCreatedRepository
import io.github.oshai.kotlinlogging.KotlinLogging
import jakarta.persistence.EntityManager
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.springframework.stereotype.Service
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.HeuristicCompletionException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.IOException
import java.sql.SQLException
import java.sql.SQLNonTransientConnectionException
import java.sql.SQLRecoverableException
import java.sql.SQLTransientConnectionException
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import kotlin.random.Random

private const val MAX_PROFILE_ARTIFACTS = 200
private const val OWNERSHIP_MISMATCH = "Profile ownership mismatch"
private const val USER_CREATED_REFUSED = "User-created mods cannot be added to a personal profile"

/** Code of the 409 for two project ids the artifact table stores as one key. */
internal const val PROJECT_ID_COLLISION = "PROFILE_PROJECT_ID_COLLISION"
private const val PROJECT_ID_COLLISION_MESSAGE =
    "Two artifacts name project ids that differ only in letter case or accents, which a profile stores as one project; remove one of them"

/** A collation name as `information_schema` reports it, the only form placed into the collision query. */
private val COLLATION_NAME = Regex("[A-Za-z0-9_]{1,64}")

/** The one accepted spelling of a profile id: the 36-character UUID form, letters in either case. */
private val PROFILE_ID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

/** Most hashes sent to Modrinth in one identification request, each batch checked against the registry just before. */
internal const val IDENTIFY_BATCH = 100

/** Most write transactions one save runs: the first and two replays. */
internal const val SAVE_ATTEMPTS = 3

/** Shortest and longest pause between two attempts, in milliseconds. */
internal const val MIN_BACKOFF_MILLIS = 20L
internal const val MAX_BACKOFF_MILLIS = 120L

/** Seconds a caller is told to wait after the attempts ran out. */
internal const val BUSY_RETRY_AFTER_SECONDS = 1L

private const val DEADLOCK = 1213
private const val LOCK_WAIT_TIMEOUT = 1205
private const val DUPLICATE_KEY = 1062
private const val SERIALIZATION_FAILURE = "40001"
private const val CONNECTION_FAILURE_CLASS = "08"
private const val INTEGRITY_FAILURE_CLASS = "23"
private const val ASCII_LIMIT = 128

/** MariaDB errors after which the outcome of the statement or commit is unknown: server gone, connection lost or killed. */
private val AMBIGUOUS_ERRORS = setOf(1053, 1317, 1927, 2006, 2013)

/** MariaDB constraint violations: duplicate key, foreign keys, NOT NULL, CHECK. */
private val INTEGRITY_ERRORS = setOf(DUPLICATE_KEY, 1048, 1216, 1217, 1364, 1451, 1452, 3819, 4025)

private val logger = KotlinLogging.logger {}

/**
 * Another save created the same profile id first; the attempt is replayed so the id's owner can be checked.
 *
 * @param cause The duplicate-key failure of the insert.
 */
internal class ProfileIdTaken(
    cause: Throwable
) : RuntimeException("Profile id was created concurrently", cause)

/** An artifact row insert hit a duplicate key; never replayed, and a 409 only when the database confirms a collision. */
internal class ChildKeyTaken(
    cause: Throwable
) : RuntimeException("Artifact row key already taken", cause)

/**
 * Stores and validates users' personal client-only profiles.
 *
 * A save checks and resolves everything it can before it writes: the request, then a known owner and the local
 * artifact rules as single autocommit statements (no transaction to open and close), then every Modrinth lookup outside
 * any transaction, so no lock or connection is held while a provider answers. Each batch of hashes is checked against
 * the user-created registry by one more such statement right before it is sent. Only then does it write the profile,
 * its artifacts and the audit event in one short transaction, replayed in a fresh one when MariaDB chose it as a
 * deadlock victim or another save created the same id first.
 *
 * @property profiles Profile repository.
 * @property mods Profile artifact repository.
 * @property modrinth Modrinth client used to confirm client-only projects.
 * @property audit Audit log writer.
 * @property userCreated The administrator's own mods, which are never looked up externally.
 * @property entities Entity manager, used to insert new profiles without ever updating someone else's.
 * @param transactionManager Starts the write transactions.
 */
@Service
class ProfileService(
    private val profiles: PersonalProfileRepository,
    private val mods: PersonalProfileModRepository,
    private val modrinth: Modrinth,
    private val audit: AuditService,
    private val userCreated: UserCreatedRepository,
    private val entities: EntityManager,
    transactionManager: PlatformTransactionManager
) {
    /** Own template, so no setting of the application's shared one ever applies here. */
    private val transactions = TransactionTemplate(transactionManager)

    /** For the separate collision check after a rolled-back save: one short read-only transaction, no locks. */
    private val reads = TransactionTemplate(transactionManager).apply { isReadOnly = true }

    /**
     * Lists the user's personal profiles.
     *
     * @param user Owner UUID.
     * @return Profiles sorted by name.
     */
    fun list(user: String): List<PersonalProfile> =
        profiles.findByUserIdOrderByName(user).map { wire.decodeFromString<PersonalProfile>(it.payload) }

    /**
     * Creates or replaces one of the user's profiles.
     *
     * Every artifact must be a Modrinth project confirmed client-only and match its hash, so profiles can never
     * smuggle server-side mods. A profile is owned by the user who created it; its artifact rows and the audit event
     * are written in the same transaction as the profile, and nothing is answered before that transaction commits.
     *
     * Must not be called inside a transaction: each attempt needs a transaction of its own.
     *
     * @param user Owner UUID.
     * @param path Profile UUID from the request path, in its 36-character form (letters in either case); stored lower-case, and the id in
     * [requested] must equal that lower-case form.
     * @param requested Profile as submitted, with at most 200 artifacts.
     * @return The profile as stored, with artifacts resolved from Modrinth.
     * @throws ServiceUnavailable `PROVIDER_UNAVAILABLE` when Modrinth cannot be asked now, `PROFILE_SAVE_BUSY` when the
     * write kept colliding with other saves.
     * @throws Conflict `PROFILE_PROJECT_ID_COLLISION` when two artifacts' project ids differ only in letter case, or
     * when the artifact insert hit a duplicate key and the database confirms that two submitted ids compare equal
     * under the column's collation; nothing is written and the save is not replayed.
     */
    fun save(
        user: String,
        path: String,
        requested: PersonalProfile
    ): PersonalProfile = ProviderBudget.within { saveWithinBudget(user, path, requested) }

    private fun saveWithinBudget(user: String, path: String, requested: PersonalProfile): PersonalProfile {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "A profile save must not join a caller's transaction" }
        // One spelling per profile: UUID.fromString also accepts shortened forms that would be distinct keys.
        require(PROFILE_ID.matches(path))
        val id = path.lowercase()
        require(requested.id == id && requested.name.length in 1..200 && requested.artifacts.size <= MAX_PROFILE_ARTIFACTS)
        // Without artifacts Modrinth is never asked and there is nothing to check first: the write checks the owner under the row lock.
        if (requested.artifacts.isNotEmpty()) {
            // Not locked, so a foreign owner is refused before Modrinth is asked; the write checks again under the row lock.
            profiles.findOwnerById(id)?.let { requireState(it == user, OWNERSHIP_MISMATCH) }
            localRules(requested)
        }
        val profile = requested.copy(artifacts = clientOnlyArtifacts(requested))
        val payload = wire.encodeToString(profile)
        runCatching { retrying { transactions.executeWithoutResult { write(user, id, profile, payload) } } }.getOrElse { error ->
            if (collides(error, profile)) throw Conflict(PROJECT_ID_COLLISION, PROJECT_ID_COLLISION_MESSAGE, error)
            if (!busy(error)) throw error
            logger.warn { "profile save gave up after a ${error.javaClass.simpleName} (database errors ${sqlCodes(error)})" }
            throw ServiceUnavailable("PROFILE_SAVE_BUSY", "The profile could not be saved right now; retry shortly", BUSY_RETRY_AFTER_SECONDS, error)
        }
        return profile
    }

    /**
     * Writes one attempt: the profile, its artifact rows and the audit event, inside the caller's transaction.
     *
     * A new profile is inserted, never merged, so a concurrent create of the same id fails with a duplicate key instead
     * of overwriting the other row. An existing profile is locked first; the lock is taken only on a row known to
     * exist, so it never locks the gap where new ids go. Its artifact rows are then deleted by full primary key, which
     * likewise locks only those rows.
     */
    private fun write(
        user: String,
        id: String,
        profile: PersonalProfile,
        payload: String
    ) {
        // A plain snapshot read, not a lock: the registry can still change after it, which the window allows.
        val hashes = profile.artifacts.map { it.sha512 }
        requireState(hashes.isEmpty() || !userCreated.existsByEnabledTrueAndLastSeenSha512In(hashes), USER_CREATED_REFUSED)
        if (profiles.existsById(id)) {
            // Profiles are never deleted, so a row seen in this transaction's snapshot is still there.
            val row = checkNotNull(profiles.lockById(id)) { "Profile disappeared while saving" }
            requireState(row.userId == user, OWNERSHIP_MISMATCH)
            // Read under the lock, so the rows as they are now, never this transaction's older snapshot. A payload
            // that no longer decodes names no rows, so every row of the profile is deleted and the owner can repair it.
            val previous =
                try {
                    wire
                        .decodeFromString<PersonalProfile>(row.payload)
                        .artifacts
                        .map { it.projectId }
                        .toSet()
                } catch (_: SerializationException) {
                    logger.warn { "stored profile payload does not decode; replacing all its artifact rows" }
                    null
                }
            row.name = profile.name
            row.payload = payload
            entities.flush()
            deleteArtifacts(id, previous)
        } else {
            insert(PersonalProfileEntity(id = id, userId = user, name = profile.name, payload = payload))
        }
        // No artifact row of this profile exists here, so each is a plain INSERT. Not save/merge: merge reads the row
        // from this transaction's snapshot, which can predate the lock and the delete, and would skip the insert.
        // One row per project, the last one listed winning, as the artifact rows always kept.
        profile.artifacts
            .associateBy { it.projectId }
            .values
            .forEach { entities.persist(PersonalProfileMod(id, it.projectId, wire.encodeToString(it))) }
        insertArtifacts()
        audit.record(user, "profile-saved", id)
    }

    /**
     * Deletes every artifact row of an existing, locked profile.
     *
     * The rows of the stored payload's projects are deleted by full primary key: only those rows are locked, never the
     * gap next to the neighbouring profile's rows that a delete by profile id locks under REPEATABLE READ (adjacent
     * replacements deadlocked on it). Rows and payload are always written together, so normally nothing else is left;
     * a non-locking count of the rows this transaction's snapshot still sees confirms it. Drift (a missing row, a row
     * the payload does not list, or a payload that does not decode, [previous] `null`) falls back to deleting by
     * profile id, which takes the range locks but removes every row.
     *
     * The count is complete for rows committed before the snapshot, which covers all stored drift. A row committed
     * after it can only come from a same-profile save, which ran under this profile's lock and wrote the rows of the
     * payload just read, so the key delete above already removed it. Writers outside this service are not covered.
     * Under same-profile contention the snapshot can still see rows another save has since deleted: the fallback then
     * deletes nothing, which is logged as stale rather than as drift.
     */
    private fun deleteArtifacts(
        id: String,
        previous: Set<String>?
    ) {
        val deleted = if (previous.isNullOrEmpty()) 0 else mods.deleteProjects(id, previous)
        val missing = previous == null || deleted != previous.size
        if (!missing && mods.countByProfileId(id) == 0L) return
        val removed = mods.deleteByProfile(id)
        when {
            missing -> logger.warn { "profile artifact rows did not match the stored payload; deleted them by profile" }
            removed > 0 -> logger.warn { "profile had $removed artifact rows its payload did not list; deleted them by profile" }
            else -> logger.info { "profile artifact count came from a stale snapshot; nothing extra was deleted" }
        }
    }

    /** Inserts a new profile row now, reporting a concurrent create of the same id as [ProfileIdTaken]. */
    private fun insert(row: PersonalProfileEntity) {
        runCatching {
            entities.persist(row)
            entities.flush()
        }.getOrElse { error -> throw if (sqlErrors(error).any { it.errorCode == DUPLICATE_KEY }) ProfileIdTaken(error) else error }
    }

    /**
     * Writes the artifact rows persisted above. A duplicate key here is reported as [ChildKeyTaken], never replayed;
     * whether it was two submitted ids colliding is decided by [collides] after the transaction has ended.
     */
    private fun insertArtifacts() {
        runCatching { entities.flush() }.getOrElse { error ->
            throw if (sqlErrors(error).any { it.errorCode == DUPLICATE_KEY }) ChildKeyTaken(error) else error
        }
    }

    /**
     * Whether a failed save is two submitted project ids that the artifact key compares as one: the artifact insert
     * hit a duplicate key, the rollback succeeded, and the database itself confirms, in a separate read-only
     * transaction, that the distinct submitted ids are fewer under the column's collation. Any doubt, including a
     * failing confirmation, keeps the original failure.
     */
    private fun collides(
        error: Throwable,
        profile: PersonalProfile
    ): Boolean {
        val graph = failureGraph(error).keys
        if (graph.none { it is ChildKeyTaken } || graph.any(::failedRollback)) return false
        val ids = profile.artifacts.map { it.projectId }.distinct()
        if (ids.size < 2) return false
        return runCatching { reads.execute { collatedCount(ids) < ids.size } == true }
            .onFailure { error.addSuppressed(it) }
            .getOrDefault(false)
    }

    /** How many of [ids] remain distinct under the collation of the artifact table's project id column. */
    private fun collatedCount(ids: List<String>): Int {
        val collation =
            entities
                .createNativeQuery(
                    "select COLLATION_NAME from information_schema.COLUMNS " +
                        "where TABLE_SCHEMA = database() and TABLE_NAME = 'personal_profile_mods' and COLUMN_NAME = 'project_id'"
                ).singleResult as String
        check(COLLATION_NAME.matches(collation)) { "Unexpected collation name" }
        val count =
            entities
                .createNativeQuery(
                    "select count(distinct j.v collate $collation) from json_table(:ids, '\$[*]' " +
                        "columns (v varchar(128) character set utf8mb4 path '\$')) j"
                ).setParameter("ids", wire.encodeToString(ids))
                .singleResult as Number
        return count.toInt()
    }

    /** The rules checked without Modrinth, for every artifact before anything is sent there. */
    private fun localRules(profile: PersonalProfile) {
        profile.artifacts.forEach { requested ->
            // CurseForge does not say whether a mod is client-only, so it can never satisfy the Modrinth rule.
            requireState(!requested.projectId.startsWith(CURSEFORGE_ID_PREFIX), "Personal profiles support only Modrinth projects")
        }
        // The artifact key ignores case, so two ids equal but for ASCII letter case can never both be stored. Only ASCII
        // ids are compared here, where that equality is exact; the artifact insert's own key refuses any other collision.
        val asciiIds =
            profile.artifacts
                .map { it.projectId }
                .distinct()
                .filter { id -> id.all { it.code < ASCII_LIMIT } }
        if (asciiIds.groupBy { it.lowercase() }.values.any { it.size > 1 }) throw Conflict(PROJECT_ID_COLLISION, PROJECT_ID_COLLISION_MESSAGE)
        refuseUserCreated(profile.artifacts.map { it.sha512 })
    }

    /**
     * Refuses with 409 when an enabled user-created registration last matched one of [hashes]. One non-locking
     * statement: outside a transaction it runs in autocommit and sees every registration committed before it starts.
     */
    private fun refuseUserCreated(hashes: List<String>) =
        requireState(hashes.isEmpty() || !userCreated.existsByEnabledTrueAndLastSeenSha512In(hashes), USER_CREATED_REFUSED)

    /**
     * Resolves every requested artifact against Modrinth and enforces the client-only rule. Runs outside any
     * transaction, after [localRules].
     *
     * Projects are checked first, which sends only project ids. Hashes are then identified in batches of at most
     * [IDENTIFY_BATCH]; right before each batch is sent, a fresh autocommit statement checks it against the
     * user-created registry again. A registration committed before that check keeps its hash on the server; one
     * committed while the batch is already being sent cannot be stopped by a snapshot check, and is refused by the
     * check in the write transaction instead.
     *
     * @param profile Profile whose artifacts are verified.
     * @return Artifacts rebuilt from Modrinth metadata; aborts with 409 on non-client-only projects, user-created files
     * or hash mismatches, and with 503 `PROVIDER_UNAVAILABLE` when Modrinth cannot be asked now.
     */
    private fun clientOnlyArtifacts(profile: PersonalProfile): List<Artifact> =
        try {
            with(profile) {
                artifacts.forEach { requested ->
                    val serverSide = modrinth.project(requested.projectId)["server_side"]?.jsonPrimitive?.contentOrNull
                    requireState(serverSide == "unsupported", "Personal profile requires confirmed client-only Modrinth projects")
                }
                val identified =
                    artifacts
                        .map { it.sha512 }
                        .distinct()
                        .chunked(IDENTIFY_BATCH)
                        .flatMap { batch ->
                            refuseUserCreated(batch)
                            modrinth.artifacts(batch).entries
                        }.associate { it.toPair() }
                artifacts.map { requested ->
                    val found = identified[requested.sha512] ?: reject("Artifact is not available from Modrinth; manual resolution required")
                    requireState(found.projectId == requested.projectId, "Project/hash mismatch")
                    found.copy(classification = Classification.CLIENT_ONLY, evidence = listOf(Evidence("modrinth", "Server environment unsupported")))
                }
            }
        } catch (error: ModrinthUnavailable) {
            throw ServiceUnavailable("PROVIDER_UNAVAILABLE", "Modrinth is temporarily unavailable", cause = error)
        }
}

/**
 * Runs [attempt] until it succeeds, fails with an error that is not [retryable], or [SAVE_ATTEMPTS] attempts ran.
 *
 * Pauses between attempts happen outside [attempt], so no transaction is open while waiting. An interrupt during a
 * pause stops the replays: the interrupt flag is set again and the last failure is thrown.
 *
 * @param delay Pause before the next attempt, in milliseconds.
 * @param sleep Waits; [Thread.sleep] outside tests.
 * @param attempt One attempt, normally one whole write transaction.
 * @return What the successful attempt returned.
 */
internal fun <T> retrying(
    delay: () -> Long = ::backoffMillis,
    sleep: (Long) -> Unit = Thread::sleep,
    attempt: () -> T
): T {
    repeat(SAVE_ATTEMPTS - 1) { replays ->
        runCatching { return attempt() }.onFailure { failure ->
            if (!retryable(failure)) throw failure
            logger.info { "profile save attempt ${replays + 1} failed with ${failure.javaClass.simpleName}; replaying" }
            pause(failure, delay, sleep)
        }
    }
    return attempt()
}

/** Waits [delay] between attempts; an interrupt ends the replays with [failure], keeping the interrupt flag. */
private fun pause(
    failure: Throwable,
    delay: () -> Long,
    sleep: (Long) -> Unit
) {
    try {
        sleep(delay())
    } catch (interrupted: InterruptedException) {
        Thread.currentThread().interrupt()
        failure.addSuppressed(interrupted)
        throw failure
    }
}

/**
 * A random pause between [MIN_BACKOFF_MILLIS] and [MAX_BACKOFF_MILLIS], both included, so colliding saves replay apart.
 *
 * @param random Source of randomness.
 * @return Milliseconds to wait.
 */
internal fun backoffMillis(random: Random = Random.Default): Long = random.nextLong(MIN_BACKOFF_MILLIS, MAX_BACKOFF_MILLIS + 1)

/** What a failed write attempt means for the save. */
internal enum class SaveFailure {
    /** Rolled back for certain and safe to run again in a new transaction. */
    REPLAY,

    /** Rolled back after waiting too long for a lock: answered "busy" without another attempt. */
    BUSY,

    /** Anything else, thrown unchanged. */
    FAIL
}

/**
 * Classifies a failed write attempt by everything in its failure graph: causes, suppressed failures, chained SQL
 * errors and the application failure a failed rollback hides. A signal that the attempt must not run again always
 * wins over one that it may, wherever each appears:
 *
 * 1. an [Error], interruption or cancellation, a rollback that failed (a [TransactionSystemException] carrying the
 *    attempt's own failure), and any failure whose outcome is unknown (lost or killed connection, SQLState class 08,
 *    failed transaction start or heuristic commit): [SaveFailure.FAIL];
 * 2. a constraint violation, except the duplicate key of the new profile's own insert ([ProfileIdTaken]):
 *    [SaveFailure.FAIL];
 * 3. a lock wait timeout (1205): [SaveFailure.BUSY];
 * 4. a deadlock (1213), a serialization failure (SQLState 40001, also reported at commit) or [ProfileIdTaken]:
 *    [SaveFailure.REPLAY];
 * 5. everything else: [SaveFailure.FAIL].
 *
 * @param error The failure, possibly wrapped by Spring, Hibernate or the transaction manager.
 * @return The classification.
 */
internal fun classify(error: Throwable): SaveFailure {
    val graph = failureGraph(error)
    val sql = graph.keys.filterIsInstance<SQLException>()
    return when {
        graph.keys.any { it is Error || it is InterruptedException || it is CancellationException || failedRollback(it) || ambiguous(it) } -> {
            SaveFailure.FAIL
        }

        graph.any { (failure, underTaken) -> integrityViolation(failure) && !(underTaken && failure is SQLException && failure.errorCode == DUPLICATE_KEY) } -> {
            SaveFailure.FAIL
        }

        sql.any { it.errorCode == LOCK_WAIT_TIMEOUT } -> {
            SaveFailure.BUSY
        }

        graph.keys.any { it is ProfileIdTaken } || sql.any { it.errorCode == DEADLOCK || it.sqlState == SERIALIZATION_FAILURE } -> {
            SaveFailure.REPLAY
        }

        else -> {
            SaveFailure.FAIL
        }
    }
}

/**
 * Whether a failed write attempt can safely run again in a new transaction: see [classify].
 *
 * @param error The failure.
 * @return Whether to replay.
 */
internal fun retryable(error: Throwable): Boolean = classify(error) == SaveFailure.REPLAY

/**
 * Whether a failure that ended a save means "busy, try again shortly" rather than an error: a [retryable] one whose
 * attempts ran out, or a lock wait timeout.
 *
 * @param error The failure.
 * @return Whether to answer 503 `PROFILE_SAVE_BUSY`.
 */
internal fun busy(error: Throwable): Boolean = classify(error) != SaveFailure.FAIL

/**
 * Whether [failure] reports a rollback that itself failed: Spring's transaction template then throws the rollback's
 * [TransactionSystemException] with the attempt's failure as its application exception, which a commit failure lacks.
 */
private fun failedRollback(failure: Throwable): Boolean = failure is TransactionSystemException && failure.applicationException != null

/** Whether [failure] leaves the outcome of the statement or the commit unknown. */
private fun ambiguous(failure: Throwable): Boolean =
    failure is IOException ||
        failure is HeuristicCompletionException ||
        failure is CannotCreateTransactionException ||
        failure is SQLTransientConnectionException ||
        failure is SQLNonTransientConnectionException ||
        failure is SQLRecoverableException ||
        (failure is SQLException && (failure.sqlState?.startsWith(CONNECTION_FAILURE_CLASS) == true || failure.errorCode in AMBIGUOUS_ERRORS))

/** Whether [failure] reports a constraint violation. */
private fun integrityViolation(failure: Throwable): Boolean =
    failure is SQLException && (failure.errorCode in INTEGRITY_ERRORS || failure.sqlState?.startsWith(INTEGRITY_FAILURE_CLASS) == true)

/**
 * Every failure reachable from [error], each visited once even when the graph has cycles, mapped to whether it was
 * reached only below a [ProfileIdTaken].
 */
private fun failureGraph(error: Throwable): Map<Throwable, Boolean> {
    val seen = IdentityHashMap<Throwable, Boolean>()
    val pending = ArrayDeque(listOf(error to false))
    while (pending.isNotEmpty()) {
        val (failure, parentTaken) = pending.removeLast()
        val underTaken = parentTaken || failure is ProfileIdTaken
        val known = seen[failure]
        if (known == false || known == underTaken) continue
        seen[failure] = underTaken
        val next =
            listOfNotNull(failure.cause, (failure as? SQLException)?.nextException, (failure as? TransactionSystemException)?.applicationException) +
                failure.suppressed
        next.forEach { pending.addLast(it to underTaken) }
    }
    return seen
}

/** The vendor codes of the SQL errors in a failure, for logs. */
private fun sqlCodes(error: Throwable): List<Int> =
    failureGraph(error)
        .keys
        .filterIsInstance<SQLException>()
        .map { it.errorCode }
        .distinct()

/** The SQL errors in a failure's graph, used to recognise the profile insert's duplicate key. */
private fun sqlErrors(error: Throwable): Sequence<SQLException> = failureGraph(error).keys.asSequence().filterIsInstance<SQLException>()
