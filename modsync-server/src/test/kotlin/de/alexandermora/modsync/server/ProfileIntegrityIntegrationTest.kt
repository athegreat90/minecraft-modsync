package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.PersonalProfile
import de.alexandermora.modsync.domain.unauthorizedPersonalArtifacts
import de.alexandermora.modsync.protocol.Credentials
import de.alexandermora.modsync.protocol.wire
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What one profile save leaves in the database, checked against values the test computes itself: one canonical id
 * everywhere, all-or-nothing writes including the audit event, the duplicate-project contract, and the client's own
 * authorization of the stored artifacts.
 */
class ProfileIntegrityIntegrationTest : ProfileApiHarness() {
    /** The canonical id is stored as it is: one row, and the same id in the payload, the artifact rows and the audit. */
    @Test
    fun aCanonicalIdIsStoredEverywhereAsItIs() {
        val id = UUID.randomUUID().toString()
        val artifacts = listOf(artifact("canon-a"), artifact("canon-b"))

        val saved = put(alice, profile(id, "canonical", artifacts))

        assertEquals(200, saved.status, saved.body)
        assertStored(id, alice, artifacts)
        assertEquals(listOf(id), auditTargets())
    }

    /** An upper-case spelling of the id is the same profile: stored lower-case, never as a second row. */
    @Test
    fun anUpperCaseIdIsTheSameProfile() {
        val id = UUID.randomUUID().toString()
        val artifacts = listOf(artifact("upper"))

        val created = put(alice, profile(id, "upper", artifacts), path = id.uppercase())
        val replaced = put(alice, profile(id, "again", artifacts), path = id.uppercase())

        assertEquals(200, created.status, created.body)
        assertEquals(200, replaced.status, replaced.body)
        assertEquals(1, count("SELECT COUNT(*) FROM personal_profiles"))
        assertEquals(id, storedId())
        assertStored(id, alice, artifacts, name = "again")
        assertEquals(listOf(id, id), auditTargets())
    }

    /** Shortened or otherwise non-standard spellings are refused with 400 and store nothing, even for a known profile. */
    @Test
    fun nonStandardIdSpellingsAreRefused() {
        val canonical = "00000001-0001-4000-8000-000000000001"
        val mine = put(alice, profile(canonical, "mine", emptyList()))
        assertEquals(200, mine.status, mine.body)

        listOf("1-1-4000-8000-1", "0000000001-1-4000-8000-1", "${canonical}0", "00000001000140008000000000000001").forEach { spelling ->
            listOf(alice, bob).forEach { player ->
                val refused = put(player, profile(canonical, "alias", listOf(artifact("alias"))), path = spelling)
                assertEquals(400, refused.status, "$spelling: ${refused.body}")
            }
        }

        assertEquals(1, count("SELECT COUNT(*) FROM personal_profiles"))
        assertEquals(0, lookups("alias"), "a refused spelling reached Modrinth")
        assertStored(canonical, alice, emptyList(), name = "mine")
        assertEquals(listOf(canonical), auditTargets())
    }

    /** Another player cannot take over a profile through an upper-case spelling of its id. */
    @Test
    fun aForeignUpperCaseSpellingIsRefused() {
        val id = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "mine", emptyList())).status)

        val refused = put(bob, profile(id, "theirs", emptyList()), path = id.uppercase())

        assertEquals(409, refused.status, refused.body)
        assertStored(id, alice, emptyList(), name = "mine")
    }

    /** Two players saving one new id at once, one with each spelling: one row, one owner, the other refused. */
    @Test
    fun concurrentSpellingsOfOneIdKeepOneOwner() {
        repeat(5) {
            reset()
            val id = UUID.randomUUID().toString()
            val saves = listOf(alice to profile(id, "lower", emptyList()), bob to profile(id, "upper", emptyList()))
            val answers = concurrentlyWithPaths(listOf(saves[0] to id, saves[1] to id.uppercase()))

            assertEquals(1, count("SELECT COUNT(*) FROM personal_profiles"))
            assertEquals(id, storedId())
            val owner = if (answers[0].status == 200) alice else bob
            assertEquals(listOf(200, 409).sorted(), answers.map { it.status }.sorted(), answers.joinToString { it.body.take(120) })
            assertStored(id, owner, emptyList())
            assertEquals(listOf(id), auditTargets())
        }
    }

    /** A failure after the artifact rows are written rolls back the profile, its artifacts and its audit event. */
    @Test
    fun aFailureAfterTheArtifactsRollsEverythingBack() {
        fault.set { error("injected failure after the artifact rows") }
        val id = UUID.randomUUID().toString()

        val failed = put(alice, profile(id, "doomed", listOf(artifact("doomed-a"), artifact("doomed-b"))))

        assertEquals(500, failed.status)
        assertEquals(1, auditCalls.get())
        assertNothingCommitted(id)
    }

    /**
     * A failure after the audit row was inserted and flushed (seen by another connection reading uncommitted rows)
     * still rolls back the new profile, its artifacts and the audit row.
     */
    @Test
    fun aFailureAfterTheAuditInsertRollsBackACreate() {
        val id = UUID.randomUUID().toString()
        val flushed = AtomicInteger(-1)
        afterAudit.set {
            flushed.set(uncommittedAudits(id))
            error("injected failure after the audit row")
        }

        val failed = put(alice, profile(id, "doomed", listOf(artifact("audit-a"))))

        assertEquals(500, failed.status)
        assertEquals(1, flushed.get(), "the audit row had not reached the database when the failure was injected")
        assertNothingCommitted(id)
    }

    /** A replacement failing after its audit row was flushed leaves the previous profile exactly as it was. */
    @Test
    fun aFailedReplacementRestoresThePreviousProfile() {
        val id = UUID.randomUUID().toString()
        val before = listOf(artifact("keep-a"), artifact("keep-b"))
        val created = put(alice, profile(id, "before", before))
        val payload = storedPayload(id)
        val flushed = AtomicInteger(-1)
        afterAudit.set {
            flushed.set(uncommittedAudits(id))
            error("injected failure after the audit row")
        }

        val failed = put(alice, profile(id, "after", listOf(artifact("lost-c"))))

        assertEquals(500, failed.status)
        assertEquals(2, flushed.get(), "the replacement's audit row had not reached the database")
        assertEquals(payload, storedPayload(id), "the previous payload changed")
        assertStored(id, alice, before, name = "before")
        assertAuditedOnce(listOf(created))
    }

    /**
     * Duplicate project ids are accepted as before. The response, the stored payload and the download keep every
     * artifact in the order sent; the artifact rows keep one per project, the last one listed; and the client
     * authorizes exactly the stored artifacts.
     */
    @Test
    fun duplicateProjectIdsKeepTheirCurrentBehaviour() {
        val same = artifact("twin")
        val other = artifact("twin", "second file")
        val distinct = listOf(artifact("solo-a"), artifact("solo-b"))
        val cases =
            listOf(
                "identical artifact twice" to listOf(same, same),
                "two files of one project" to listOf(same, other),
                "two files, other order" to listOf(other, same),
                "distinct projects" to distinct
            )
        cases.forEach { (name, artifacts) ->
            val id = UUID.randomUUID().toString()
            val saved = put(alice, profile(id, name, artifacts))
            assertEquals(200, saved.status, saved.body)
            assertEquals(artifacts.map(::served), wire.decodeFromString(PersonalProfile.serializer(), saved.body).artifacts, name)
            assertStored(id, alice, artifacts, name = name)
            assertEquals(artifacts.last().sha512, childHash(id, artifacts.last().projectId), "$name: winning artifact row")
        }
        val replaced = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(replaced, "before", distinct)).status)
        assertEquals(200, put(alice, profile(replaced, "after", listOf(same, other))).status)
        assertStored(replaced, alice, listOf(same, other), name = "after")
        assertEquals(other.sha512, childHash(replaced, "twin"))
        assertEquals(0, count("SELECT COUNT(*) FROM personal_profile_mods WHERE profile_id = '$replaced' AND project_id LIKE 'solo-%'"))
    }

    /**
     * The client's authorization check, run on the profiles the server returns: stored artifacts are authorized
     * exactly, artifacts a replacement removed or that differ in hash, version or project are not.
     */
    @Test
    fun theClientAuthorizesExactlyTheStoredArtifacts() {
        val id = UUID.randomUUID().toString()
        val first = listOf(artifact("auth-a"), artifact("auth-b"))
        val second = listOf(artifact("auth-b"), artifact("auth-c"))
        assertEquals(200, put(alice, profile(id, "first", first)).status)
        assertEquals(200, put(alice, profile(id, "second", second)).status)
        val downloaded = profiles(alice)
        val kept = second.map(::served)

        assertEquals(emptyList(), unauthorizedPersonalArtifacts(kept, downloaded))
        val removed = served(first[0])
        val wrongHash = kept[0].copy(sha512 = "0".repeat(128))
        val wrongVersion = kept[0].copy(versionId = "v-other")
        val wrongProject = kept[0].copy(projectId = "auth-z")
        val refused = listOf(removed, wrongHash, wrongVersion, wrongProject)
        assertEquals(refused, unauthorizedPersonalArtifacts(kept + refused, downloaded))
        assertEquals(refused, unauthorizedPersonalArtifacts(refused, profiles(bob)))
    }

    /**
     * Project ids that differ only in letter case are one key under the artifact table's collation, so the profile cannot
     * store both: 409 `PROFILE_PROJECT_ID_COLLISION` before Modrinth is asked, and nothing is written. The ids are never
     * lower-cased or dropped to make the save fit.
     */
    @Test
    fun projectIdsDifferingOnlyInCaseAreRefusedBeforeTheProvider() {
        val collation =
            sql { statement ->
                statement
                    .executeQuery(
                        "SELECT COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'personal_profile_mods' AND COLUMN_NAME = 'project_id'"
                    ).use {
                        it.next()
                        it.getString(1)
                    }
            }
        assertEquals("utf8mb4_uca1400_ai_ci", collation, "the premise of this contract: project ids compare ignoring case and accents")
        val id = UUID.randomUUID().toString()

        val answer = put(alice, profile(id, "case", listOf(artifact("CaseX"), artifact("casex"))))

        assertCollision(answer)
        Mockito.verifyNoInteractions(modrinth)
        assertNothingCommitted(id)
    }

    /**
     * Ids only the collation makes equal (accents, compatibility forms) are refused by the database's own key: 409, all
     * rolled back, never replayed. Modrinth accepts only `[A-Za-z0-9_-]` ids today, so the provider is stubbed here to
     * accept them; this is the authoritative check behind the case-only pre-check.
     */
    @Test
    fun projectIdsTheCollationMakesEqualAreRefusedByTheDatabase() {
        listOf("cafe" to "café", "d" to "đ", "a" to "ａ").forEach { (first, second) ->
            val id = UUID.randomUUID().toString()
            val artifacts = listOf(artifact(first), artifact(second))

            val logged = withLenientProvider(artifacts) { replays { assertCollision(put(alice, profile(id, "accent", artifacts))) } }

            assertEquals(emptyList(), logged, "a confirmed collision is never replayed ($first/$second)")
            assertNothingCommitted(id)
        }
        assertEquals(0, auditCalls.get(), "the collision is found before the audit event")
    }

    /** A colliding replacement leaves the stored profile exactly as it was: name, payload, artifact rows and its one audit event. */
    @Test
    fun aCollidingReplacementKeepsThePreviousProfile() {
        val id = UUID.randomUUID().toString()
        val before = listOf(artifact("kept-a"), artifact("kept-b"))
        assertEquals(200, put(alice, profile(id, "before", before)).status)
        val accented = listOf(artifact("cafe"), artifact("café"))

        withLenientProvider(accented) { assertCollision(put(alice, profile(id, "after", accented))) }
        assertCollision(put(alice, profile(id, "after", listOf(artifact("Kept-A"), artifact("kept-a")))))

        assertStored(id, alice, before, name = "before")
        assertEquals(1, savedAudits(), "only the original save is audited")
    }

    /** Runs [block] while the Modrinth spy confirms every project client-only and identifies the hashes of [artifacts], whatever their ids. */
    private fun <T> withLenientProvider(
        artifacts: List<Artifact>,
        block: () -> T
    ): T {
        val byHash = artifacts.associate { it.sha512 to served(it) }
        Mockito.doReturn(JsonObject(mapOf("server_side" to JsonPrimitive("unsupported")))).`when`(modrinth).project(Mockito.anyString())
        Mockito.doAnswer { call -> call.getArgument<List<String>>(0).associateWith { byHash.getValue(it) } }.`when`(modrinth).artifacts(Mockito.anyList())
        return try {
            block()
        } finally {
            Mockito.reset(modrinth)
        }
    }

    /**
     * A stored profile whose payload lists a project that has no artifact row (as the merge-based save before WP03 could
     * leave behind) is still replaced exactly: the rows are then deleted by profile id instead of by key.
     */
    @Test
    fun aProfileWithAMissingArtifactRowIsReplacedExactly() {
        val id = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "before", listOf(artifact("drift-a"), artifact("drift-b")))).status)
        sql { it.executeUpdate("DELETE FROM personal_profile_mods WHERE profile_id = '$id' AND project_id = 'drift-a'") }
        val after = listOf(artifact("drift-a"), artifact("drift-c"))

        val replaced = put(alice, profile(id, "after", after))

        assertEquals(200, replaced.status, replaced.body)
        assertStored(id, alice, after, name = "after")
    }

    /** An artifact row the stored payload does not list is removed by the replacement: the rows equal the new payload. */
    @Test
    fun aProfileWithAnExtraArtifactRowIsReplacedExactly() {
        val id = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "before", listOf(artifact("extra-a"), artifact("extra-b")))).status)
        insertChild(id, "extra-stale")
        val after = listOf(artifact("extra-a"), artifact("extra-d"))

        val replaced = put(alice, profile(id, "after", after))

        assertEquals(200, replaced.status, replaced.body)
        assertStored(id, alice, after, name = "after")
        assertEquals(2, savedAudits())
    }

    /**
     * A stored empty payload with artifact rows left behind is replaced exactly, by an empty profile and by one that
     * lists a leftover project again: the single artifact is stored, not refused as a project id collision.
     */
    @Test
    fun anEmptyPayloadWithArtifactRowsIsReplacedExactly() {
        val emptyAgain = UUID.randomUUID().toString()
        val listedAgain = UUID.randomUUID().toString()
        listOf(emptyAgain, listedAgain).forEach { id ->
            assertEquals(200, put(alice, profile(id, "empty", emptyList())).status)
            insertChild(id, "leftover-a")
            insertChild(id, "leftover-b")
        }
        val single = listOf(artifact("leftover-a"))

        val emptied = put(alice, profile(emptyAgain, "still empty", emptyList()))
        val relisted = put(alice, profile(listedAgain, "one", single))

        assertEquals(200, emptied.status, emptied.body)
        assertStored(emptyAgain, alice, emptyList(), name = "still empty")
        assertEquals(200, relisted.status, relisted.body)
        assertStored(listedAgain, alice, single, name = "one")
    }

    /** Artifact rows that share no project with the stored payload are all replaced. */
    @Test
    fun rowsDisjointFromThePayloadAreReplacedExactly() {
        val id = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "before", listOf(artifact("disjoint-a"), artifact("disjoint-b")))).status)
        sql { it.executeUpdate("DELETE FROM personal_profile_mods WHERE profile_id = '$id'") }
        insertChild(id, "disjoint-x")
        insertChild(id, "disjoint-y")
        val after = listOf(artifact("disjoint-e"))

        val replaced = put(alice, profile(id, "after", after))

        assertEquals(200, replaced.status, replaced.body)
        assertStored(id, alice, after, name = "after")
    }

    /**
     * A stored payload that no longer decodes does not lock its owner out: the owner's replacement stores the new
     * profile exactly, while another user is still refused with 409 and changes nothing.
     */
    @Test
    fun aMalformedPayloadIsRepairedOnlyByItsOwner() {
        val id = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "before", listOf(artifact("broken-a")))).status)
        sql { it.executeUpdate("UPDATE personal_profiles SET payload = '{\"id\": broken' WHERE id = '$id'") }

        val foreign = put(bob, profile(id, "taken", emptyList()))

        assertEquals(409, foreign.status, foreign.body)
        assertEquals("{\"id\": broken", storedPayload(id), "a refused save changed the payload")
        assertEquals(1, count("SELECT COUNT(*) FROM personal_profile_mods WHERE profile_id = '$id'"), "a refused save changed the rows")
        val after = listOf(artifact("broken-b"), artifact("broken-c"))

        val repaired = put(alice, profile(id, "repaired", after))

        assertEquals(200, repaired.status, repaired.body)
        assertStored(id, alice, after, name = "repaired")
        assertEquals(2, savedAudits(), "the refused save is not audited")
    }

    /** A payload written before newer optional artifact fields existed is still read, and its rows replaced by key. */
    @Test
    fun anOlderCompatiblePayloadIsReplacedExactly() {
        val id = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "before", listOf(artifact("older-a"), artifact("older-b")))).status)
        val stored = wire.parseToJsonElement(storedPayload(id)).jsonObject
        val trimmed =
            JsonArray(stored.getValue("artifacts").jsonArray.map { JsonObject(it.jsonObject - setOf("evidence", "mods", "pageUrl", "dependencies", "url")) })
        val older = JsonObject(stored + ("artifacts" to trimmed)).toString()
        sql { it.executeUpdate("UPDATE personal_profiles SET payload = '${older.replace("'", "''")}' WHERE id = '$id'") }
        val after = listOf(artifact("older-b"), artifact("older-c"))

        val replaced = put(alice, profile(id, "after", after))

        assertEquals(200, replaced.status, replaced.body)
        assertStored(id, alice, after, name = "after")
    }

    /** A stored payload listing one project twice, as duplicate submissions store it, is replaced exactly. */
    @Test
    fun aPayloadWithRepeatedProjectsIsReplacedExactly() {
        val id = UUID.randomUUID().toString()
        val twice = listOf(artifact("twice-a", "1"), artifact("twice-a", "2"), artifact("twice-b"))
        assertEquals(200, put(alice, profile(id, "before", twice)).status)
        val after = listOf(artifact("twice-c"))

        val replaced = put(alice, profile(id, "after", after))

        assertEquals(200, replaced.status, replaced.body)
        assertStored(id, alice, after, name = "after")
    }

    /**
     * A replacement of a drifted profile that fails after its rows were repaired rolls back to the drifted state
     * exactly; the next replacement then repairs it for good.
     */
    @Test
    fun aFailedRepairRestoresTheDriftedProfile() {
        val id = UUID.randomUUID().toString()
        assertEquals(200, put(alice, profile(id, "before", listOf(artifact("repair-a")))).status)
        insertChild(id, "repair-stale")
        val payload = storedPayload(id)
        val rows = childRows(id)
        afterAudit.set { error("injected failure after the audit row") }

        val failed = put(alice, profile(id, "after", listOf(artifact("repair-b"))))

        assertEquals(500, failed.status)
        assertEquals(payload, storedPayload(id), "the drifted payload changed")
        assertEquals(rows, childRows(id), "the drifted artifact rows changed")
        afterAudit.set(null)
        val after = listOf(artifact("repair-b"))
        val repaired = put(alice, profile(id, "after", after))
        assertEquals(200, repaired.status, repaired.body)
        assertStored(id, alice, after, name = "after")
    }

    /** Inserts an artifact row for [project] directly, as drift left by an older save or a manual change would. */
    private fun insertChild(
        id: String,
        project: String
    ) = sql { it.executeUpdate("INSERT INTO personal_profile_mods (profile_id, project_id, payload) VALUES ('$id', '$project', '{}')") }

    /** Every artifact row of [id], as raw columns in project order. */
    private fun childRows(id: String): List<Pair<String, String>> =
        sql { s ->
            s.executeQuery("SELECT project_id, payload FROM personal_profile_mods WHERE profile_id = '$id' ORDER BY project_id").use { rows ->
                buildList { while (rows.next()) add(rows.getString(1) to rows.getString(2)) }
            }
        }

    /** Ids the collation keeps apart are never reported as a collision: punctuation and spacing variants are two projects. */
    @Test
    fun projectIdsTheCollationKeepsApartAreStoredExactly() {
        val id = UUID.randomUUID().toString()
        val artifacts = listOf(artifact("sodium-extra"), artifact("sodiumextra"), artifact("sodium_extra"), artifact("Mixed-Case"))

        val saved = put(alice, profile(id, "apart", artifacts))

        assertEquals(200, saved.status, saved.body)
        assertStored(id, alice, artifacts)
    }

    private fun assertCollision(answer: Answer) {
        assertEquals(409, answer.status, answer.body)
        val failure = failure(answer)
        assertEquals("PROFILE_PROJECT_ID_COLLISION", failure.code)
        assertTrue(failure.message.isNotBlank() && "Duplicate" !in failure.message && "personal_profile_mods" !in failure.message, failure.message)
    }

    /** Saves each profile at once on its own path spelling, released together, and returns the answers in order. */
    private fun concurrentlyWithPaths(saves: List<Pair<Pair<Credentials, PersonalProfile>, String>>): List<Answer> {
        val barrier = CyclicBarrier(saves.size)
        return saves
            .map { (save, path) ->
                pool.submit<Answer> {
                    barrier.await(10, TimeUnit.SECONDS)
                    put(save.first, save.second, path)
                }
            }.map { it.get(60, TimeUnit.SECONDS) }
    }

    private fun storedId(): String = single("SELECT id FROM personal_profiles")

    private fun storedPayload(id: String): String = single("SELECT payload FROM personal_profiles WHERE id = '$id'")

    private fun single(query: String): String =
        sql { s ->
            s.executeQuery(query).use {
                assertTrue(it.next(), query)
                it.getString(1)
            }
        }

    private fun auditTargets(): List<String> =
        sql { s -> s.executeQuery("SELECT target FROM audit_events WHERE action = 'profile-saved' ORDER BY id").use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } } }

    private fun childHash(
        id: String,
        project: String
    ): String =
        sql { s ->
            s.executeQuery("SELECT payload FROM personal_profile_mods WHERE profile_id = '$id' AND project_id = '$project'").use {
                assertTrue(it.next(), "no artifact row for $project")
                wire.decodeFromString(Artifact.serializer(), it.getString(1)).sha512
            }
        }

    /** `profile-saved` audit rows of [id], including uncommitted ones, read by a separate connection. */
    private fun uncommittedAudits(id: String): Int =
        DriverManager.getConnection(database.jdbcUrl, database.username, database.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("SET SESSION TRANSACTION ISOLATION LEVEL READ UNCOMMITTED")
                statement.executeQuery("SELECT COUNT(*) FROM audit_events WHERE action = 'profile-saved' AND target = '$id'").use {
                    it.next()
                    it.getInt(1)
                }
            }
        }
}
