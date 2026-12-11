package de.alexandermora.modsync.agent

import de.alexandermora.modsync.domain.ModInfo
import de.alexandermora.modsync.domain.inventoryDigest
import de.alexandermora.modsync.domain.sha512
import de.alexandermora.modsync.fixtures.FakeHttpClient
import de.alexandermora.modsync.fixtures.Fixtures
import de.alexandermora.modsync.protocol.UpdateClaim
import de.alexandermora.modsync.protocol.UpdateJobKind
import de.alexandermora.modsync.protocol.UpdateJobState
import de.alexandermora.modsync.protocol.UpdateJobState.APPLYING
import de.alexandermora.modsync.protocol.UpdateJobState.COMPLETED
import de.alexandermora.modsync.protocol.UpdateJobState.FAILED
import de.alexandermora.modsync.protocol.UpdateJobState.MANUAL_INTERVENTION_REQUIRED
import de.alexandermora.modsync.protocol.UpdateJobState.PREPARING
import de.alexandermora.modsync.protocol.UpdateJobState.RECONCILING
import de.alexandermora.modsync.protocol.UpdateJobState.ROLLED_BACK
import de.alexandermora.modsync.protocol.UpdateJobState.ROLLING_BACK
import de.alexandermora.modsync.protocol.UpdateJobState.WAITING_FOR_SERVER_STOP
import de.alexandermora.modsync.protocol.UpdateOperation
import de.alexandermora.modsync.protocol.UpdatePlan
import de.alexandermora.modsync.protocol.UpdateReport
import de.alexandermora.modsync.scanner.Scanner
import org.junit.jupiter.api.io.TempDir
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Updates applied to a throw-away mods directory: whatever goes wrong, it ends up whole. */
class UpdateExecutorTest {
    @TempDir lateinit var root: Path
    private lateinit var mods: Path
    private lateinit var world: Path
    private lateinit var journals: Path
    private lateinit var download: ByteArray
    private val serverId = UUID.randomUUID().toString()
    private val reports = mutableListOf<UpdateReport>()

    /** Called for every report; throwing means the server refused it. */
    private var onReport: (UpdateReport) -> Unit = {}

    @BeforeTest
    fun prepare() {
        mods = Files.createDirectories(root.resolve("mods"))
        world = Files.createDirectories(root.resolve("world"))
        journals = Files.createDirectories(root.resolve("updates"))
        Files.writeString(world.resolve("session.lock"), "x")
        Fixtures.jar(mods.resolve("alpha-1.jar"), "alpha")
        Fixtures.jar(mods.resolve("mine.jar"), "mine")
        download = bytesOf(ModInfo("alpha", "2"))
    }

    private fun bytesOf(info: ModInfo): ByteArray {
        val file = Fixtures.modJar(root.resolve("built.jar"), info)
        return Files.readAllBytes(file).also { Files.delete(file) }
    }

    private fun contents(): Map<String, String> =
        Files.list(mods).use { files ->
            files.toList().filter { Files.isRegularFile(it) }.associate { it.fileName.toString() to sha512(Files.readAllBytes(it)) }
        }

    private fun claim(
        plan: UpdatePlan = plan(),
        state: UpdateJobState = UpdateJobState.QUEUED,
        jobId: String = UUID.randomUUID().toString()
    ) = UpdateClaim(jobId, UpdateJobKind.UPDATE, state, 1, plan)

    private fun run(
        claim: UpdateClaim,
        target: UpdateTarget? = UpdateTarget(mods, world)
    ) {
        reports.clear()
        UpdateExecutor(
            journals,
            { _, report ->
                onReport(report)
                reports += report
            },
            { "new-scan" },
            { FakeHttpClient(200, download) }
        ).run(claim, target)
    }

    private fun states() = reports.map { it.state }.distinct()

    private fun staged() = Files.exists(mods.resolve(".modsync-staging")) && Files.list(mods.resolve(".modsync-staging")).use { it.findAny().isPresent }

    @Test
    fun `an update replaces the file and a rollback brings the original back`() {
        val before = contents()
        val update = claim()

        run(update)
        assertEquals(listOf(PREPARING, APPLYING, RECONCILING, COMPLETED), states())
        assertEquals("new-scan", reports.last().scanId)
        assertEquals(setOf("alpha-2.jar", "mine.jar"), contents().keys)
        assertEquals(sha512(download), contents()["alpha-2.jar"])
        assertTrue(!staged())

        run(UpdateClaim(UUID.randomUUID().toString(), UpdateJobKind.ROLLBACK, UpdateJobState.QUEUED, 1, update.plan, update.jobId))
        assertEquals(listOf(PREPARING, APPLYING, RECONCILING, COMPLETED), states())
        assertEquals(before, contents())
    }

    @Test
    fun `a rollback never overwrites a file changed after the update`() {
        val update = claim()
        run(update)
        Files.writeString(mods.resolve("alpha-2.jar"), "edited by hand")
        val edited = contents()

        run(UpdateClaim(UUID.randomUUID().toString(), UpdateJobKind.ROLLBACK, UpdateJobState.QUEUED, 1, update.plan, update.jobId))

        assertEquals(FAILED, reports.last().state)
        assertEquals(edited, contents())
    }

    @Test
    fun `nothing happens while the server runs`() {
        val before = contents()
        FileChannel.open(world.resolve("session.lock"), WRITE).use { channel ->
            channel.lock().use { run(claim()) }
        }

        assertEquals(listOf(WAITING_FOR_SERVER_STOP), states())
        assertEquals(before, contents())
    }

    @Test
    fun `nothing happens when the agent cannot tell whether the server runs`() {
        val before = contents()
        Files.delete(world.resolve("session.lock"))

        run(claim())

        assertEquals(listOf(WAITING_FOR_SERVER_STOP), states())
        assertTrue(
            reports
                .single()
                .detail
                .orEmpty()
                .contains("session.lock")
        )
        assertEquals(before, contents())
    }

    @Test
    fun `a server without update configuration is refused`() {
        run(claim(), target = null)
        assertEquals(listOf(FAILED), states())
    }

    private fun assertRefused(
        plan: UpdatePlan,
        reason: String
    ) {
        val before = contents()
        run(claim(plan))
        assertEquals(FAILED, reports.last().state)
        assertTrue(
            reports
                .last()
                .detail
                .orEmpty()
                .contains(reason),
            reports.last().detail
        )
        assertEquals(before, contents())
        assertTrue(!staged())
    }

    @Test
    fun `a directory that changed since the preview is left alone`() {
        val plan = plan()
        Fixtures.jar(mods.resolve("late.jar"), "late")
        assertRefused(plan, "changed since the preview")
    }

    @Test
    fun `a download that is not the approved file is thrown away`() {
        val plan = plan()
        download = bytesOf(ModInfo("alpha", "3"))
        assertRefused(plan, "could not complete")
    }

    @Test
    fun `a mod that would be installed twice is refused`() {
        download = bytesOf(ModInfo("mine", "2"))
        assertRefused(plan(), "twice")
    }

    @Test
    fun `a mod for another Minecraft version is refused`() {
        download = bytesOf(ModInfo("alpha", "2", minecraftRange = "[1.20,1.21)"))
        assertRefused(plan(), "does not support")
    }

    @Test
    fun `a job the server no longer wants does not touch the mods`() {
        val before = contents()
        onReport = { check(it.state != APPLYING) { "HTTP 409" } }

        assertFailsWith<IllegalStateException> { run(claim()) }

        assertEquals(before, contents())
        assertTrue(!staged())
    }

    @Test
    fun `a failure halfway restores the originals`() {
        val before = contents()
        // The staged file disappears after the old one is already removed.
        onReport = { if (it.state == APPLYING) Files.walk(mods.resolve(".modsync-staging")).use { all -> all.filter(Files::isRegularFile).forEach(Files::delete) } }

        run(claim())

        assertEquals(listOf(PREPARING, APPLYING, ROLLING_BACK, ROLLED_BACK), states())
        assertEquals(before, contents())
    }

    @Test
    fun `a file that appears under the new name is kept and a person is asked`() {
        onReport = { if (it.state == APPLYING) Files.writeString(mods.resolve("alpha-2.jar"), "somebody else") }

        run(claim())

        assertEquals(MANUAL_INTERVENTION_REQUIRED, reports.last().state)
        assertEquals("somebody else", Files.readString(mods.resolve("alpha-2.jar")))
    }

    @Test
    fun `after a crash that left the old file removed the originals are restored`() {
        val before = contents()
        val update = claim()
        // Stops right after the journal is written, as a killed agent would.
        onReport = { check(it.state != APPLYING) }
        assertFailsWith<IllegalStateException> { run(update) }
        Files.delete(mods.resolve("alpha-1.jar"))
        onReport = {}

        run(update.copy(state = APPLYING, fence = 2))

        assertEquals(listOf(ROLLING_BACK, ROLLED_BACK), states())
        assertEquals(before, contents())
    }

    @Test
    fun `after a crash that followed the last file the job just completes`() {
        val update = claim()
        onReport = { check(it.state != RECONCILING) }
        assertFailsWith<IllegalStateException> { run(update) }
        onReport = {}

        run(update.copy(state = APPLYING, fence = 2))
        assertEquals(listOf(RECONCILING, COMPLETED), states())
        run(update.copy(state = RECONCILING, fence = 3))
        assertEquals(listOf(RECONCILING, COMPLETED), states())
        assertEquals(setOf("alpha-2.jar", "mine.jar"), contents().keys)
    }

    @Test
    fun `an interrupted job without a journal asks for a person`() {
        run(claim(state = APPLYING))
        assertEquals(listOf(MANUAL_INTERVENTION_REQUIRED), states())
    }

    @Test
    fun `only the three newest backups of a server are kept`() {
        repeat(4) { round ->
            download = bytesOf(ModInfo("alpha", "${round + 2}"))
            val current = Scanner().scan(mods).single { it.modIds == listOf("alpha") }
            val plan = plan(current.fileName, "alpha-${round + 2}.jar")
            run(claim(plan))
            assertEquals(COMPLETED, reports.last().state)
        }

        assertEquals(3, Files.list(journals).use { it.count() })
    }

    @Test
    fun `failed attempts do not push out the backups of successful updates`() {
        val first = claim()
        run(first)
        download = bytesOf(ModInfo("alpha", "3"))
        repeat(3) {
            // Rolled back automatically because the staged file disappears.
            onReport = { report ->
                if (report.state == APPLYING) Files.walk(mods.resolve(".modsync-staging")).use { all -> all.filter(Files::isRegularFile).forEach(Files::delete) }
            }
            run(claim(plan("alpha-2.jar", "alpha-3.jar")))
            assertEquals(ROLLED_BACK, reports.last().state)
        }
        onReport = {}

        run(claim(plan("alpha-2.jar", "alpha-3.jar")))

        assertEquals(COMPLETED, reports.last().state)
        assertTrue(Files.exists(journals.resolve(first.jobId).resolve("journal.json")))
        assertEquals(2, Files.list(journals).use { it.count() })
    }

    @Test
    fun `backups of a job that needs a person survive later updates`() {
        val broken = claim()
        onReport = { if (it.state == APPLYING) Files.writeString(mods.resolve("alpha-2.jar"), "somebody else") }
        run(broken)
        assertEquals(MANUAL_INTERVENTION_REQUIRED, reports.last().state)
        // The administrator repairs the folder by hand and updates again.
        onReport = {}
        Files.delete(mods.resolve("alpha-2.jar"))
        Fixtures.jar(mods.resolve("alpha-1.jar"), "alpha")

        run(claim())

        assertEquals(COMPLETED, reports.last().state)
        assertTrue(Files.exists(journals.resolve(broken.jobId).resolve("backup").resolve("alpha-1.jar")))
    }

    @Test
    fun `a lost progress report does not fail the job`() {
        var lost = false
        onReport = {
            if (it.currentFile != null && !lost) {
                lost = true
                error("connection reset")
            }
        }

        run(claim())

        assertTrue(lost)
        assertEquals(COMPLETED, reports.last().state)
    }

    private fun plan(
        replaces: String = "alpha-1.jar",
        fileName: String = "alpha-2.jar"
    ): UpdatePlan {
        val current = Scanner().scan(mods)
        val operation =
            UpdateOperation(
                fileName,
                sha512(download),
                download.size.toLong(),
                "https://cdn.modrinth.com/data/p/$fileName",
                "p",
                fileName,
                replaces,
                current.single { it.fileName == replaces }.sha512
            )
        return UpdatePlan(UUID.randomUUID().toString(), serverId, "scan", inventoryDigest(current), 1, "1.21.1", "neoforge", listOf(operation), "", "")
    }
}
