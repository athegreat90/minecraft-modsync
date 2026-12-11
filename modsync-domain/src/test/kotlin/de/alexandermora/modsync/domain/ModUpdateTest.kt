package de.alexandermora.modsync.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Verifies which releases count as an update, and that doubt never becomes an automatic choice. */
class ModUpdateTest {
    private val installed = release("installed", "2.0.0", day = 10)

    private fun release(
        id: String,
        version: String?,
        day: Int,
        type: ReleaseType = ReleaseType.RELEASE
    ) = ModRelease(id, version, type, "2026-01-%02dT00:00:00Z".format(day), "$id.jar", 1)

    private fun select(
        vararg candidates: ModRelease,
        dateOnly: Boolean = false
    ) = selectUpdate(installed, candidates.toList(), "1.21.1", dateOnly)

    @Test
    fun `a later and higher release is an update and the newest one wins`() {
        val selection = select(installed, release("a", "2.1.0", 11), release("b", "2.2.0", 12))

        assertEquals(UpdateStatus.UPDATE_AVAILABLE, selection.status)
        assertEquals("b", selection.stable?.versionId)
        assertNull(selection.prerelease)
    }

    @Test
    fun `a newer prerelease is reported beside the stable one`() {
        val selection = select(installed, release("stable", "2.1.0", 11), release("beta", "2.2.0-beta", 12, ReleaseType.BETA))

        assertEquals("stable", selection.stable?.versionId)
        assertEquals("beta", selection.prerelease?.versionId)
        assertEquals("stable", selection.recommended(ReleaseChannel.STABLE_ONLY)?.versionId)
        assertEquals("stable", selection.recommended(ReleaseChannel.ALL_COMPATIBLE)?.versionId)
    }

    @Test
    fun `a prerelease is recommended only when the channel allows it`() {
        val beta = select(installed, release("beta", "2.1.0-beta", 11, ReleaseType.BETA))
        val alpha = select(installed, release("alpha", "2.1.0-alpha", 11, ReleaseType.ALPHA))

        assertNull(beta.recommended(ReleaseChannel.STABLE_ONLY))
        assertEquals("beta", beta.recommended(ReleaseChannel.STABLE_AND_BETA)?.versionId)
        assertNull(alpha.recommended(ReleaseChannel.STABLE_AND_BETA))
        assertEquals("alpha", alpha.recommended(ReleaseChannel.ALL_COMPATIBLE)?.versionId)
    }

    @Test
    fun `older releases are never offered`() {
        assertEquals(UpdateStatus.UP_TO_DATE, select(installed, release("old", "1.9.0", 5)).status)
    }

    @Test
    fun `an installed file that is no longer listed blocks a downgrade`() {
        assertEquals(UpdateStatus.DOWNGRADE_BLOCKED, select(release("old", "1.9.0", 5)).status)
    }

    @Test
    fun `no candidate at all means no compatible version`() {
        assertEquals(UpdateStatus.NO_COMPATIBLE_VERSION, select().status)
    }

    @Test
    fun `contradicting or unorderable metadata needs a person`() {
        listOf(
            release("later-but-lower", "1.9.0", 11),
            release("earlier-but-higher", "2.5.0", 5),
            release("same-date", "2.1.0", 10),
            release("same-version", "2.0.0", 11),
            release("unorderable", "the-cool-one", 11),
            release("no-version", null, 11)
        ).forEach {
            val selection = select(installed, it)
            assertEquals(UpdateStatus.MANUAL_REVIEW_REQUIRED, selection.status, it.versionId)
            assertNull(selection.recommended(ReleaseChannel.ALL_COMPATIBLE), it.versionId)
        }
    }

    @Test
    fun `loader names and the Minecraft version do not make versions unorderable`() {
        val selection =
            selectUpdate(
                release("installed", "neoforge-1.21.1-2.0.0", 10),
                listOf(release("next", "2.1.0+mc1.21.1-neoforge", 11)),
                "1.21.1"
            )

        assertEquals("next", selection.stable?.versionId)
    }

    @Test
    fun `providers without version numbers are ordered by date alone`() {
        val selection = select(installed, release("next", null, 11), release("old", null, 5), dateOnly = true)

        assertEquals("next", selection.stable?.versionId)
    }

    @Test
    fun `an unreadable date needs a person`() {
        val broken = release("broken", "2.1.0", 11).copy(publishedAt = "yesterday")

        assertEquals(UpdateStatus.MANUAL_REVIEW_REQUIRED, select(installed, broken).status)
    }
}
