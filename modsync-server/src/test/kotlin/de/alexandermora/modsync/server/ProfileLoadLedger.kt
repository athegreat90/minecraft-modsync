package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.PersonalProfile
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.math.ceil

/** The one terminal outcome of a completed benchmark operation. */
enum class Outcome {
    SAVED,
    READ,
    EXPECTED_CONFLICT,
    UNEXPECTED_CONFLICT,
    HTTP_500,
    HTTP_503,
    OTHER_STATUS,
    TRANSPORT_ERROR,
    TIMEOUT;

    /** Whether this outcome fails a candidate run. */
    val unexpected get() = this !in setOf(SAVED, READ, EXPECTED_CONFLICT)
}

/**
 * One completed benchmark operation, as observed by the client.
 *
 * @property put Whether it was a save (otherwise a list).
 * @property status HTTP status, or null when no answer arrived.
 * @property transport [Outcome.TIMEOUT] or [Outcome.TRANSPORT_ERROR] when no answer arrived.
 * @property code Failure code of a 503 body, if any.
 */
data class Operation(
    val put: Boolean,
    val user: String,
    val profile: String,
    val status: Int?,
    val transport: Outcome?,
    val code: String?,
    val correlation: String?,
    val beginNanos: Long,
    val endNanos: Long
) {
    val millis get() = (endNanos - beginNanos) / 1_000_000.0
}

/** Where one planned operation's slot ended. */
enum class SlotState { COMPLETED, INCOMPLETE, NEVER_STARTED }

/**
 * The record of one scenario: every planned operation has one slot that moves once from not started to started and
 * once more to completed, or is closed as incomplete (started, no answer in time) or never started. A completion
 * arriving after the close, or a second one, is ignored, so every operation is counted exactly once.
 */
class Ledger(
    val planned: Int
) {
    private class Started(
        val nanos: Long
    )

    private class Incomplete(
        val startNanos: Long
    )

    private val slots = AtomicReferenceArray<Any?>(planned)

    /** Marks [slot] as started now; false when it was already started or closed. */
    fun start(
        slot: Int,
        nanos: Long = System.nanoTime()
    ): Boolean = slots.compareAndSet(slot, null, Started(nanos))

    /** Records the completed operation of a started [slot]; false when it was not started, already completed or closed. */
    fun complete(
        slot: Int,
        operation: Operation
    ): Boolean {
        val current = slots[slot]
        return current is Started && slots.compareAndSet(slot, current, operation)
    }

    /** Closes every unfinished slot of [range]: started ones as incomplete, the others as never started. */
    fun close(range: IntRange) =
        range.forEach { slot ->
            slots.getAndUpdate(slot) { current ->
                when (current) {
                    null -> NEVER_STARTED
                    is Started -> Incomplete(current.nanos)
                    else -> current
                }
            }
        }

    /** The completed operation of [slot], or null when it is still running or was closed. */
    fun completedAt(slot: Int): Operation? = slots[slot] as? Operation

    /** When [slot] started, or null when it never did. */
    fun startNanos(slot: Int): Long? =
        when (val current = slots[slot]) {
            is Started -> current.nanos
            is Incomplete -> current.startNanos
            is Operation -> current.beginNanos
            else -> null
        }

    /** Where [slot] ended; only valid after [close]. */
    fun state(slot: Int): SlotState =
        when (val current = slots[slot]) {
            is Operation -> SlotState.COMPLETED
            is Incomplete -> SlotState.INCOMPLETE
            NEVER_STARTED -> SlotState.NEVER_STARTED
            else -> error("slot $slot is still open: $current")
        }

    /** The completed operations with their slot numbers, in slot order. */
    fun completed(): List<IndexedValue<Operation>> = (0 until planned).mapNotNull { slot -> completedAt(slot)?.let { IndexedValue(slot, it) } }

    fun incomplete(): Int = (0 until planned).count { slots[it] is Incomplete }

    fun neverStarted(): Int = (0 until planned).count { slots[it] === NEVER_STARTED }

    /** Started operations: completed or incomplete. */
    fun started(): Int = (0 until planned).count { slots[it] != null && slots[it] !== NEVER_STARTED }

    private companion object {
        val NEVER_STARTED = Any()
    }
}

/**
 * Everything a scenario's ledger shows: counts per outcome with the invariants `planned = completed + incomplete +
 * neverStarted` and `started = completed + incomplete`, rates over the measured wall time, and latency percentiles of
 * clearly named populations.
 *
 * @param outcomes Outcome of each completed operation, by slot.
 */
fun summarize(
    ledger: Ledger,
    outcomes: Map<Int, Outcome>,
    wallSeconds: Double
): JsonObject {
    val operations = ledger.completed()
    check(operations.map { it.index }.toSet() == outcomes.keys) { "accounting: outcomes do not match the completed slots" }
    val counts = Outcome.entries.associateWith { outcome -> outcomes.values.count { it == outcome } }
    check(ledger.planned == operations.size + ledger.incomplete() + ledger.neverStarted()) { "accounting: planned != completed + incomplete + neverStarted" }
    check(ledger.started() == operations.size + ledger.incomplete()) { "accounting: started != completed + incomplete" }

    fun rate(n: Int) = if (wallSeconds > 0) n / wallSeconds else 0.0
    val puts = operations.filter { it.value.put && it.value.status != null }
    return buildJsonObject {
        put("planned", ledger.planned)
        put("started", ledger.started())
        put("completed", operations.size)
        put("incomplete", ledger.incomplete())
        put("neverStarted", ledger.neverStarted())
        counts.forEach { (outcome, n) -> put(outcome.name, n) }
        put("wallSeconds", wallSeconds)
        put("savedPerSecond", rate(counts.getValue(Outcome.SAVED)))
        put("readsPerSecond", rate(counts.getValue(Outcome.READ)))
        put("completedPerSecond", rate(operations.size))
        put("expectedConflictsPerSecond", rate(counts.getValue(Outcome.EXPECTED_CONFLICT)))
        percentiles("savedPut", puts.filter { outcomes[it.index] == Outcome.SAVED }.map { it.value.millis })
        percentiles("allPut", puts.map { it.value.millis })
        percentiles("get", operations.filter { !it.value.put && it.value.status != null }.map { it.value.millis })
        put(
            "busyCodes",
            buildJsonObject {
                operations
                    .mapNotNull { it.value.code }
                    .groupingBy { it }
                    .eachCount()
                    .forEach { (code, n) -> put(code, n) }
            }
        )
    }
}

/**
 * The unqualified record of a scenario that failed after its rounds ran: its accounting, the probe deltas if they
 * were read, why its rounds stopped and the failure.
 */
fun partialRecord(
    scenario: String,
    mode: String,
    generation: Int,
    ledger: Ledger,
    measured: JsonObject,
    stopped: String?,
    failure: Exception,
    warmup: Boolean
) = buildJsonObject {
    put("scenario", scenario)
    put("mode", mode)
    put("generation", generation)
    put("planned", ledger.planned)
    put("started", ledger.started())
    put("completed", ledger.completed().size)
    put("incomplete", ledger.incomplete())
    put("neverStarted", ledger.neverStarted())
    measured.forEach { (key, value) -> put(key, value) }
    put("stopped", stopped ?: "")
    put("failure", "${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(200)}")
    put("partial", true)
    put("warmup", warmup)
    put("qualified", false)
}

/**
 * The terminal outcome of each completed operation, by slot. A 409 is expected only in `same-id-two-users`, for the
 * player who does not own the id, and only when the stored owner saved that id successfully in this scenario: a
 * conflict with seeded or foreign ownership, or one whose winning save is missing, is unexpected.
 *
 * @param owners The stored owner of each saved id.
 */
fun classifyOutcomes(
    mode: String,
    operations: List<IndexedValue<Operation>>,
    owners: Map<String, String>
): Map<Int, Outcome> {
    val winners = operations.filter { it.value.put && it.value.status == 200 }.map { it.value.profile to it.value.user }.toSet()
    return operations.associate { (slot, op) ->
        val owner = owners[op.profile]
        slot to
            when {
                op.transport != null -> op.transport
                op.status == 200 -> if (op.put) Outcome.SAVED else Outcome.READ
                op.status == 409 && op.put && mode == "same-id-two-users" && owner != null && owner != op.user && (op.profile to owner) in winners -> Outcome.EXPECTED_CONFLICT
                op.status == 409 -> Outcome.UNEXPECTED_CONFLICT
                op.status == 500 -> Outcome.HTTP_500
                op.status == 503 -> Outcome.HTTP_503
                else -> Outcome.OTHER_STATUS
            }
    }
}

/** The outcome column of a completed operation whose scenario failed before it was classified. */
const val UNCLASSIFIED = "UNCLASSIFIED"

/**
 * Checks a whole exported request CSV against the scenarios written to the JSON: every row belongs to one of them
 * (same scenario name and generation), and each has exactly its planned number of rows.
 *
 * @param csv The exported CSV, header included.
 * @param planned Planned operations by scenario name and generation.
 * @return One line per mismatch, empty when the export matches.
 */
fun exportMismatches(
    csv: String,
    planned: Map<Pair<String, Int>, Int>
): List<String> {
    val rows =
        csv
            .lineSequence()
            .drop(1)
            .filter(String::isNotBlank)
            .map { it.split(',') }
            .groupingBy { it[0] to it[1].toInt() }
            .eachCount()
    return (planned.keys + rows.keys).mapNotNull { key ->
        val expected = planned[key] ?: 0
        val actual = rows[key] ?: 0
        if (expected == actual) null else "${key.first} generation ${key.second}: $actual csv rows for $expected planned"
    }
}

/** Header of the per-request CSV. */
const val REQUEST_CSV_HEADER = "scenario,generation,slot,state,method,user,profile,status,outcome,millis,correlation\n"

/** One CSV row per planned slot, completed or not, keeping each slot's own number. */
fun requestRows(
    scenario: String,
    generation: Int,
    ledger: Ledger,
    outcomes: Map<Int, Outcome>
): List<String> =
    (0 until ledger.planned).map { slot ->
        val op = ledger.completedAt(slot)
        val state = ledger.state(slot)
        if (op == null) {
            "$scenario,$generation,$slot,$state,,,,,,,"
        } else {
            "$scenario,$generation,$slot,$state,${if (op.put) "PUT" else "GET"},${op.user},${op.profile},${op.status ?: ""},${outcomes[slot] ?: UNCLASSIFIED},${op.millis},${op.correlation ?: ""}"
        }
    }

/** Checks that [rows] of one scenario account for exactly what its [summary] reports; throws on any difference. */
fun reconcile(
    rows: List<String>,
    summary: JsonObject
) {
    val fields = rows.map { it.split(',') }

    fun reported(key: String) =
        summary
            .getValue(key)
            .jsonPrimitive.content
            .toInt()
    check(fields.size == reported("planned")) { "csv rows ${fields.size} != planned ${reported("planned")}" }
    check(fields.map { it[2].toInt() } == (0 until fields.size).toList()) { "csv slots are not 0..planned-1 in order" }
    SlotState.entries.forEach { state ->
        val key =
            when (state) {
                SlotState.COMPLETED -> "completed"
                SlotState.INCOMPLETE -> "incomplete"
                SlotState.NEVER_STARTED -> "neverStarted"
            }
        check(fields.count { it[3] == state.name } == reported(key)) { "csv $state rows != $key" }
    }
    Outcome.entries.forEach { outcome -> check(fields.count { it[8] == outcome.name } == reported(outcome.name)) { "csv $outcome rows != summary" } }
}

/** Nearest-rank percentiles in milliseconds, or -1 for an empty population. */
private fun JsonObjectBuilder.percentiles(
    population: String,
    millis: List<Double>
) {
    val sorted = millis.sorted()
    put("${population}Count", sorted.size)
    listOf(50, 95, 99).forEach { p -> put("${population}P$p", if (sorted.isEmpty()) -1.0 else sorted[maxOf(0, ceil(p / 100.0 * sorted.size).toInt() - 1)]) }
}

/**
 * One successful save as the client submitted it.
 *
 * @property expected The profile the server must have stored for it: the submitted name and the served artifacts.
 * @property round The round it ran in; rounds never overlap, so only the last round's saves can be the final state.
 */
data class Submission(
    val user: String,
    val expected: PersonalProfile,
    val correlation: String?,
    val round: Int = 0
)

/** What the database holds for one profile id: owner, payload, the physical name column and artifact rows by project id. */
data class StoredProfile(
    val owner: String,
    val payload: PersonalProfile,
    val children: Map<String, Artifact?>,
    val name: String = payload.name,
    val rawChildRows: Int = children.size
)

/**
 * Checks the database against what the successful saves submitted, independently of what the server stored: every
 * saved id is owned by its saving player; its payload equals exactly one successful submission of the last round that
 * saved that id (ordered artifacts, hashes and versions), and its name column that submission's name; its artifact
 * rows hold exactly that submission's last artifact per project; every successful save answered a non-blank
 * correlation id no other save answered, and the audit rows hold each of those once and nothing else.
 *
 * @param saved Successful submissions by profile id.
 * @param stored What the database holds, by profile id.
 * @param audits `profile-saved` audit rows written during the scenario, by correlation id.
 * @param auditTotal All `profile-saved` audit rows written during the scenario.
 * @return One line per violation, empty when the database matches.
 */
fun persistenceViolations(
    saved: Map<String, List<Submission>>,
    stored: Map<String, StoredProfile>,
    audits: Map<String?, Int>,
    auditTotal: Int
): List<String> {
    val violations = mutableListOf<String>()
    saved.forEach { (id, submissions) ->
        val row = stored[id]
        if (row == null) {
            violations += "profile $id of a successful save is missing"
            return@forEach
        }
        if (submissions.any { it.user != row.owner }) violations += "owner of $id is not the saving player"
        if (row.rawChildRows != row.children.size) violations += "${row.rawChildRows - row.children.size} artifact rows of $id are stored under another spelling of its id"
        val last = submissions.maxOf { it.round }
        val match = submissions.filter { it.round == last && it.expected == row.payload }
        if (match.isEmpty()) {
            violations += "payload of $id equals no successful submission of its last round"
        } else {
            if (row.name != match.first().expected.name) violations += "name column of $id differs from its saved submission"
            val expectedRows =
                match
                    .first()
                    .expected.artifacts
                    .associateBy { it.projectId }
            if (row.children != expectedRows) violations += "artifact rows of $id differ from its saved submission"
        }
    }
    val all = saved.values.flatten()
    all.filter { it.correlation.isNullOrBlank() }.forEach { violations += "a successful save of ${it.expected.id} answered no correlation id" }
    val expected = all.mapNotNull { it.correlation?.takeIf(String::isNotBlank) }.groupingBy { it }.eachCount()
    expected.filterValues { it > 1 }.forEach { (correlation, saves) -> violations += "correlation $correlation answered $saves successful saves" }
    (expected.keys + audits.keys).forEach { key ->
        val rows = audits[key] ?: 0
        if (rows != (if (key in expected) 1 else 0)) violations += "correlation $key has $rows audit rows"
    }
    if (auditTotal != all.size) violations += "audit events $auditTotal for ${all.size} saves"
    return violations
}

/** Whether credentials expiring at [expiresAt] must be renewed at [now]: they expire within [margin], or already did. */
fun renewalDue(
    expiresAt: Instant,
    now: Instant,
    margin: Duration
): Boolean = Duration.between(now, expiresAt) < margin

/** Ownership modes of the populated matrix. */
val LOAD_MODES = listOf("distinct-same-user", "distinct-two-users", "same-id-same-user", "same-id-two-users", "replace-same-owner", "mixed")

/** The scenarios of the `full` load profile. */
fun fullScenarios(requests: Int) =
    (1..3).flatMap {
        listOf(0, 3).flatMap { artifacts ->
            listOf(true, false).flatMap { sequential ->
                LOAD_MODES.flatMap { mode -> listOf(1, 2, 5, 10, 20).map { writers -> ProfileLoadBenchmark.Spec("populated", writers, mode, sequential, artifacts, requests) } }
            }
        } +
            listOf(2, 5, 20).flatMap { writers -> listOf("distinct-two-users", "same-id-two-users").map { ProfileLoadBenchmark.Spec("empty", writers, it, false, 3, requests) } } +
            listOf(1, 5).map { ProfileLoadBenchmark.Spec("populated", it, "distinct-two-users", false, 200, 20) }
    }

/** The scenarios of the WP03 performance smoke comparison (`docs/performance/profile-save-concurrency.md`). */
fun smokeScenarios(requests: Int) =
    listOf(
        ProfileLoadBenchmark.Spec("populated", 1, "replace-same-owner", false, 0, requests),
        ProfileLoadBenchmark.Spec("populated", 1, "distinct-same-user", false, 3, requests),
        ProfileLoadBenchmark.Spec("populated", 20, "replace-same-owner", false, 0, requests),
        ProfileLoadBenchmark.Spec("populated", 20, "replace-same-owner", false, 0, requests, sample = false),
        ProfileLoadBenchmark.Spec("populated", 20, "distinct-two-users", false, 0, requests),
        ProfileLoadBenchmark.Spec("populated", 20, "distinct-two-users", false, 3, requests),
        ProfileLoadBenchmark.Spec("populated", 1, "replace-same-owner", false, 200, 20),
        ProfileLoadBenchmark.Spec("populated", 20, "replace-drifted", false, 3, requests)
    )
