package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.PersonalProfile
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.profile.PersonalProfileEntity
import de.alexandermora.modsync.server.profile.PersonalProfileModRepository
import de.alexandermora.modsync.server.profile.PersonalProfileRepository
import de.alexandermora.modsync.server.profile.ProfileService
import de.alexandermora.modsync.server.usercreated.UserCreatedRepository
import org.mockito.Mockito
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Verifies personal profile ownership and validation without a database. */
class ProfileServiceTest {
    private val id = "11111111-1111-1111-1111-111111111111"
    private val profiles = Mockito.mock(PersonalProfileRepository::class.java)
    private val modrinth = Mockito.mock(Modrinth::class.java)
    private val userCreated = Mockito.mock(UserCreatedRepository::class.java)
    private val service = ProfileService(profiles, Mockito.mock(PersonalProfileModRepository::class.java), modrinth, Mockito.mock(AuditService::class.java), userCreated)

    /** The id in the body must equal the path id. */
    @Test
    fun saveRejectsIdMismatch() {
        assertFailsWith<IllegalArgumentException> { service.save("user", id, PersonalProfile("22222222-2222-2222-2222-222222222222", "p", emptyList())) }
    }

    /** Names must be 1-200 characters. */
    @Test
    fun saveRejectsEmptyName() {
        assertFailsWith<IllegalArgumentException> { service.save("user", id, PersonalProfile(id, "", emptyList())) }
    }

    /** A profile owned by another user is a conflict, not an overwrite. */
    @Test
    fun saveRejectsForeignProfile() {
        Mockito.`when`(profiles.lockById(id)).thenReturn(PersonalProfileEntity(id = id, userId = "someone-else"))
        val error = assertFailsWith<ResponseStatusException> { service.save("user", id, PersonalProfile(id, "p", emptyList())) }
        assertEquals(HttpStatus.CONFLICT, error.statusCode)
    }

    /** CurseForge cannot prove a mod is client-only, so it is refused without asking anyone. */
    @Test
    fun saveRejectsCurseForgeProjects() {
        val error = assertFailsWith<ResponseStatusException> { service.save("user", id, profileWith("curseforge:7")) }

        assertEquals("Personal profiles support only Modrinth projects", error.reason)
        Mockito.verifyNoInteractions(modrinth)
    }

    /** A user-created file never leaves the server through a profile. */
    @Test
    fun saveRejectsUserCreatedFiles() {
        Mockito.`when`(userCreated.existsByEnabledTrueAndLastSeenSha512("a".repeat(128))).thenReturn(true)

        val error = assertFailsWith<ResponseStatusException> { service.save("user", id, profileWith("p")) }

        assertEquals("User-created mods cannot be added to a personal profile", error.reason)
        Mockito.verifyNoInteractions(modrinth)
    }

    /** A profile asking for one artifact of [project]. */
    private fun profileWith(project: String) =
        PersonalProfile(id, "p", listOf(Artifact(project, "v1", "p.jar", "a".repeat(128), 1, null, setOf("1.21.1"), setOf("neoforge"), Classification.CLIENT_ONLY)))

    /** Listing an empty account yields no profiles. */
    @Test
    fun listIsEmptyForNewUsers() {
        assertEquals(emptyList(), service.list("user"))
    }
}
