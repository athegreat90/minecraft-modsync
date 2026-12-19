package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.PersonalProfile
import de.alexandermora.modsync.domain.unauthorizedPersonalArtifacts
import kotlin.test.assertEquals

/**
 * Asserts that the client's own check, [unauthorizedPersonalArtifacts], authorizes every artifact of a downloaded
 * profile. Kept in its own file because that shared function does not exist at the benchmark baseline `de98d9f`: the
 * baseline procedure in `docs/performance/profile-save-concurrency.md` replaces only this file, with a no-op.
 *
 * @param expected The artifacts the server must store, computed by the test.
 * @param downloaded The profile as the owner downloads it.
 */
internal fun assertClientAuthorized(
    expected: List<Artifact>,
    downloaded: PersonalProfile
) = assertEquals(emptyList(), unauthorizedPersonalArtifacts(expected, listOf(downloaded)), "client authorization of ${downloaded.id}")
