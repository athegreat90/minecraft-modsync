package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.PersonalProfile
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The benchmark's accounting, CSV reconciliation, persistence validation and credential renewal rule, without a server. */
class ProfileLoadLedgerTest {
    private fun op(
        slot: Int,
        status: Int? = 200
    ) = Operation(true, "u", "p$slot", status, if (status == null) Outcome.TIMEOUT else null, null, "c$slot", slot * 10L, slot * 10L + 5)

    /** A slot in the middle that never answers keeps its own row; later slots keep their numbers. */
    @Test
    fun aMissingMiddleSlotKeepsEverySlotNumber() {
        val ledger = Ledger(3)
        (0..2).forEach { ledger.start(it) }
        ledger.complete(0, op(0))
        ledger.complete(2, op(2))
        ledger.close(0..2)
        val outcomes = mapOf(0 to Outcome.SAVED, 2 to Outcome.SAVED)

        val summary = summarize(ledger, outcomes, 1.0)
        val rows = requestRows("s", 1, ledger, outcomes)

        assertEquals(listOf("COMPLETED", "INCOMPLETE", "COMPLETED"), rows.map { it.split(',')[3] })
        assertEquals(listOf("p0", "", "p2"), rows.map { it.split(',')[6] })
        assertEquals(
            listOf(3, 2, 1, 0),
            listOf("planned", "completed", "incomplete", "neverStarted").map {
                summary
                    .getValue(it)
                    .jsonPrimitive.content
                    .toInt()
            }
        )
        reconcile(rows, summary)
    }

    /** A slot that never started is counted as never started, not as incomplete, and not as started. */
    @Test
    fun aNeverStartedSlotIsAccountedSeparately() {
        val ledger = Ledger(2)
        ledger.start(0)
        ledger.complete(0, op(0))
        ledger.close(0..1)

        val summary = summarize(ledger, mapOf(0 to Outcome.SAVED), 1.0)

        assertEquals(SlotState.NEVER_STARTED, ledger.state(1))
        assertEquals(
            listOf(1, 0, 1),
            listOf("started", "incomplete", "neverStarted").map {
                summary
                    .getValue(it)
                    .jsonPrimitive.content
                    .toInt()
            }
        )
        reconcile(requestRows("s", 1, ledger, mapOf(0 to Outcome.SAVED)), summary)
    }

    /** A completion after the close, or a second completion, changes nothing. */
    @Test
    fun lateAndDuplicateCompletionsAreIgnored() {
        val ledger = Ledger(2)
        ledger.start(0)
        ledger.start(1)
        assertTrue(ledger.complete(0, op(0)))
        assertFalse(ledger.complete(0, op(0, 500)), "duplicate completion")
        ledger.close(0..1)
        assertFalse(ledger.complete(1, op(1)), "late completion")
        assertFalse(ledger.start(1), "restart after close")

        assertEquals(200, ledger.completedAt(0)?.status)
        assertEquals(SlotState.INCOMPLETE, ledger.state(1))
        assertEquals(1, ledger.incomplete())
    }

    /** A client timeout is a completed operation with outcome TIMEOUT, in the CSV and in the summary alike. */
    @Test
    fun aTimeoutRowIsReconciled() {
        val ledger = Ledger(1)
        ledger.start(0)
        ledger.complete(0, op(0, null))
        ledger.close(0..0)
        val outcomes = mapOf(0 to Outcome.TIMEOUT)

        val summary = summarize(ledger, outcomes, 1.0)
        val rows = requestRows("s", 1, ledger, outcomes)

        assertEquals("TIMEOUT", rows.single().split(',')[8])
        assertEquals(
            1,
            summary
                .getValue("TIMEOUT")
                .jsonPrimitive.content
                .toInt()
        )
        reconcile(rows, summary)
    }

    /** Rows of another scenario (the warm-up) or a missing row make the reconciliation fail. */
    @Test
    fun reconciliationRefusesForeignOrMissingRows() {
        val ledger = Ledger(2)
        (0..1).forEach {
            ledger.start(it)
            ledger.complete(it, op(it))
        }
        ledger.close(0..1)
        val outcomes = mapOf(0 to Outcome.SAVED, 1 to Outcome.SAVED)
        val summary = summarize(ledger, outcomes, 1.0)
        val rows = requestRows("s", 1, ledger, outcomes)
        val warmup = requestRows("warmup", 0, ledger, outcomes)

        assertFailsWith<IllegalStateException> { reconcile(warmup + rows, summary) }
        assertFailsWith<IllegalStateException> { reconcile(rows.take(1), summary) }
        assertFailsWith<IllegalStateException> { reconcile(rows.reversed(), summary) }
        reconcile(rows, summary)
    }

    /** The accounting invariants hold or the summary refuses to report. */
    @Test
    fun summaryRefusesOutcomesThatDoNotMatchTheLedger() {
        val ledger = Ledger(1)
        ledger.start(0)
        ledger.complete(0, op(0))
        ledger.close(0..0)

        assertFailsWith<IllegalStateException> { summarize(ledger, emptyMap(), 1.0) }
        assertFailsWith<IllegalStateException> { summarize(ledger, mapOf(0 to Outcome.SAVED, 1 to Outcome.SAVED), 1.0) }
    }

    private fun artifact(project: String) = Artifact(project, "v-$project", "$project.jar", project.padEnd(128, 'a'), 1, null, setOf("1.21.1"), setOf("neoforge"), Classification.CLIENT_ONLY)

    private val expected = PersonalProfile("id", "load-s1", listOf(artifact("a"), artifact("b")))

    private fun stored(
        payload: PersonalProfile = expected,
        owner: String = "alice",
        children: Map<String, Artifact> = payload.artifacts.associateBy { it.projectId }
    ) = mapOf("id" to StoredProfile(owner, payload, children))

    private val saved = mapOf("id" to listOf(Submission("alice", expected, "c1")))

    /** The exact expected state has no violation. */
    @Test
    fun theExpectedStateHasNoViolation() {
        assertEquals(emptyList(), persistenceViolations(saved, stored(), mapOf("c1" to 1), 1))
    }

    /** A payload that differs from what was submitted, even only in order, is a violation. */
    @Test
    fun aWrongPayloadIsAViolation() {
        val reordered = expected.copy(artifacts = expected.artifacts.reversed())
        assertEquals(listOf("payload of id equals no successful submission of its last round"), persistenceViolations(saved, stored(reordered), mapOf("c1" to 1), 1))
    }

    /** A missing artifact row is a violation even though the payload is right. */
    @Test
    fun aMissingArtifactRowIsAViolation() {
        val violations = persistenceViolations(saved, stored(children = mapOf("a" to artifact("a"))), mapOf("c1" to 1), 1)
        assertEquals(listOf("artifact rows of id differ from its saved submission"), violations)
    }

    /** A missing audit row is caught even when a duplicate elsewhere keeps the total right. */
    @Test
    fun aMissingAuditCompensatedByADuplicateIsAViolation() {
        val two = mapOf("id" to listOf(Submission("alice", expected, "c1"), Submission("alice", expected.copy(name = "load-s2"), "c2")))
        val violations = persistenceViolations(two, stored(), mapOf("c1" to 2), 2)
        assertEquals(listOf("correlation c1 has 2 audit rows", "correlation c2 has 0 audit rows"), violations)
    }

    /** A profile owned by someone other than its saving player is a violation. */
    @Test
    fun theWrongOwnerIsAViolation() {
        assertEquals(listOf("owner of id is not the saving player"), persistenceViolations(saved, stored(owner = "bob"), mapOf("c1" to 1), 1))
    }

    /** A stored profile left by an earlier, superseded submission matches no successful save of this scenario. */
    @Test
    fun aStaleReplacementIsAViolation() {
        val stale = expected.copy(name = "load-g0")
        assertEquals(listOf("payload of id equals no successful submission of its last round"), persistenceViolations(saved, stored(stale), mapOf("c1" to 1), 1))
    }

    /** Two sequential successful replacements: the earlier payload and rows left behind are a violation. */
    @Test
    fun anEarlierRoundLeftBehindIsAViolation() {
        val later = expected.copy(name = "load-s2", artifacts = listOf(artifact("c")))
        val sequential = mapOf("id" to listOf(Submission("alice", expected, "c1", 0), Submission("alice", later, "c2", 1)))

        val left = persistenceViolations(sequential, stored(), mapOf("c1" to 1, "c2" to 1), 2)
        val applied = persistenceViolations(sequential, stored(later), mapOf("c1" to 1, "c2" to 1), 2)

        assertEquals(listOf("payload of id equals no successful submission of its last round"), left)
        assertEquals(emptyList(), applied)
    }

    /** Either successful save of the last concurrent round may be the final state; one of an earlier round may not. */
    @Test
    fun eitherWinnerOfTheLastConcurrentRoundPasses() {
        val first = expected.copy(name = "load-s2")
        val second = expected.copy(name = "load-s3", artifacts = expected.artifacts.reversed())
        val concurrent = mapOf("id" to listOf(Submission("alice", expected, "c1", 0), Submission("alice", first, "c2", 1), Submission("alice", second, "c3", 1)))
        val audits = mapOf<String?, Int>("c1" to 1, "c2" to 1, "c3" to 1)

        assertEquals(emptyList(), persistenceViolations(concurrent, stored(first), audits, 3))
        assertEquals(emptyList(), persistenceViolations(concurrent, stored(second), audits, 3))
        assertEquals(listOf("payload of id equals no successful submission of its last round"), persistenceViolations(concurrent, stored(expected), audits, 3))
    }

    /** A stale physical name column is a violation even when the payload is right. */
    @Test
    fun aStaleNameColumnIsAViolation() {
        val stale = mapOf("id" to StoredProfile("alice", expected, expected.artifacts.associateBy { it.projectId }, "load-s0"))
        assertEquals(listOf("name column of id differs from its saved submission"), persistenceViolations(saved, stale, mapOf("c1" to 1), 1))
    }

    /** A child row stored under another spelling of the id is counted and reported, though the exact rows match. */
    @Test
    fun aChildRowUnderAnotherSpellingIsAViolation() {
        val stray = mapOf("id" to StoredProfile("alice", expected, expected.artifacts.associateBy { it.projectId }, expected.name, 3))
        assertEquals(listOf("1 artifact rows of id are stored under another spelling of its id"), persistenceViolations(saved, stray, mapOf("c1" to 1), 1))
    }

    /** Two successful saves answering the same correlation, with an unrelated audit row keeping the total, are violations. */
    @Test
    fun aSharedCorrelationWithAnUnrelatedAuditIsAViolation() {
        val two = mapOf("id" to listOf(Submission("alice", expected, "c1"), Submission("alice", expected.copy(name = "load-s2"), "c1")))
        val violations = persistenceViolations(two, stored(), mapOf("c1" to 1, "c9" to 1), 2)
        assertEquals(listOf("correlation c1 answered 2 successful saves", "correlation c9 has 1 audit rows"), violations)
    }

    /** A save without a correlation id, or a blank one, is a violation, also when a null-keyed audit row exists. */
    @Test
    fun aMissingOrBlankCorrelationIsAViolation() {
        val missing = mapOf("id" to listOf(Submission("alice", expected, null)))
        val blank = mapOf("id" to listOf(Submission("alice", expected, " ")))

        assertEquals(listOf("a successful save of id answered no correlation id", "correlation null has 1 audit rows"), persistenceViolations(missing, stored(), mapOf(null to 1), 1))
        assertEquals(listOf("a successful save of id answered no correlation id", "correlation   has 1 audit rows"), persistenceViolations(blank, stored(), mapOf(" " to 1), 1))
    }

    /** The whole exported CSV must hold exactly each written scenario's planned rows, and nothing from another generation. */
    @Test
    fun anExportWithRowsOfAnotherScenarioIsRefused() {
        val rows = REQUEST_CSV_HEADER + "s,1,0,COMPLETED\ns,1,1,COMPLETED\n"

        assertEquals(emptyList(), exportMismatches(rows, mapOf(("s" to 1) to 2)))
        assertEquals(listOf("s generation 1: 2 csv rows for 1 planned"), exportMismatches(rows, mapOf(("s" to 1) to 1)))
        assertEquals(listOf("f generation 7: 1 csv rows for 0 planned"), exportMismatches(rows + "f,7,0,INCOMPLETE\n", mapOf(("s" to 1) to 2)))
    }

    /** Credentials are renewed before they come within the margin of expiry, and also once expired. */
    @Test
    fun credentialsAreRenewedWithinTheMargin() {
        val now = Instant.parse("2026-12-18T12:00:00Z")
        val margin = Duration.ofMinutes(15)

        assertFalse(renewalDue(now.plus(Duration.ofMinutes(16)), now, margin))
        assertTrue(renewalDue(now.plus(Duration.ofMinutes(14)), now, margin))
        assertTrue(renewalDue(now.minusSeconds(1), now, margin))
    }

    private fun save(
        user: String,
        profile: String,
        status: Int?
    ) = Operation(true, user, profile, status, if (status == null) Outcome.TIMEOUT else null, null, "c-$user-$profile", 0, 1)

    private fun outcomes(
        mode: String,
        owners: Map<String, String>,
        vararg operations: Operation
    ) = classifyOutcomes(mode, operations.withIndex().toList(), owners).toSortedMap().values.toList()

    /** One writer saving fresh ids: every save succeeds. */
    @Test
    fun oneWriterOnFreshIdsSaves() {
        assertEquals(listOf(Outcome.SAVED, Outcome.SAVED), outcomes("same-id-two-users", mapOf("x" to "alice", "y" to "alice"), save("alice", "x", 200), save("alice", "y", 200)))
    }

    /** Two users race for one id: the winner saved, so the loser's 409 is the expected conflict. */
    @Test
    fun theLoserOfARaceTheOwnerWonHasTheExpectedConflict() {
        assertEquals(listOf(Outcome.SAVED, Outcome.EXPECTED_CONFLICT), outcomes("same-id-two-users", mapOf("x" to "alice"), save("alice", "x", 200), save("bob", "x", 409)))
    }

    /** A 409 against an owner who saved nothing in the scenario (one writer, seeded or foreign ownership) is unexpected. */
    @Test
    fun aConflictWithoutTheOwnersSuccessfulSaveIsUnexpected() {
        assertEquals(listOf(Outcome.UNEXPECTED_CONFLICT), outcomes("same-id-two-users", mapOf("x" to "bob"), save("alice", "x", 409)))
        assertEquals(listOf(Outcome.UNEXPECTED_CONFLICT, Outcome.UNEXPECTED_CONFLICT), outcomes("same-id-two-users", mapOf("x" to "seeder"), save("alice", "x", 409), save("bob", "x", 409)))
    }

    /** Every request for an id answering 409, or the owner's own attempt not succeeding, never makes a conflict expected. */
    @Test
    fun noConflictIsExpectedWhenTheWinningSaveIsMissing() {
        assertEquals(listOf(Outcome.UNEXPECTED_CONFLICT, Outcome.UNEXPECTED_CONFLICT), outcomes("same-id-two-users", mapOf("x" to "bob"), save("alice", "x", 409), save("bob", "x", 409)))
        assertEquals(listOf(Outcome.TIMEOUT, Outcome.UNEXPECTED_CONFLICT), outcomes("same-id-two-users", mapOf("x" to "alice"), save("alice", "x", null), save("bob", "x", 409)))
    }

    /** A stored owner other than the player who saved: the loser's 409 is unexpected and the saved payload is a violation. */
    @Test
    fun anIncorrectFinalOwnerIsNeverExpected() {
        assertEquals(listOf(Outcome.SAVED, Outcome.UNEXPECTED_CONFLICT), outcomes("same-id-two-users", mapOf("x" to "carol"), save("alice", "x", 200), save("bob", "x", 409)))
        val submitted = PersonalProfile("x", "n", emptyList())
        val violations = persistenceViolations(mapOf("x" to listOf(Submission("alice", submitted, "c1"))), mapOf("x" to StoredProfile("carol", submitted, emptyMap())), mapOf("c1" to 1), 1)
        assertTrue(violations.any { "owner of x" in it }, violations.toString())
    }

    /** Outside the two-user same-id mode, every 409 is unexpected. */
    @Test
    fun aConflictInAnotherModeIsUnexpected() {
        assertEquals(listOf(Outcome.SAVED, Outcome.UNEXPECTED_CONFLICT), outcomes("distinct-two-users", mapOf("x" to "alice"), save("alice", "x", 200), save("bob", "x", 409)))
    }
}
